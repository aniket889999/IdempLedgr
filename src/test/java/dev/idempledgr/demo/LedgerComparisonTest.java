package dev.idempledgr.demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.idempledgr.IdempLedgrApplication;
import dev.idempledgr.client.TestClients;
import dev.idempledgrbank.BankCreditStore;
import dev.idempledgrbank.BankSimulatorApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class LedgerComparisonTest {
    private static final String CUSTOMER = "Bearer idempledgr-local-client";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    private static ConfigurableApplicationContext bank;
    private static ConfigurableApplicationContext ledger;
    private static GenericContainer<?> proxy;

    @BeforeAll
    static void startEverything() throws Exception {
        bank = start(BankSimulatorApplication.class);
        int bankPort = Integer.parseInt(bank.getEnvironment().getRequiredProperty("local.server.port"));
        org.testcontainers.Testcontainers.exposeHostPorts(bankPort);
        proxy = new GenericContainer<>("ghcr.io/shopify/toxiproxy:2.12.0").withExposedPorts(8474, 8666).withAccessToHost(true);
        proxy.start();
        String control = "http://" + proxy.getHost() + ":" + proxy.getMappedPort(8474);
        HttpResponse<String> created = HTTP.send(HttpRequest.newBuilder(URI.create(control + "/proxies"))
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"name":"bank","listen":"0.0.0.0:8666","upstream":"host.testcontainers.internal:%d","enabled":true}
                        """.formatted(bankPort))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        ledger = start(IdempLedgrApplication.class, "--idempledgr.demo.enabled=true",
                "--idempledgr.demo.toxiproxy-url=" + control, "--idempledgr.bank.timeout=1s",
                "--idempledgr.bank.base-url=http://" + proxy.getHost() + ":" + proxy.getMappedPort(8666));
    }

    @AfterAll
    static void stopEverything() {
        for (ConfigurableApplicationContext app : new ConfigurableApplicationContext[] {ledger, bank}) {
            if (app != null) {
                app.close();
            }
        }
        if (proxy != null) {
            proxy.stop();
        }
        HTTP.close();
    }

    @Test
    void onlyTheLedgerThatRefundsOnTimeoutPaysTwiceWhenBankRepliesAreLost() throws Exception {
        assertThat(send("GET", "/demo/comparison", CUSTOMER).path("phase").stringValue()).isEqualTo("READY");
        assertThat(send("POST", "/demo/comparison", CUSTOMER).path("phase").stringValue()).isEqualTo("REPLIES_LOST");
        assertThat(exchange("POST", "/demo/comparison", CUSTOMER).statusCode()).isEqualTo(409);

        await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(send("GET", "/demo/comparison", CUSTOMER).path("phase").stringValue()).isEqualTo("DONE"));

        JsonNode report = send("GET", "/demo/comparison", CUSTOMER);
        JsonNode simple = report.path("simpleLedger");
        assertThat(simple.path("refunded").intValue()).isEqualTo(20);
        assertThat(simple.path("refundedButCredited").intValue()).isEqualTo(20);
        assertThat(simple.path("lostPaise").stringValue()).isEqualTo("70000");
        JsonNode ours = report.path("idempLedgr");
        assertThat(ours.path("paid").intValue()).isEqualTo(20);
        assertThat(ours.path("refunded").intValue()).isZero();
        assertThat(ours.path("lostPaise").stringValue()).isEqualTo("0");
        assertThat(send("GET", "/invariants", null).path("healthy").booleanValue()).isTrue();
        // The bank's own table agrees: every reference from both ledgers was credited once.
        assertThat(bank.getBean(JdbcClient.class).sql("""
                SELECT COUNT(*) FROM bank_simulator.credit_results WHERE outcome = 'CREDITED'
                """).query(Long.class).single()).isEqualTo(40);
        // The simple ledger's credits do not belong in IdempLedgr's settlement file.
        assertThat(bank.getBean(BankCreditStore.class).settlementLines(LocalDate.now(ZoneOffset.UTC))).hasSize(20);

        assertStoryExplainsTheWait();

        for (String mode : List.of("REPLIES_LOST", "OFFLINE", "ONLINE")) {
            assertThat(changeBankLink(mode)).isEqualTo(mode);
            assertThat(send("GET", "/demo/bank-link", CUSTOMER).path("mode").stringValue()).isEqualTo(mode);
            assertThat(exchange("POST", "/demo/comparison", null).statusCode()).isEqualTo(401);
        }
    }

    private String changeBankLink(String mode) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + ledger.getEnvironment().getRequiredProperty("local.server.port") + "/demo/bank-link"))
                .header("Authorization", CUSTOMER).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"mode\":\"" + mode + "\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return ledger.getBean(ObjectMapper.class).readTree(response.body()).path("mode").stringValue();
    }

    private void assertStoryExplainsTheWait() throws Exception {
        JdbcClient jdbc = ledger.getBean(JdbcClient.class);
        UUID payment = jdbc.sql("SELECT id FROM payments WHERE recipient_reference = 'comparison-demo' LIMIT 1")
                .query(UUID.class).single();
        JsonNode story = send("GET", "/payments/" + payment + "/story", CUSTOMER);
        assertThat(story.path("headline").stringValue()).isEqualTo("Paid. The receiver has the money.");
        List<String> steps = new ArrayList<>();
        story.path("steps").forEach(step -> steps.add(step.path("text").stringValue()));
        assertThat(steps).hasSize(3);
        assertThat(steps.get(0)).contains("held safely");
        assertThat(steps.get(1)).contains("no final answer");
        assertThat(steps.get(2)).contains("receiver was paid");
        String stranger = TestClients.authorization(jdbc, UUID.randomUUID());
        assertThat(exchange("GET", "/payments/" + payment + "/story", stranger).statusCode()).isEqualTo(404);
        assertThat(exchange("GET", "/payments/" + payment + "/story", null).statusCode()).isEqualTo(401);
    }

    private static JsonNode send(String method, String path, String authorization) throws Exception {
        HttpResponse<String> response = exchange(method, path, authorization);
        assertThat(response.statusCode()).as(response.body()).isBetween(200, 299);
        return ledger.getBean(ObjectMapper.class).readTree(response.body());
    }

    private static HttpResponse<String> exchange(String method, String path, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + ledger.getEnvironment().getRequiredProperty("local.server.port") + path))
                .timeout(Duration.ofSeconds(5)).method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static ConfigurableApplicationContext start(Class<?> source, String... options) {
        SpringApplication application = new SpringApplication(source);
        application.setRegisterShutdownHook(false);
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--spring.main.banner-mode=off",
                "--logging.level.root=WARN", "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword()));
        args.addAll(List.of(options));
        return application.run(args.toArray(String[]::new));
    }
}
