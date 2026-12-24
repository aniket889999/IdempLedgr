package dev.idempledgr.ledger;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class LedgerPostings {
    private final JdbcClient jdbc;

    public LedgerPostings(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void hold(UUID paymentId) {
        append(paymentId, "HOLD", "CUSTOMER", "IN_TRANSIT");
    }

    public void settle(UUID paymentId) {
        append(paymentId, "SETTLE", "IN_TRANSIT", "SETTLEMENT");
    }

    public void refund(UUID paymentId) {
        append(paymentId, "REFUND", "IN_TRANSIT", "CUSTOMER");
    }

    private void append(UUID paymentId, String postingType, String debitKind, String creditKind) {
        // PostgreSQL applies the customer line to the balance in this transaction.
        int lines = jdbc.sql("""
                INSERT INTO ledger_entries (payment_id, posting_type, account_id, delta_paise)
                SELECT p.id, :postingType, a.id,
                       CASE WHEN a.kind = :debitKind THEN -p.amount_paise ELSE p.amount_paise END
                FROM payments AS p
                CROSS JOIN accounts AS a
                WHERE p.id = :paymentId
                  AND a.kind IN (:debitKind, :creditKind)
                  AND (a.kind <> 'CUSTOMER' OR a.id = p.sender_account_id)
                """)
                .param("paymentId", paymentId)
                .param("postingType", postingType)
                .param("debitKind", debitKind)
                .param("creditKind", creditKind)
                .update();

        if (lines != 2) {
            throw new IllegalStateException("Expected two ledger lines for payment " + paymentId);
        }
    }
}
