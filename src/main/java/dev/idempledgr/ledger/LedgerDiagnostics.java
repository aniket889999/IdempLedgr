package dev.idempledgr.ledger;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LedgerDiagnostics {
    private final JdbcClient jdbc;

    public LedgerDiagnostics(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Checks every payment that is not sealed yet, on top of the totals of sealed ones. */
    public Snapshot snapshot() {
        return check("SELECT * FROM payments WHERE audited_at IS NULL",
                "SELECT account_id, delta_paise FROM audited_balances", List.of());
    }

    /** Rereads every payment and posting, including the totals the fast check relies on. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot fullSnapshot() {
        long wrongTotals = jdbc.sql("""
                WITH sealed AS (
                    SELECT e.account_id, SUM(e.delta_paise) AS delta
                    FROM payments p JOIN ledger_entries e ON e.payment_id = p.id
                    WHERE p.audited_at IS NOT NULL
                    GROUP BY e.account_id
                )
                SELECT COUNT(*) FROM sealed FULL JOIN audited_balances b USING (account_id)
                WHERE COALESCE(sealed.delta, 0) <> COALESCE(b.delta_paise, 0)
                """).query(Long.class).single();
        return check("SELECT * FROM payments", "SELECT account_id, delta_paise FROM audited_balances WHERE FALSE",
                List.of(new Rule("SealedTotalsMatch", wrongTotals)));
    }

    private Snapshot check(String paymentsToRead, String startingTotals, List<Rule> extraRules) {
        return jdbc.sql("WITH checked AS (" + paymentsToRead + "), starting AS (" + startingTotals + """
                ), lines AS (
                    SELECT e.* FROM checked c JOIN ledger_entries e ON e.payment_id = c.id
                ), activity AS (
                    SELECT account_id, SUM(delta_paise) AS delta
                    FROM (SELECT account_id, delta_paise FROM lines UNION ALL SELECT * FROM starting) moved
                    GROUP BY account_id
                ), balances AS (
                    SELECT
                        COALESCE(SUM(a.opening_balance_paise), 0) AS opening,
                        COALESCE(SUM(a.balance_paise), 0) AS customers,
                        COALESCE(SUM(e.delta) FILTER (WHERE a.kind = 'IN_TRANSIT'), 0) AS in_transit,
                        COALESCE(SUM(e.delta) FILTER (WHERE a.kind = 'SETTLEMENT'), 0) AS settlement,
                        COUNT(*) FILTER (WHERE a.balance_paise < 0) AS negative,
                        COUNT(*) FILTER (
                            WHERE a.kind = 'CUSTOMER'
                              AND a.balance_paise <> a.opening_balance_paise + COALESCE(e.delta, 0)
                        ) AS balance_mismatches
                    FROM accounts a LEFT JOIN activity e ON e.account_id = a.id
                ), posting_totals AS (
                    SELECT payment_id, posting_type, COUNT(*) AS lines, SUM(delta_paise) AS net
                    FROM lines
                    GROUP BY payment_id, posting_type
                ), payment_postings AS (
                    SELECT payment_id,
                           COUNT(*) FILTER (WHERE posting_type = 'HOLD') AS holds,
                           COUNT(*) FILTER (WHERE posting_type = 'SETTLE') AS settlements,
                           COUNT(*) FILTER (WHERE posting_type = 'REFUND') AS refunds
                    FROM posting_totals
                    GROUP BY payment_id
                ), double_debits AS (
                    SELECT e.payment_id
                    FROM lines e JOIN accounts a ON e.account_id = a.id
                    WHERE a.kind = 'CUSTOMER' AND e.delta_paise < 0
                    GROUP BY e.payment_id
                    HAVING COUNT(*) > 1
                )
                SELECT b.*,
                       (SELECT COUNT(*) FROM posting_totals WHERE lines <> 2 OR net <> 0) AS unbalanced,
                       (SELECT COUNT(*) FROM double_debits) AS repeated_debits,
                       (SELECT COUNT(*) FROM payment_postings WHERE settlements > 0 AND refunds > 0) AS paid_and_refunded,
                       (SELECT COUNT(*) FROM checked p
                        LEFT JOIN payment_postings pp ON pp.payment_id = p.id
                        LEFT JOIN outbox o ON o.payment_id = p.id
                        WHERE pp.holds IS DISTINCT FROM 1 OR o.id IS NULL
                           OR pp.settlements IS DISTINCT FROM CASE WHEN p.state = 'PAID' THEN 1 ELSE 0 END
                           OR pp.refunds IS DISTINCT FROM CASE WHEN p.state = 'REFUNDED' THEN 1 ELSE 0 END
                       ) AS incomplete_payments,
                       (SELECT COUNT(DISTINCT c.bank_reference) FROM settlement_conflicts c
                        WHERE c.reason IN ('FINAL_ANSWER_CONFLICT', 'STORED_LINE_CONFLICT')
                          AND NOT EXISTS (SELECT 1 FROM conflict_resolutions r WHERE r.conflict_id = c.id)
                       ) AS bank_conflicts
                FROM balances b
                """)
                .query((row, index) -> mapSnapshot(row, extraRules))
                .single();
    }

    public long undispatchedPayments() {
        return jdbc.sql("SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL")
                .query(Long.class).single();
    }

    public long unknownPayments() {
        return jdbc.sql("SELECT COUNT(*) FROM payments WHERE state = 'UNKNOWN'")
                .query(Long.class).single();
    }

    public long oldestUnknownSeconds() {
        return jdbc.sql("""
                SELECT GREATEST(0, EXTRACT(EPOCH FROM CURRENT_TIMESTAMP - MIN(COALESCE(unknown_since, created_at))))::BIGINT
                FROM payments
                WHERE state = 'UNKNOWN'
                """)
                .query(Long.class).single();
    }

    public long reviewRequiredPayments() {
        return jdbc.sql("SELECT COUNT(*) FROM payments WHERE state = 'UNKNOWN' AND deadline_at <= CURRENT_TIMESTAMP")
                .query(Long.class).single();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<AccountStatement> statement(UUID clientId, UUID accountId) {
        return jdbc.sql("""
                SELECT balance_paise FROM accounts WHERE id = :id AND kind = 'CUSTOMER' AND owner_client_id = :client
                """)
                .param("id", accountId)
                .param("client", clientId)
                .query(Long.class).optional()
                .map(balance -> new AccountStatement(accountId, balance.toString(), entries(accountId)));
    }

    private List<StatementEntry> entries(UUID accountId) {
        return jdbc.sql("""
                SELECT id, payment_id, posting_type, delta_paise, created_at
                FROM ledger_entries WHERE account_id = :id ORDER BY id DESC LIMIT 100
                """)
                .param("id", accountId)
                .query((row, index) -> new StatementEntry(row.getLong("id"), row.getObject("payment_id", UUID.class),
                        row.getString("posting_type"), row.getString("delta_paise"),
                        row.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    private static Snapshot mapSnapshot(ResultSet row, List<Rule> extraRules) throws SQLException {
        BigDecimal opening = row.getBigDecimal("opening");
        BigDecimal customers = row.getBigDecimal("customers");
        BigDecimal inTransit = row.getBigDecimal("in_transit");
        BigDecimal settlement = row.getBigDecimal("settlement");
        BigDecimal total = customers.add(inTransit).add(settlement);
        List<Rule> rules = new ArrayList<>(List.of(
                new Rule("MoneyConserved", total.compareTo(opening) == 0 ? 0 : 1),
                new Rule("BalancedPostings", row.getLong("unbalanced")),
                new Rule("NoDoubleDebit", row.getLong("repeated_debits")),
                new Rule("NoNegativeBalance", row.getLong("negative")),
                new Rule("NeverPaidAndRefunded", row.getLong("paid_and_refunded")),
                new Rule("BalanceMatchesLedger", row.getLong("balance_mismatches")),
                new Rule("CompletePaymentPostings", row.getLong("incomplete_payments")),
                // Open conflicts between a final bank answer and money the ledger already moved.
                new Rule("BankAnswerConflict", row.getLong("bank_conflicts"))));
        rules.addAll(extraRules);
        long violations = rules.stream().mapToLong(Rule::violations).sum();
        return new Snapshot(opening.toPlainString(), customers.toPlainString(), inTransit.toPlainString(),
                settlement.toPlainString(), total.toPlainString(), violations == 0, violations, rules);
    }

    public record Snapshot(String openingPaise, String customerPaise, String inTransitPaise,
                           String settledPaise, String totalPaise, boolean healthy, long violations, List<Rule> rules) {}

    public record Rule(String name, long violations) {}

    public record AccountStatement(UUID accountId, String balancePaise, List<StatementEntry> entries) {}

    public record StatementEntry(long id, UUID paymentId, String postingType, String deltaPaise,
                                 OffsetDateTime createdAt) {}
}
