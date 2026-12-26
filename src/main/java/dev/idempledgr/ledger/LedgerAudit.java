package dev.idempledgr.ledger;

import java.util.List;

import dev.idempledgr.ledger.LedgerDiagnostics.Rule;
import dev.idempledgr.ledger.LedgerDiagnostics.Snapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the live check fast. Finished payments are verified once and sealed, so the live check reads
 * only unsealed ones. A full audit still rereads every payment on a slower schedule.
 */
@Component
public class LedgerAudit {
    private static final Logger LOG = LoggerFactory.getLogger(LedgerAudit.class);
    private static final int BATCH = 2_000;
    private static final long SEAL_LOCK = 4_920_331L;

    private final JdbcClient jdbc;
    private final LedgerDiagnostics diagnostics;
    private final TransactionTemplate transaction;
    private volatile double lastFullViolations = Double.NaN;

    public LedgerAudit(JdbcClient jdbc, LedgerDiagnostics diagnostics, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.diagnostics = diagnostics;
        this.transaction = transaction;
    }

    @Scheduled(fixedDelayString = "${idempledgr.audit.seal-interval:1s}")
    public void sealFinishedPayments() {
        int sealed;
        do {
            sealed = transaction.execute(status -> sealBatch());
        } while (sealed == BATCH);
    }

    @Scheduled(initialDelayString = "${idempledgr.audit.full-delay:1m}",
            fixedDelayString = "${idempledgr.audit.full-interval:1h}")
    public Snapshot auditEverything() {
        Snapshot result = diagnostics.fullSnapshot();
        lastFullViolations = result.violations();
        if (!result.healthy()) {
            List<Rule> broken = result.rules().stream().filter(rule -> rule.violations() > 0).toList();
            LOG.error("The full ledger audit found violations: {}", broken);
        }
        return result;
    }

    /** NaN until the first full audit finishes. */
    double lastFullViolations() {
        return lastFullViolations;
    }

    private int sealBatch() {
        // One ledger instance seals at a time, so the running totals never deadlock.
        boolean mine = jdbc.sql("SELECT pg_try_advisory_xact_lock(:lock)").param("lock", SEAL_LOCK)
                .query(Boolean.class).single();
        if (!mine) {
            return 0;
        }
        // A payment with wrong postings stays unsealed, so the live check keeps reporting it.
        return jdbc.sql("""
                WITH finished AS (
                    SELECT p.id FROM payments p
                    WHERE p.audited_at IS NULL AND p.state IN ('PAID', 'REFUNDED')
                      AND EXISTS (SELECT 1 FROM outbox o WHERE o.payment_id = p.id)
                      AND (SELECT COUNT(*) = 4
                              AND COUNT(*) FILTER (WHERE e.posting_type = 'HOLD') = 2
                              AND COUNT(*) FILTER (WHERE e.posting_type =
                                    CASE p.state WHEN 'PAID' THEN 'SETTLE' ELSE 'REFUND' END) = 2
                              AND SUM(e.delta_paise) FILTER (WHERE e.posting_type = 'HOLD') = 0
                              AND SUM(e.delta_paise) = 0
                           FROM ledger_entries e WHERE e.payment_id = p.id)
                    LIMIT :batch
                    FOR NO KEY UPDATE OF p SKIP LOCKED
                ), sealed AS (
                    UPDATE payments p SET audited_at = CURRENT_TIMESTAMP
                    FROM finished WHERE p.id = finished.id
                    RETURNING p.id
                ), totals AS (
                    INSERT INTO audited_balances AS b (account_id, delta_paise)
                    SELECT e.account_id, SUM(e.delta_paise)
                    FROM sealed JOIN ledger_entries e ON e.payment_id = sealed.id
                    GROUP BY e.account_id
                    ON CONFLICT (account_id) DO UPDATE SET delta_paise = b.delta_paise + EXCLUDED.delta_paise
                )
                SELECT COUNT(*) FROM sealed
                """)
                .param("batch", BATCH)
                .query(Integer.class).single();
    }
}
