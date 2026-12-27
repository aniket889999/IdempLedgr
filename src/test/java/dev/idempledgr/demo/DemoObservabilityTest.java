package dev.idempledgr.demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.ledger.LedgerAudit;
import dev.idempledgr.ledger.LedgerDiagnostics;
import dev.idempledgr.outbox.PaymentOutcomes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "idempledgr.demo.enabled=true", "idempledgr.cache.overview-lifetime=0s", "idempledgr.operators.demo=test-operator", "idempledgr.roles.demo=REVIEW,UPLOAD", "idempledgr.outbox.enabled=false", "idempledgr.resolver.enabled=false"
})
@Testcontainers
class DemoObservabilityTest {
    private static final UUID SENDER = new UUID(0L, 101L);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @AfterAll
    static void closeClient() {
        HTTP.close();
    }

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private LedgerAudit audit;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private PaymentOutcomes outcomes;

    @LocalServerPort
    private int port;

    @Test
    void demoServesOnePageAndReportsHeldMoneyAndUnknownPaymentAge() throws Exception {
        HttpResponse<String> page = send(request("/").GET());
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("/app.js", "/app.css");
        assertThat(send(request("/app.js").GET()).body()).contains("Log in", "Send money", "Where is my money?");
        assertThat(send(request("/app.css").GET()).statusCode()).isEqualTo(200);
        JsonNode opening = read("/demo/state");
        assertThat(opening.path("accounts").size()).isEqualTo(10);
        assertThat(opening.path("ledger").path("openingPaise").stringValue()).isEqualTo("10000000");
        String originalTotal = opening.path("ledger").path("totalPaise").stringValue();

        HttpResponse<String> accepted = send(request("/payments")
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "metrics-test")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"senderAccountId":"%s","recipientReference":"demo-test","amountPaise":3500}
                        """.formatted(SENDER))));
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
        UUID payment = UUID.fromString(json.readTree(accepted.body()).path("id").stringValue());
        jdbc.sql("""
                UPDATE payments SET state = 'UNKNOWN', unknown_since = CURRENT_TIMESTAMP - INTERVAL '10 seconds',
                                    deadline_at = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE id = :id
                """).param("id", payment).update();

        JsonNode state = read("/demo/state");
        assertThat(state.path("ledger").path("healthy").booleanValue()).isTrue();
        assertThat(Long.parseLong(state.path("ledger").path("inTransitPaise").stringValue()))
                .isGreaterThanOrEqualTo(3500);
        assertThat(state.path("ledger").path("totalPaise").stringValue()).isEqualTo(originalTotal);
        assertThat(state.path("unknownPayments").longValue()).isEqualTo(1);
        assertThat(state.path("oldestUnknownSeconds").longValue()).isGreaterThanOrEqualTo(10);
        assertThat(state.path("reviewRequiredPayments").longValue()).isEqualTo(1);
        assertThat(read("/accounts/" + SENDER + "/entries").path("entries").get(0)
                .path("deltaPaise").stringValue()).isEqualTo("-3500");
        assertThat(send(request("/actuator/prometheus").GET()).body())
                .contains("idempledgr_payments_unknown 1.0",
                        "idempledgr_payments_unknown_oldest_seconds ",
                        "idempledgr_payments_review 1.0",
                        "idempledgr_ledger_violations 0.0");
    }

    @Test
    void signingInNeedsThePasswordAndEachRoleSeesOnlyItsOwnPages() throws Exception {
        assertThat(signIn("customer", "wrong").statusCode()).isEqualTo(401);
        assertThat(signIn("nobody", "customer-demo").statusCode()).isEqualTo(401);
        // This test configures no reviewer, so nobody can sign in as one.
        assertThat(signIn("reviewer", "reviewer-demo").statusCode()).isEqualTo(401);
        for (String path : List.of("/demo/state", "/demo/wallet", "/demo/comparison", "/demo/bank-link", "/demo/bank-file")) {
            assertThat(send(request(path).setHeader("Authorization", "").GET()).statusCode()).as(path).isEqualTo(401);
        }

        JsonNode customer = json.readTree(signIn("customer", "customer-demo").body());
        assertThat(customer.path("role").stringValue()).isEqualTo("CUSTOMER");
        assertThat(customer.has("token")).isFalse();
        String cookie = cookie(signIn("customer", "customer-demo"));
        UUID mine = pay("wallet-mine", SENDER);
        UUID someoneElses = pay("wallet-other", new UUID(0L, 102L));
        String wallet = send(withCookie("/demo/wallet", cookie).GET()).body();
        assertThat(wallet).contains(mine.toString()).doesNotContain(someoneElses.toString());
        assertThat(send(withCookie("/review", cookie).GET()).statusCode()).isEqualTo(401);

        JsonNode operator = json.readTree(signIn("operator", "operator-demo").body());
        assertThat(operator.path("role").stringValue()).isEqualTo("OPERATOR");
        String staff = cookie(signIn("operator", "operator-demo"));
        assertThat(send(withCookie("/demo/state", staff).GET()).statusCode()).isEqualTo(200);
        assertThat(send(withCookie("/demo/wallet", staff).GET()).statusCode()).isEqualTo(401);
        assertThat(send(withCookie("/settlement-declines/" + mine + "/approval", staff)
                .POST(HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(403);
    }

    @Test
    void theBrowserNeverReceivesAnApiTokenAndCannotForgeALogin() throws Exception {
        for (String user : List.of("customer", "operator")) {
            HttpResponse<String> response = signIn(user, user + "-demo");
            String header = response.headers().firstValue("Set-Cookie").orElseThrow();
            assertThat(header).contains("HttpOnly", "SameSite=Strict");
            assertThat(header + response.body()).doesNotContain("idempledgr-local-client", "test-operator");
        }
        assertThat(send(request("/app.js").GET()).body()).doesNotContain("idempledgr-local", "Bearer ");

        String[] parts = cookie(signIn("customer", "customer-demo")).split("[=.]");
        String name = parts[0] + "=";
        long expires = Long.parseLong(parts[2]);
        for (String forged : List.of("OPERATOR." + expires + "." + parts[3], "CUSTOMER." + (expires + 60) + "." + parts[3],
                "CUSTOMER." + expires + ".", "REVIEWER." + expires + "." + parts[3], "CUSTOMER.x.y", "nonsense")) {
            assertThat(send(withCookie("/demo/state", name + forged).GET()).statusCode()).as(forged).isEqualTo(401);
        }
        HttpResponse<String> signedOut = send(withCookie("/demo/session", name + "x").DELETE());
        assertThat(signedOut.statusCode()).isEqualTo(204);
        assertThat(signedOut.headers().firstValue("Set-Cookie").orElseThrow()).contains("Max-Age=0");
    }

    private static String cookie(HttpResponse<String> response) {
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    private HttpRequest.Builder withCookie(String path, String cookie) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5))
                .header("Cookie", cookie);
    }

    private HttpResponse<String> signIn(String username, String password) throws Exception {
        return send(request("/demo/session").setHeader("Authorization", "").setHeader("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"username":"%s","password":"%s"}
                        """.formatted(username, password))));
    }

    @Test
    void liveCheckDetectsMoneyAddedWithoutAPosting() throws Exception {
        adjustBalance(7);
        try {
            JsonNode corrupted = read("/invariants");
            assertThat(corrupted.path("healthy").booleanValue()).isFalse();
            assertThat(corrupted.path("violations").longValue()).isEqualTo(2);
            assertThat(send(request("/actuator/prometheus").GET()).body()).contains("idempledgr_ledger_violations 2.0");
        } finally {
            adjustBalance(-7);
        }
        assertThat(read("/invariants").path("healthy").booleanValue()).isTrue();
    }

    @Test
    void sealedPaymentsLeaveTheLiveCheckButStayInItsTotalsAndTheFullAudit() throws Exception {
        UUID paid = pay("seal-paid");
        UUID held = pay("seal-held");
        transaction.executeWithoutResult(status -> outcomes.apply(paid, Outcome.CREDITED));
        JsonNode before = read("/invariants");

        audit.sealFinishedPayments();
        audit.sealFinishedPayments();

        assertThat(sealed(paid)).isTrue();
        assertThat(sealed(held)).isFalse();
        assertThat(read("/invariants")).isEqualTo(before);
        LedgerDiagnostics.Snapshot full = audit.auditEverything();
        assertThat(full.healthy()).as(full.toString()).isTrue();
        assertThat(full.totalPaise()).isEqualTo(before.path("totalPaise").stringValue());
        assertThat(full.settledPaise()).isEqualTo(before.path("settledPaise").stringValue());

        // Both checks notice when the stored totals are wrong.
        adjustSealedTotals(5);
        try {
            assertThat(read("/invariants").path("healthy").booleanValue()).isFalse();
            assertThat(audit.auditEverything().rules()).contains(new LedgerDiagnostics.Rule("SealedTotalsMatch", 1));
        } finally {
            adjustSealedTotals(-5);
        }
        assertThat(audit.auditEverything().healthy()).isTrue();
    }

    @Test
    void anIncompletePaymentIsNeverSealed() throws Exception {
        UUID payment = pay("seal-incomplete");
        // Skip the triggers to simulate damage that the database normally prevents.
        transaction.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            jdbc.sql("UPDATE payments SET state = 'PAID', final_bank_answer = 'CREDITED' WHERE id = :id")
                    .param("id", payment).update();
        });
        try {
            audit.sealFinishedPayments();
            assertThat(sealed(payment)).isFalse();
            assertThat(read("/invariants").path("healthy").booleanValue()).isFalse();
        } finally {
            transaction.executeWithoutResult(status -> {
                jdbc.sql("SET LOCAL session_replication_role = replica").update();
                jdbc.sql("UPDATE payments SET state = 'PENDING', final_bank_answer = NULL WHERE id = :id")
                        .param("id", payment).update();
            });
        }
        assertThat(read("/invariants").path("healthy").booleanValue()).isTrue();
    }

    private UUID pay(String key) throws Exception {
        return pay(key, new UUID(0L, 102L));
    }

    private UUID pay(String key, UUID sender) throws Exception {
        HttpResponse<String> accepted = send(request("/payments")
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"senderAccountId":"%s","recipientReference":"seal","amountPaise":100}
                        """.formatted(sender))));
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
        return UUID.fromString(json.readTree(accepted.body()).path("id").stringValue());
    }

    private boolean sealed(UUID payment) {
        return jdbc.sql("SELECT audited_at IS NOT NULL FROM payments WHERE id = :id")
                .param("id", payment).query(Boolean.class).single();
    }

    private void adjustSealedTotals(long delta) {
        jdbc.sql("""
                UPDATE audited_balances SET delta_paise = delta_paise + :delta
                WHERE account_id = (SELECT id FROM accounts WHERE kind = 'SETTLEMENT')
                """).param("delta", delta).update();
    }

    private void adjustBalance(long delta) {
        jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + :delta WHERE id = :id")
                .param("id", SENDER).param("delta", delta).update();
    }

    private JsonNode read(String path) throws Exception {
        HttpResponse<String> response = send(request(path).GET());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5))
                .setHeader("Authorization", "Bearer idempledgr-local-client");
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
