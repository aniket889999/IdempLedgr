package dev.idempledgr.ledger;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {"idempledgr.outbox.enabled=false", "idempledgr.resolver.enabled=false"})
@Testcontainers
class LedgerPostingsTest {
    private static final long OPENING_BALANCE = 10_000L;
    private static final long AMOUNT = 3_500L;

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private LedgerPostings postings;

    @Autowired
    private TransactionTemplate transactions;

    @Test
    void holdDebitsWholePaiseAndCommitsWithPaymentAndOutbox() {
        long openingBalance = 5_000_000_100L;
        long amount = 2_500_000_000L;
        Payment payment = acceptPayment(openingBalance, amount);

        assertThat(balance(payment)).isEqualTo(openingBalance - amount);
        assertThat(state(payment)).isEqualTo("PENDING");
        assertThat(outboxRows(payment)).isEqualTo(1);
        assertPosting(payment, "HOLD", new Line("CUSTOMER", -amount), new Line("IN_TRANSIT", amount));
    }

    @Test
    void creditConfirmationMovesTheHoldToSettlement() {
        Payment payment = acceptPayment(OPENING_BALANCE, AMOUNT);

        inTransaction(() -> {
            recordFinalAnswer(payment, "PAID", "CREDITED");
            postings.settle(payment.id());
        });

        assertThat(state(payment)).isEqualTo("PAID");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE - AMOUNT);
        assertPosting(payment, "SETTLE", new Line("IN_TRANSIT", -AMOUNT), new Line("SETTLEMENT", AMOUNT));
    }

    @Test
    void finalDeclineMovesTheHoldBackToTheSender() {
        Payment payment = acceptPayment(OPENING_BALANCE, AMOUNT);

        inTransaction(() -> {
            recordFinalAnswer(payment, "REFUNDED", "DECLINED");
            postings.refund(payment.id());
        });

        assertThat(state(payment)).isEqualTo("REFUNDED");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE);
        assertPosting(payment, "REFUND", new Line("IN_TRANSIT", -AMOUNT), new Line("CUSTOMER", AMOUNT));
    }

    @Test
    void unknownPaymentCannotCommitARefund() {
        Payment payment = acceptPayment(OPENING_BALANCE, AMOUNT);
        jdbc.sql("UPDATE payments SET state = 'UNKNOWN' WHERE id = :id")
                .param("id", payment.id())
                .update();

        assertDatabaseRejects(() -> inTransaction(() -> postings.refund(payment.id())),
                "23514", "Ledger line does not match");
        assertDatabaseRejects(() -> recordFinalAnswer(payment, "REFUNDED", "NOT_FOUND"),
                "23514", "payments_final_answer_matches_state");

        assertThat(state(payment)).isEqualTo("UNKNOWN");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE - AMOUNT);
        assertThat(lineCount(payment)).isEqualTo(2);
    }

    @Test
    void creditedPaymentCannotAlsoCommitARefund() {
        Payment payment = acceptPayment(OPENING_BALANCE, AMOUNT);
        inTransaction(() -> {
            recordFinalAnswer(payment, "PAID", "CREDITED");
            postings.settle(payment.id());
        });

        assertDatabaseRejects(() -> inTransaction(() -> postings.refund(payment.id())),
                "23505", "ledger_one_final_posting_per_payment");
        assertDatabaseRejects(() -> recordFinalAnswer(payment, "REFUNDED", "DECLINED"),
                "23514", "A final payment state must commit with its matching ledger posting");

        assertThat(state(payment)).isEqualTo("PAID");
        assertThat(balance(payment)).isEqualTo(OPENING_BALANCE - AMOUNT);
        assertThat(lineCount(payment)).isEqualTo(4);
    }

    @Test
    void oneLedgerLineCannotCommit() {
        Payment payment = openAccount(OPENING_BALANCE);

        assertDatabaseRejects(() -> inTransaction(() -> {
            insertPayment(payment, AMOUNT);
            insertOutbox(payment);
            insertHoldLine(payment, "CUSTOMER", -AMOUNT);
        }), "23514", "A ledger posting must have two lines that sum to zero");

        assertAcceptanceRolledBack(payment, OPENING_BALANCE);
    }

    @Test
    void unequalLedgerLinesCannotCommit() {
        Payment payment = openAccount(OPENING_BALANCE);

        assertDatabaseRejects(() -> inTransaction(() -> {
            insertPayment(payment, AMOUNT);
            insertOutbox(payment);
            insertHoldLine(payment, "CUSTOMER", -AMOUNT);
            insertHoldLine(payment, "IN_TRANSIT", AMOUNT - 1);
        }), "23514", "A ledger posting must have two lines that sum to zero");

        assertAcceptanceRolledBack(payment, OPENING_BALANCE);
    }

    @Test
    void debitAndPaymentRollBackWhenTheirOutboxRowIsMissing() {
        Payment payment = openAccount(OPENING_BALANCE);

        assertDatabaseRejects(() -> inTransaction(() -> {
            insertPayment(payment, AMOUNT);
            postings.hold(payment.id());
        }), "23514", "A payment must commit with its hold and outbox row");

        assertAcceptanceRolledBack(payment, OPENING_BALANCE);
    }

    @Test
    void debitAndOutboxRollBackWhenTheSenderCannotCoverTheAmount() {
        Payment payment = openAccount(AMOUNT - 1);

        assertDatabaseRejects(() -> inTransaction(() -> {
            insertPayment(payment, AMOUNT);
            insertOutbox(payment);
            postings.hold(payment.id());
        }), "23514", "accounts_balance_is_valid");

        assertAcceptanceRolledBack(payment, AMOUNT - 1);
    }

    @Test
    void committedLedgerLinesAreAppendOnly() {
        Payment payment = acceptPayment(OPENING_BALANCE, AMOUNT);

        assertDatabaseRejects(() -> jdbc.sql("DELETE FROM ledger_entries WHERE payment_id = :id")
                .param("id", payment.id()).update(), "23514", "Ledger entries are append-only");

        assertPosting(payment, "HOLD", new Line("CUSTOMER", -AMOUNT), new Line("IN_TRANSIT", AMOUNT));
    }

    @Test
    void committedAmountCannotChangeUnderTheSameBankReference() {
        Payment payment = acceptPayment(OPENING_BALANCE, AMOUNT);

        assertDatabaseRejects(() -> jdbc.sql("UPDATE payments SET amount_paise = :amount WHERE id = :id")
                .param("amount", AMOUNT + 1).param("id", payment.id()).update(),
                "23514", "The original payment request is immutable");

        assertPosting(payment, "HOLD", new Line("CUSTOMER", -AMOUNT), new Line("IN_TRANSIT", AMOUNT));
    }

    private Payment acceptPayment(long openingBalance, long amount) {
        Payment payment = openAccount(openingBalance);
        inTransaction(() -> {
            insertPayment(payment, amount);
            insertOutbox(payment);
            postings.hold(payment.id());
        });
        return payment;
    }

    private Payment openAccount(long openingBalance) {
        Payment payment = new Payment(UUID.randomUUID(), UUID.randomUUID());
        jdbc.sql("INSERT INTO accounts (id, kind, balance_paise) VALUES (:sender, 'CUSTOMER', :balance)")
                .param("sender", payment.sender())
                .param("balance", openingBalance)
                .update();
        return payment;
    }

    private void insertPayment(Payment payment, long amount) {
        jdbc.sql("""
                INSERT INTO payments (id, client_id, idempotency_key, request_hash,
                                      sender_account_id, recipient_reference, amount_paise, deadline_at)
                VALUES (:id, :sender, 'ledger-test', :hash, :sender, 'simulated-recipient',
                        :amount, CURRENT_TIMESTAMP + INTERVAL '1 day')
                """)
                .param("id", payment.id())
                .param("sender", payment.sender())
                .param("hash", new byte[32])
                .param("amount", amount)
                .update();
    }

    private void insertOutbox(Payment payment) {
        jdbc.sql("INSERT INTO outbox (payment_id) VALUES (:id)").param("id", payment.id()).update();
    }

    private void insertHoldLine(Payment payment, String kind, long delta) {
        jdbc.sql("""
                INSERT INTO ledger_entries (payment_id, posting_type, account_id, delta_paise)
                SELECT :id, 'HOLD', id, :delta
                FROM accounts
                WHERE kind = :kind AND (kind <> 'CUSTOMER' OR id = :sender)
                """)
                .param("id", payment.id())
                .param("sender", payment.sender())
                .param("kind", kind)
                .param("delta", delta)
                .update();
    }

    private void recordFinalAnswer(Payment payment, String state, String answer) {
        jdbc.sql("UPDATE payments SET state = :state, final_bank_answer = :answer WHERE id = :id")
                .param("state", state)
                .param("answer", answer)
                .param("id", payment.id())
                .update();
    }

    private long balance(Payment payment) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :sender")
                .param("sender", payment.sender()).query(Long.class).single();
    }

    private String state(Payment payment) {
        return jdbc.sql("SELECT state FROM payments WHERE id = :id")
                .param("id", payment.id()).query(String.class).optional().orElse(null);
    }

    private long outboxRows(Payment payment) {
        return jdbc.sql("SELECT COUNT(*) FROM outbox WHERE payment_id = :id")
                .param("id", payment.id()).query(Long.class).single();
    }

    private long lineCount(Payment payment) {
        return jdbc.sql("SELECT COUNT(*) FROM ledger_entries WHERE payment_id = :id")
                .param("id", payment.id()).query(Long.class).single();
    }

    private void assertPosting(Payment payment, String type, Line debit, Line credit) {
        assertThat(jdbc.sql("""
                SELECT a.kind, e.delta_paise
                FROM ledger_entries e JOIN accounts a ON a.id = e.account_id
                WHERE e.payment_id = :id AND e.posting_type = :type
                """)
                .param("id", payment.id()).param("type", type)
                .query((row, index) -> new Line(row.getString("kind"), row.getLong("delta_paise")))
                .list())
                .containsExactlyInAnyOrder(debit, credit);

        assertThat(jdbc.sql("""
                SELECT SUM(delta_paise) FROM ledger_entries
                WHERE payment_id = :id AND posting_type = :type
                """)
                .param("id", payment.id()).param("type", type).query(BigDecimal.class).single()).isZero();
    }

    private void assertAcceptanceRolledBack(Payment payment, long openingBalance) {
        assertThat(balance(payment)).isEqualTo(openingBalance);
        assertThat(state(payment)).isNull();
        assertThat(lineCount(payment)).isZero();
        assertThat(outboxRows(payment)).isZero();
    }

    private void inTransaction(Runnable action) {
        transactions.executeWithoutResult(status -> action.run());
    }

    private static void assertDatabaseRejects(Runnable action, String sqlState, String message) {
        assertThatThrownBy(action::run)
                .rootCause()
                .isInstanceOfSatisfying(SQLException.class, error -> {
                    assertThat(error.getSQLState()).isEqualTo(sqlState);
                    assertThat(error.getMessage()).contains(message);
                });
    }

    private record Payment(UUID id, UUID sender) {}

    private record Line(String accountKind, long deltaPaise) {}
}
