package dev.idempledgr.shared;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import dev.idempledgr.IdempLedgrApplication;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Two copies of the ledger share one database, one payment queue and one Redis. */
@Testcontainers
class TwoCopiesTest {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final int LOGINS = 6;

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);

    private static final List<ConfigurableApplicationContext> COPIES = new ArrayList<>();
    private static ConfigurableApplicationContext bank;

    @BeforeAll
    static void startEverything() {
        bank = start(BankSimulatorApplication.class);
        // Both start together on an empty database, as they would behind a load balancer.
        List<CompletableFuture<ConfigurableApplicationContext>> starting = IntStream.range(0, 2)
                .mapToObj(copy -> CompletableFuture.supplyAsync(() -> start(IdempLedgrApplication.class,
                        "--idempledgr.demo.enabled=true", "--idempledgr.bank.base-url=http://127.0.0.1:" + port(bank),
                        "--idempledgr.operators.demo=staff", "--idempledgr.roles.demo=REVIEW",
                        "--idempledgr.redis.url=redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379),
                        "--idempledgr.rate-limit.enabled=true", "--idempledgr.rate-limit.logins=" + LOGINS,
                        "--idempledgr.rate-limit.changes=1000", "--idempledgr.rate-limit.reads=100000"))).toList();
        starting.forEach(copy -> COPIES.add(copy.join()));
    }

    @AfterAll
    static void stopEverything() {
        COPIES.forEach(ConfigurableApplicationContext::close);
        if (bank != null) {
            bank.close();
        }
        HTTP.close();
    }

    @Test
    void copiesShareTheQueueLoginsAndLimitsAndKeepWorkingWithoutRedis() throws Exception {
        everyPaymentIsSentOnceWhicheverCopyAcceptedIt(200);

        // A login from the first copy works on the second one.
        HttpResponse<String> login = signIn(0);
        assertThat(login.statusCode()).isEqualTo(200);
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
        assertThat(send(request(1, "/demo/wallet").header("Cookie", cookie).GET()).statusCode()).isEqualTo(200);

        // The limit counts requests to both copies together.
        for (int attempt = 1; attempt < LOGINS; attempt++) {
            assertThat(signIn(attempt % 2).statusCode()).as("login %d", attempt + 1).isEqualTo(200);
        }
        for (int copy = 0; copy < 2; copy++) {
            HttpResponse<String> refused = signIn(copy);
            assertThat(refused.statusCode()).isEqualTo(429);
            assertThat(refused.headers().firstValue("Retry-After")).contains("60");
        }

        // The overview may be a second old, but never older.
        assertThat(overviewPayments(0)).isEqualTo(overviewPayments(1));

        REDIS.stop();
        assertThat(signIn(0).statusCode()).isEqualTo(200);
        assertThat(overviewPayments(0)).isPositive();
        everyPaymentIsSentOnceWhicheverCopyAcceptedIt(40);
    }

    private void everyPaymentIsSentOnceWhicheverCopyAcceptedIt(int count) throws Exception {
        JdbcClient jdbc = COPIES.getFirst().getBean(JdbcClient.class);
        String batch = "copies-" + UUID.randomUUID();
        List<CompletableFuture<HttpResponse<String>>> sent = IntStream.range(0, count).mapToObj(index -> HTTP.sendAsync(
                request(index % 2, "/payments").header("Authorization", "Bearer idempledgr-local-client")
                        .header("Content-Type", "application/json").header("Idempotency-Key", batch + "-" + index)
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {"senderAccountId":"%s","recipientReference":"%s","amountPaise":100}
                                """.formatted(new UUID(0L, 101L + index % 10), batch))).build(),
                HttpResponse.BodyHandlers.ofString())).toList();
        for (CompletableFuture<HttpResponse<String>> response : sent) {
            assertThat(response.join().statusCode()).as(response.join().body()).isEqualTo(201);
        }
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc.sql(
                "SELECT COUNT(*) FROM payments WHERE recipient_reference = :batch AND state = 'PAID'")
                .param("batch", batch).query(Long.class).single()).isEqualTo(count));
        // One reply for each payment means that the two copies never sent the same one.
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM bank_replies r JOIN payments p ON p.id = r.bank_reference
                WHERE p.recipient_reference = :batch
                """).param("batch", batch).query(Long.class).single()).isEqualTo(count);
        assertThat(send(request(0, "/invariants").GET()).body()).contains("\"healthy\":true");
    }

    private int overviewPayments(int copy) throws Exception {
        HttpResponse<String> overview = send(request(copy, "/demo/state").header("X-Operator-Token", "staff").GET());
        assertThat(overview.statusCode()).isEqualTo(200);
        return overview.body().split("\"recipient\"").length - 1;
    }

    private static HttpResponse<String> signIn(int copy) throws Exception {
        return send(request(copy, "/demo/session").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"customer\",\"password\":\"customer-demo\"}")));
    }

    private static HttpRequest.Builder request(int copy, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(COPIES.get(copy)) + path))
                .timeout(Duration.ofSeconds(20));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int port(ConfigurableApplicationContext app) {
        return Integer.parseInt(app.getEnvironment().getRequiredProperty("local.server.port"));
    }

    private static ConfigurableApplicationContext start(Class<?> application, String... settings) {
        List<String> arguments = new ArrayList<>(List.of("--server.port=0", "--server.address=127.0.0.1",
                "--spring.jmx.enabled=false", "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword()));
        arguments.addAll(List.of(settings));
        return SpringApplication.run(application, arguments.toArray(String[]::new));
    }
}
