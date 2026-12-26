package dev.idempledgr.outbox;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import dev.idempledgr.IdempLedgrApplication;
import dev.idempledgr.bank.BankClient;
import dev.idempledgr.bank.BankProtocol;
import dev.idempledgr.bank.BankProtocol.Credit;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.outbox.OutboxStore.Claim;
import dev.idempledgr.resolver.ResolutionStore;
import dev.idempledgr.resolver.ResolutionStore.Check;
import dev.idempledgr.resolver.UnknownPaymentResolver;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class OutboxDeliveryTest {
    private static final long OPENING_BALANCE = 10_000L;
    private static final long AMOUNT = 3_500L;
    private static final String OPERATOR_TOKEN = "test-token";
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
        // Some earlier cases intentionally leave funds held. Pause only those fixtures.
        jdbc().sql("UPDATE payments SET next_check_at = NULL WHERE state = 'UNKNOWN'").update();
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

    @Test
    void resolverConfirmsCreditAfterTheReplyWasLost() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        assertBankCreditedOnce(payment);

        makeResolutionDue(payment);
        resolver().resolveNext();

        assertPaid(payment);
        assertThat(receivedReplies(payment)).singleElement().asString().contains("CREDITED");
        assertThat(resolutionAttempts(payment)).isEqualTo(1);
    }

    @Test
    void resolverResendsSameCreditAfterNotFound() throws Exception {
        SubmittedPayment payment = unresolvedPayment("SILENT_BEFORE_CREDIT", FAULT_DELAY);
        assertThat(bankOutcome(payment)).isEqualTo("NOT_FOUND");
        fault(payment, "CREDIT", Duration.ZERO);

        makeResolutionDue(payment);
        resolver().resolveNext();

        assertPaid(payment);
        assertThat(receivedReplies(payment)).satisfiesExactly(
                reply -> assertThat(reply).contains("NOT_FOUND"),
                reply -> assertThat(reply).contains("CREDITED"));
    }

    @Test
    void lateCreditAfterNotFoundNeverRefunds() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DELAY_CREDIT", Duration.ofSeconds(5));
        fault(payment, "SILENT_BEFORE_CREDIT", FAULT_DELAY);

        makeResolutionDue(payment);
        resolver().resolveNext();

        assertThat(receivedReplies(payment)).singleElement().asString().contains("NOT_FOUND");
        assertUnknownWithMoneyHeld(payment);
        await().atMost(WAIT_FOR_RECOVERY).untilAsserted(() -> assertBankCreditedOnce(payment));

        makeResolutionDue(payment);
        resolver().resolveNext();

        assertPaid(payment);
    }

    @Test
    void resolverRefundsOnceAfterAnExplicitFinalDecline() throws Exception {
        SubmittedPayment payment = unresolvedPayment("SILENT_BEFORE_CREDIT", FAULT_DELAY);
        fault(payment, "DECLINE", Duration.ZERO);
        HttpResponse<String> reply = bankCredit(new Credit(payment.id(), payment.recipient(), AMOUNT));
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
        assertThat(bankOutcome(payment)).isEqualTo("DECLINED");
        assertUnknownWithMoneyHeld(payment);

        makeResolutionDue(payment);
        resolver().resolveNext();
        resolver().resolveNext();

        assertThat(state(payment)).isEqualTo("REFUNDED");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE);
        assertThat(ledgerLines(payment, "REFUND")).isEqualTo(2);
        assertThat(ledgerLines(payment, "SETTLE")).isZero();
        assertThat(resolutionAttempts(payment)).isEqualTo(1);
        assertThat(receivedReplies(payment)).singleElement().asString().contains("DECLINED");
    }

    @Test
    void unavailableBankBacksOffAndOverduePaymentStaysHeldForReview() throws Exception {
        SubmittedPayment payment = unresolvedPayment("SILENT_BEFORE_CREDIT", FAULT_DELAY);
        bank.close();

        makeResolutionDue(payment);
        OffsetDateTime firstCheckStarted = OffsetDateTime.now();
        resolver().resolveNext();
        OffsetDateTime firstRetryAt = nextCheckAt(payment);
        assertThat(firstRetryAt).isAfter(firstCheckStarted.plusSeconds(1));
        makeResolutionDue(payment);
        resolver().resolveNext();

        assertThat(nextCheckAt(payment)).isAfter(firstRetryAt.plusSeconds(1));
        assertThat(resolutionAttempts(payment)).isEqualTo(2);
        assertUnknownWithMoneyHeld(payment);
        assertThat(receivedReplies(payment)).isEmpty();
        jdbc().sql("UPDATE payments SET deadline_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = :id")
                .param("id", payment.id()).update();

        HttpResponse<String> response = send(request(ledger, "/payments/" + payment.id())
                .header("X-Client-Id", payment.client().toString()).GET());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(json().readTree(response.body()).path("payment").path("reviewRequired").booleanValue()).isTrue();
        assertUnknownWithMoneyHeld(payment);
    }

    @Test
    void scheduledResolverContinuesCheckingAfterLedgerRestart() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        assertBankCreditedOnce(payment);

        ledger.close();
        ledger = startLedger(false, true);

        await().atMost(WAIT_FOR_RECOVERY).untilAsserted(() -> assertPaid(payment));
    }

    @Test
    void expiredResolutionClaimCannotCompleteOverANewerClaim() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        ResolutionStore store = ledger.getBean(ResolutionStore.class);
        makeResolutionDue(payment);
        Check original = store.claimNext().orElseThrow();
        assertThat(store.claimNext()).isEmpty();
        BankClient.Attempt status = ledger.getBean(BankClient.class).checkStatus(payment.id());
        assertThat(status.outcome()).isEqualTo(Outcome.CREDITED);
        makeResolutionDue(payment);
        Check replacement = store.claimNext().orElseThrow();

        assertThat(replacement.attempt()).isGreaterThan(original.attempt());
        assertThat(store.complete(original, List.of(status))).isFalse();
        assertUnknownWithMoneyHeld(payment);
        assertThat(store.complete(replacement, List.of(status))).isTrue();
        assertPaid(payment);
    }

    @Test
    void settlementFileConfirmsAnUnknownCreditAndReplayMovesNoMoney() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        assertBankCreditedOnce(payment);
        String file = bankSettlementFor(payment);

        JsonNode first = importSettlement(file);
        JsonNode replay = importSettlement(file);

        assertThat(first.path("resolved").intValue()).isEqualTo(1);
        assertThat(replay.path("duplicates").intValue()).isEqualTo(1);
        assertThat(replay.path("resolved").intValue()).isZero();
        assertPaid(payment);
        assertThat(settlementLines(payment.id())).isEqualTo(1);
        assertThat(resolutionAttempts(payment)).isZero();
    }

    @Test
    void settlementFileRefundsOnlyTheRecordedFinalDeclineAndOnlyOnce() throws Exception {
        SubmittedPayment payment = unresolvedPayment("SILENT_BEFORE_CREDIT", FAULT_DELAY);
        fault(payment, "DECLINE", Duration.ZERO);
        assertThat(bankCredit(new Credit(payment.id(), payment.recipient(), AMOUNT)).statusCode()).isEqualTo(200);
        assertThat(bankOutcome(payment)).isEqualTo("DECLINED");
        String file = bankSettlementFor(payment);

        assertThat(importSettlement(file).path("resolved").intValue()).isEqualTo(1);
        assertThat(importSettlement(file).path("duplicates").intValue()).isEqualTo(1);

        assertThat(state(payment)).isEqualTo("REFUNDED");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE);
        assertThat(ledgerLines(payment, "REFUND")).isEqualTo(2);
        assertThat(ledgerLines(payment, "SETTLE")).isZero();
        assertThat(settlementLines(payment.id())).isEqualTo(1);
        assertThat(creditedPaise(payment)).isZero();
    }

    @Test
    void absentMalformedOrContradictoryFileAnswersLeaveFundsHeld() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        assertBankCreditedOnce(payment);
        String file = bankSettlementFor(payment);

        assertThat(importSettlement(BankProtocol.SETTLEMENT_CSV_HEADER + "\n").path("rows").intValue()).isZero();
        HttpResponse<String> nonfinal = send(importRequest(file + UUID.randomUUID() + ",NOT_FOUND,3500\n"));
        assertThat(nonfinal.statusCode()).as(nonfinal.body()).isEqualTo(400);
        HttpResponse<String> contradictory = send(importRequest(file + payment.id() + ",DECLINED,3500\n"));
        assertThat(contradictory.statusCode()).as(contradictory.body()).isEqualTo(422);

        assertUnknownWithMoneyHeld(payment);
        assertThat(settlementLines(payment.id())).isZero();
    }

    @Test
    void mismatchedAmountsAndUnknownReferencesDoNotBlockValidSettlementRows() throws Exception {
        SubmittedPayment mismatched = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        SubmittedPayment valid = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        assertBankCreditedOnce(mismatched);
        assertBankCreditedOnce(valid);
        UUID unmatchedReference = UUID.randomUUID();
        String file = bankSettlementFor(valid) + mismatched.id() + ",CREDITED,3501\n"
                + unmatchedReference + ",DECLINED,3500\n";

        JsonNode report = importSettlement(file);

        assertThat(report.path("resolved").intValue()).isEqualTo(1);
        assertThat(report.path("rejected").intValue()).isEqualTo(2);
        assertThat(report.path("results").get(1).path("result").stringValue()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(report.path("results").get(2).path("result").stringValue()).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(settlementLines(unmatchedReference)).isZero();
        assertThat(settlementLines(mismatched.id())).isZero();
        assertUnknownWithMoneyHeld(mismatched);
        assertPaid(valid);

        assertThat(importSettlement(bankSettlementFor(mismatched)).path("resolved").intValue()).isEqualTo(1);
        assertPaid(mismatched);
    }

    @Test
    void alreadyPaidPaymentCanBeReconciledButNotChangedByAConflictingFile() throws Exception {
        SubmittedPayment payment = submitPayment();
        worker().dispatchNext();
        assertPaid(payment);

        String contradictory = BankProtocol.SETTLEMENT_CSV_HEADER + "\n" + payment.id() + ",DECLINED,3500\n";
        JsonNode report = importSettlement(contradictory);
        assertThat(report.path("results").get(0).path("result").stringValue()).isEqualTo("FINAL_ANSWER_CONFLICT");
        assertThat(settlementLines(payment.id())).isZero();
        assertThat(importSettlement(bankSettlementFor(payment)).path("alreadyFinal").intValue()).isEqualTo(1);

        assertPaid(payment);
        assertThat(settlementLines(payment.id())).isEqualTo(1);
    }

    @Test
    void concurrentImportsOfTheSameFileSettleOneTime() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        assertBankCreditedOnce(payment);
        HttpRequest upload = importRequest(bankSettlementFor(payment)).build();

        var first = HTTP.sendAsync(upload, HttpResponse.BodyHandlers.ofString());
        var second = HTTP.sendAsync(upload, HttpResponse.BodyHandlers.ofString());
        JsonNode firstReport = settlementReport(first.get(5, TimeUnit.SECONDS));
        JsonNode secondReport = settlementReport(second.get(5, TimeUnit.SECONDS));

        assertThat(List.of(firstReport.path("results").get(0).path("result").stringValue(),
                secondReport.path("results").get(0).path("result").stringValue()))
                .containsExactlyInAnyOrder("RESOLVED", "DUPLICATE");
        assertPaid(payment);
        assertThat(settlementLines(payment.id())).isEqualTo(1);
    }

    @Test
    void creditAfterAWrongDeclineFileIsRecordedAndMakesTheLedgerUnhealthy() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        assertBankCreditedOnce(payment);
        ResolutionStore store = ledger.getBean(ResolutionStore.class);
        makeResolutionDue(payment);
        Check inFlight = store.claimNext().orElseThrow();
        long violationsBefore = bankConflicts();
        String wrong = BankProtocol.SETTLEMENT_CSV_HEADER + "\n" + payment.id() + ",DECLINED,3500\n";
        assertThat(importSettlement(wrong).path("resolved").intValue()).isEqualTo(1);
        assertThat(state(payment)).isEqualTo("REFUNDED");
        assertThat(bankConflicts()).isEqualTo(violationsBefore);

        // The resolver had already asked the bank when the wrong file was applied.
        assertThat(store.complete(inFlight, List.of(new BankClient.Attempt(Outcome.CREDITED, "late")))).isFalse();
        assertThat(bankConflicts()).isEqualTo(violationsBefore + 1);
        String genuine = bankSettlementFor(payment);
        assertThat(importSettlement(genuine).path("rejected").intValue()).isEqualTo(1);
        assertThat(importSettlement(genuine).path("rejected").intValue()).isEqualTo(1);

        assertThat(bankConflicts()).isEqualTo(violationsBefore + 1);
        List<JsonNode> saved = new ArrayList<>();
        review().path("conflicts").forEach(conflict -> {
            if (conflict.path("bankReference").stringValue().equals(payment.id().toString())) {
                saved.add(conflict);
            }
        });
        assertThat(saved).extracting(conflict -> conflict.path("source").stringValue())
                .containsExactlyInAnyOrder("SETTLEMENT_FILE", "BANK_REPLY");
        assertThat(saved).allSatisfy(conflict -> {
            assertThat(conflict.path("reason").stringValue()).isEqualTo("FINAL_ANSWER_CONFLICT");
            assertThat(conflict.path("bankAnswer").stringValue()).isEqualTo("CREDITED");
            assertThat(conflict.path("ledgerState").stringValue()).isEqualTo("REFUNDED");
        });
        assertThat(saved).anySatisfy(conflict ->
                assertThat(conflict.path("uploadedBy").stringValue()).isEqualTo("test-operator"));
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE);
        assertThat(ledgerLines(payment, "SETTLE")).isZero();
    }

    @Test
    void operatorEndpointsRefuseMissingAndWrongTokens() throws Exception {
        SubmittedPayment payment = unresolvedPayment("DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
        String file = BankProtocol.SETTLEMENT_CSV_HEADER + "\n" + payment.id() + ",DECLINED,3500\n";

        for (String token : List.of("", "wrong")) {
            assertThat(send(importRequest(file).setHeader("X-Operator-Token", token)).statusCode()).isEqualTo(401);
            assertThat(send(request(ledger, "/review").header("X-Operator-Token", token).GET()).statusCode())
                    .isEqualTo(401);
        }
        assertThat(send(request(ledger, "/review").GET()).statusCode()).isEqualTo(401);

        assertUnknownWithMoneyHeld(payment);
    }

    @Test
    void reviewListsOverduePaymentsWithTheirBankReplies() throws Exception {
        SubmittedPayment payment = unresolvedPayment("SILENT_BEFORE_CREDIT", FAULT_DELAY);
        makeResolutionDue(payment);
        resolver().resolveNext();
        jdbc().sql("UPDATE payments SET deadline_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = :id")
                .param("id", payment.id()).update();

        List<JsonNode> overdue = new ArrayList<>();
        review().path("overduePayments").forEach(item -> {
            if (item.path("paymentId").stringValue().equals(payment.id().toString())) {
                overdue.add(item);
            }
        });

        assertThat(overdue).singleElement().satisfies(item -> {
            assertThat(item.path("reason").stringValue()).isEqualTo("NO_FINAL_BANK_ANSWER");
            assertThat(item.path("checks").longValue()).isEqualTo(1);
            assertThat(item.path("latestBankReplies").get(0).stringValue()).contains("NOT_FOUND");
        });
        assertUnknownWithMoneyHeld(payment);
    }

    @Test
    void aSilentBankDoesNotMakePaymentsWaitForEachOther() throws Exception {
        List<SubmittedPayment> payments = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            SubmittedPayment payment = submitPayment();
            fault(payment, "DROP_REPLY_AFTER_CREDIT", FAULT_DELAY);
            payments.add(payment);
        }
        ledger.close();
        ledger = startLedger(true);

        // One at a time, eight 800 ms timeouts need at least 6.4 seconds.
        await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> assertThat(payments)
                .allSatisfy(payment -> assertThat(state(payment)).isEqualTo("UNKNOWN")));
        for (SubmittedPayment payment : payments) {
            assertBankCreditedOnce(payment);
        }
    }

    private JsonNode review() throws Exception {
        HttpResponse<String> response = send(request(ledger, "/review")
                .header("X-Operator-Token", OPERATOR_TOKEN).GET());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json().readTree(response.body());
    }

    private long bankConflicts() throws Exception {
        JsonNode ledgerState = json().readTree(send(request(ledger, "/invariants").GET()).body());
        for (JsonNode rule : ledgerState.path("rules")) {
            if (rule.path("name").stringValue().equals("BankAnswerConflict")) {
                assertThat(ledgerState.path("healthy").booleanValue()).isEqualTo(rule.path("violations").longValue() == 0);
                return rule.path("violations").longValue();
            }
        }
        throw new AssertionError("BankAnswerConflict is missing");
    }

    private String bankSettlementFor(SubmittedPayment payment) throws Exception {
        String date = bank.getBean(JdbcClient.class).sql("""
                SELECT CAST((recorded_at AT TIME ZONE 'UTC') AS date)
                FROM bank_simulator.credit_results WHERE bank_reference = :id
                """)
                .param("id", payment.id()).query(LocalDate.class).single().toString();
        HttpResponse<String> response = send(request(bank, "/settlement-file?date=" + date).GET());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Disposition"))
                .hasValue("attachment; filename=\"settlement-" + date + ".csv\"");
        List<String> lines = response.body().lines().toList();
        assertThat(lines.getFirst()).isEqualTo(BankProtocol.SETTLEMENT_CSV_HEADER);
        String bankRecord = lines.stream().filter(line -> line.startsWith(payment.id() + ",")).findFirst().orElseThrow();
        return BankProtocol.SETTLEMENT_CSV_HEADER + "\n" + bankRecord + "\n";
    }

    private HttpRequest.Builder importRequest(String csv) {
        return request(ledger, "/settlement-files")
                .setHeader("Content-Type", "text/csv")
                .setHeader("X-Operator-Token", OPERATOR_TOKEN)
                .POST(HttpRequest.BodyPublishers.ofString(csv));
    }

    private JsonNode importSettlement(String csv) throws Exception {
        return settlementReport(send(importRequest(csv)));
    }

    private JsonNode settlementReport(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json().readTree(response.body());
    }

    private long settlementLines(UUID reference) {
        return jdbc().sql("SELECT COUNT(*) FROM settlement_lines WHERE bank_reference = :id")
                .param("id", reference).query(Long.class).single();
    }

    private SubmittedPayment unresolvedPayment(String mode, Duration delay) throws Exception {
        SubmittedPayment payment = submitPayment();
        fault(payment, mode, delay);
        worker().dispatchNext();
        assertUnknownWithMoneyHeld(payment);
        return payment;
    }

    private void makeResolutionDue(SubmittedPayment payment) {
        jdbc().sql("UPDATE payments SET next_check_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("id", payment.id()).update();
    }

    private OffsetDateTime nextCheckAt(SubmittedPayment payment) {
        return jdbc().sql("SELECT next_check_at FROM payments WHERE id = :id")
                .param("id", payment.id()).query(OffsetDateTime.class).single();
    }

    private long resolutionAttempts(SubmittedPayment payment) {
        return jdbc().sql("SELECT resolution_attempts FROM payments WHERE id = :id")
                .param("id", payment.id()).query(Long.class).single();
    }

    private ConfigurableApplicationContext startLedger(boolean schedule) {
        return startLedger(schedule, false);
    }

    private ConfigurableApplicationContext startLedger(boolean schedule, boolean resolutionScheduled) {
        return start(IdempLedgrApplication.class,
                "--idempledgr.outbox.enabled=" + schedule,
                "--idempledgr.outbox.lease=3s",
                "--idempledgr.outbox.poll-interval=50ms",
                "--idempledgr.resolver.enabled=" + resolutionScheduled,
                "--idempledgr.resolver.poll-interval=50ms",
                "--idempledgr.bank.timeout=800ms",
                "--idempledgr.operators.test-operator=" + OPERATOR_TOKEN,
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
        UUID client = UUID.randomUUID();
        String recipient = "receiver-" + sender;
        jdbc().sql("INSERT INTO accounts (id, kind, balance_paise, owner_client_id) VALUES (:id, 'CUSTOMER', :balance, :client)")
                .param("id", sender).param("balance", OPENING_BALANCE).param("client", client).update();
        String body = """
                {"senderAccountId":"%s","recipientReference":"%s","amountPaise":%d}
                """.formatted(sender, recipient, AMOUNT);
        HttpResponse<String> response = send(request(ledger, "/payments")
                .header("X-Client-Id", client.toString())
                .header("Idempotency-Key", "outbox-test")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        UUID paymentId = UUID.fromString(json().readTree(response.body()).get("id").stringValue());
        return new SubmittedPayment(paymentId, sender, recipient, client);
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

    private UnknownPaymentResolver resolver() {
        return ledger.getBean(UnknownPaymentResolver.class);
    }

    private record SubmittedPayment(UUID id, UUID sender, String recipient, UUID client) {}
}
