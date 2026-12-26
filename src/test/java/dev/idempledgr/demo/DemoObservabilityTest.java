package dev.idempledgr.demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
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
        "idempledgr.demo.enabled=true", "idempledgr.outbox.enabled=false", "idempledgr.resolver.enabled=false"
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
        assertThat(page.body()).contains("Payment ledger", "Retry same key", "Run 1,000 payments", "Time to deadline");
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
        HttpResponse<String> accepted = send(request("/payments")
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"senderAccountId":"%s","recipientReference":"seal","amountPaise":100}
                        """.formatted(new UUID(0L, 102L)))));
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
