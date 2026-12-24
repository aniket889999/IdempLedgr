package dev.idempledgr.outbox;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.idempledgr.IdempLedgrApplication;
import dev.idempledgr.bank.BankClient;
import dev.idempledgr.bank.BankProtocol.Credit;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.outbox.OutboxStore.Claim;
import dev.idempledgrbank.BankSimulatorApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class OutboxDeliveryTest {
    private static final long OPENING_BALANCE = 10_000L;
    private static final long AMOUNT = 3_500L;
    private static final Duration FAULT_DELAY = Duration.ofSeconds(2);
    private static final Duration WAIT_FOR_RECOVERY = Duration.ofSeconds(10);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    private ConfigurableApplicationContext bank;
    private ConfigurableApplicationContext ledger;

    @BeforeEach
    void startBothApplications() {
        bank = start(BankSimulatorApplication.class);
        ledger = startLedger(false);
    }

    @AfterEach
    void closeBothApplications() {
        if (ledger != null) {
            ledger.close();
        }
        if (bank != null) {
            bank.close();
        }
    }

    @AfterAll
    static void closeHttpClient() {
        HTTP.close();
    }

    @Test
    void bankCreditSettlesTheHoldAndKeepsTheRawReply() throws Exception {
        SubmittedPayment payment = submitPayment();

        worker().dispatchNext();

        assertPaid(payment);
        assertThat(receivedReplies(payment)).singleElement().asString().contains("CREDITED");
        Credit changed = new Credit(payment.id(), payment.recipient(), AMOUNT + 1);
        assertThat(bankCredit(changed).statusCode()).isEqualTo(409);
        assertBankCreditedOnce(payment);
    }

    @Test
    void finalBankDeclineReturnsTheHoldExactlyOnce() throws Exception {
        SubmittedPayment payment = submitPayment();
        fault(payment, "DECLINE", Duration.ZERO);

        worker().dispatchNext();
        worker().dispatchNext();

        assertThat(state(payment)).isEqualTo("REFUNDED");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE);
        assertThat(ledgerLines(payment, "REFUND")).isEqualTo(2);
        assertThat(ledgerLines(payment, "SETTLE")).isZero();
        assertThat(bankOutcome(payment)).isEqualTo("DECLINED");
        assertThat(creditedPaise(payment)).isZero();
        assertThat(receivedReplies(payment)).singleElement().asString().contains("DECLINED");
        assertThat(dispatchRecorded(payment)).isTrue();
    }

    @Test
    void lostReplyAfterCreditLeavesTheMoneyHeld() throws Exception {
        SubmittedPayment payment = submitPayment();
        fault(payment, "DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);

        worker().dispatchNext();

        assertUnknownWithMoneyHeld(payment);
        await().atMost(WAIT_FOR_RECOVERY).untilAsserted(() -> assertBankCreditedOnce(payment));
        assertThat(receivedReplies(payment)).isEmpty();
    }

    @Test
    void silenceBeforeCreditDoesNotRefundEvenWhenStatusHasNoRecord() throws Exception {
        SubmittedPayment payment = submitPayment();
        fault(payment, "SILENT_BEFORE_CREDIT", FAULT_DELAY);

        worker().dispatchNext();

        assertUnknownWithMoneyHeld(payment);
        assertThat(bankOutcome(payment)).isEqualTo("NOT_FOUND");
        assertThat(creditedPaise(payment)).isZero();
    }

    @Test
    void aLateCreditCanArriveAfterTheSenderTimesOut() throws Exception {
        SubmittedPayment payment = submitPayment();
        fault(payment, "DELAY_CREDIT", FAULT_DELAY);

        worker().dispatchNext();

        assertUnknownWithMoneyHeld(payment);
        await().atMost(WAIT_FOR_RECOVERY).untilAsserted(() -> assertBankCreditedOnce(payment));
        assertUnknownWithMoneyHeld(payment);
    }

    @Test
    void scheduledWorkerSendsCommittedOutboxRowAfterLedgerRestart() throws Exception {
        SubmittedPayment payment = submitPayment();
        assertThat(dispatchRecorded(payment)).isFalse();
        assertThat(bankOutcome(payment)).isEqualTo("NOT_FOUND");

        ledger.close();
        ledger = startLedger(true);

        await().atMost(WAIT_FOR_RECOVERY).untilAsserted(() -> assertPaid(payment));
    }

    @Test
    void expiredClaimResendsTheSameReferenceAfterAnInterruptedDispatch() throws Exception {
        SubmittedPayment payment = submitPayment();
        OutboxStore store = ledger.getBean(OutboxStore.class);
        Claim firstClaim = store.claimNext().orElseThrow();
        assertThat(firstClaim.credit().bankReference()).isEqualTo(payment.id());
        assertThat(store.claimNext()).isEmpty();
        BankClient.Attempt reply = ledger.getBean(BankClient.class).sendCredit(firstClaim.credit());
        assertThat(reply.outcome()).isEqualTo(Outcome.CREDITED);
        assertBankCreditedOnce(payment);
        assertThat(dispatchRecorded(payment)).isFalse();
        assertThat(state(payment)).isEqualTo("PENDING");

        // Stop before completing the claim. The second bank process must remember the credit.
        ledger.close();
        bank.close();
        bank = start(BankSimulatorApplication.class);
        assertBankCreditedOnce(payment);
        fault(payment, "DECLINE", Duration.ZERO);
        ledger = startLedger(true);

        await().atMost(WAIT_FOR_RECOVERY).untilAsserted(() -> assertPaid(payment));
        assertThat(ledger.getBean(OutboxStore.class).complete(firstClaim, reply)).isFalse();
        assertThat(receivedReplies(payment)).hasSize(2);
        assertBankCreditedOnce(payment);
    }

    private ConfigurableApplicationContext startLedger(boolean schedule) {
        return start(IdempLedgrApplication.class,
                "--idempledgr.outbox.enabled=" + schedule,
                "--idempledgr.outbox.lease=3s",
                "--idempledgr.outbox.poll-interval=50ms",
                "--idempledgr.bank.timeout=800ms",
                "--idempledgr.bank.base-url=" + url(bank, ""));
    }

    private ConfigurableApplicationContext start(Class<?> source, String... options) {
        SpringApplication application = new SpringApplication(source);
        application.setRegisterShutdownHook(false);
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.main.banner-mode=off",
                "--logging.level.root=WARN",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword()));
        args.addAll(List.of(options));
        return application.run(args.toArray(String[]::new));
    }

    private SubmittedPayment submitPayment() throws Exception {
        UUID sender = UUID.randomUUID();
        String recipient = "receiver-" + sender;
        jdbc().sql("INSERT INTO accounts (id, kind, balance_paise) VALUES (:id, 'CUSTOMER', :balance)")
                .param("id", sender).param("balance", OPENING_BALANCE).update();
        String body = """
                {"senderAccountId":"%s","recipientReference":"%s","amountPaise":%d}
                """.formatted(sender, recipient, AMOUNT);
        HttpResponse<String> response = send(request(ledger, "/payments")
                .header("X-Client-Id", UUID.randomUUID().toString())
                .header("Idempotency-Key", "outbox-test")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        UUID paymentId = UUID.fromString(json().readTree(response.body()).get("id").stringValue());
        return new SubmittedPayment(paymentId, sender, recipient);
    }

    private void fault(SubmittedPayment payment, String mode, Duration delay) throws Exception {
        String body = """
                {"mode":"%s","delayMillis":%d}
                """.formatted(mode, delay.toMillis());
        HttpResponse<String> response = send(request(bank, "/faults/" + payment.id())
                .PUT(HttpRequest.BodyPublishers.ofString(body)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
    }

    private HttpResponse<String> bankCredit(Credit credit) throws Exception {
        return send(request(bank, "/credits")
                .POST(HttpRequest.BodyPublishers.ofString(json().writeValueAsString(credit))));
    }

    private String bankOutcome(SubmittedPayment payment) throws Exception {
        HttpResponse<String> response = send(request(bank, "/credits/" + payment.id()).GET());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return bank.getBean(ObjectMapper.class).readTree(response.body()).get("outcome").stringValue();
    }

    private static HttpRequest.Builder request(ConfigurableApplicationContext app, String path) {
        return HttpRequest.newBuilder(url(app, path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json");
    }

    private static URI url(ConfigurableApplicationContext app, String path) {
        return URI.create("http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port") + path);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertPaid(SubmittedPayment payment) throws Exception {
        assertThat(state(payment)).isEqualTo("PAID");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE - AMOUNT);
        assertThat(ledgerLines(payment, "SETTLE")).isEqualTo(2);
        assertThat(ledgerLines(payment, "REFUND")).isZero();
        assertThat(dispatchRecorded(payment)).isTrue();
        assertBankCreditedOnce(payment);
    }

    private void assertBankCreditedOnce(SubmittedPayment payment) throws Exception {
        assertThat(bankOutcome(payment)).isEqualTo("CREDITED");
        assertThat(creditedPaise(payment)).isEqualTo(AMOUNT);
    }

    private void assertUnknownWithMoneyHeld(SubmittedPayment payment) {
        assertThat(state(payment)).isEqualTo("UNKNOWN");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE - AMOUNT);
        assertThat(ledgerLines(payment, "HOLD")).isEqualTo(2);
        assertThat(ledgerLines(payment, "REFUND")).isZero();
        assertThat(ledgerLines(payment, "SETTLE")).isZero();
        assertThat(dispatchRecorded(payment)).isTrue();
    }

    private String state(SubmittedPayment payment) {
        return jdbc().sql("SELECT state FROM payments WHERE id = :id")
                .param("id", payment.id()).query(String.class).single();
    }

    private long balance(SubmittedPayment payment) {
        return jdbc().sql("SELECT balance_paise FROM accounts WHERE id = :sender")
                .param("sender", payment.sender()).query(Long.class).single();
    }

    private long ledgerLines(SubmittedPayment payment, String type) {
        return jdbc().sql("SELECT COUNT(*) FROM ledger_entries WHERE payment_id = :id AND posting_type = :type")
                .param("id", payment.id()).param("type", type).query(Long.class).single();
    }

    private long creditedPaise(SubmittedPayment payment) {
        return bank.getBean(JdbcClient.class).sql("""
                SELECT COALESCE(SUM(amount_paise), 0)
                FROM bank_simulator.credit_results WHERE recipient_reference = :recipient AND outcome = 'CREDITED'
                """)
                .param("recipient", payment.recipient()).query(Long.class).single();
    }

    private List<String> receivedReplies(SubmittedPayment payment) {
        return jdbc().sql("SELECT raw_reply FROM bank_replies WHERE bank_reference = :id ORDER BY id")
                .param("id", payment.id()).query(String.class).list();
    }

    private boolean dispatchRecorded(SubmittedPayment payment) {
        return jdbc().sql("SELECT sent_at IS NOT NULL FROM outbox WHERE payment_id = :id")
                .param("id", payment.id()).query(Boolean.class).single();
    }

    private JdbcClient jdbc() {
        return ledger.getBean(JdbcClient.class);
    }

    private ObjectMapper json() {
        return ledger.getBean(ObjectMapper.class);
    }

    private OutboxWorker worker() {
        return ledger.getBean(OutboxWorker.class);
    }

    private record SubmittedPayment(UUID id, UUID sender, String recipient) {}
}
