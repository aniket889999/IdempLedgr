package dev.idempledgr.outbox;

import java.util.UUID;

import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.ledger.LedgerPostings;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@Transactional(propagation = Propagation.MANDATORY)
public class PaymentOutcomes {
    private final JdbcClient jdbc;
    private final LedgerPostings postings;

    public PaymentOutcomes(JdbcClient jdbc, LedgerPostings postings) {
        this.jdbc = jdbc;
        this.postings = postings;
    }

    public void recordReply(UUID paymentId, String rawReply) {
        if (rawReply != null) {
            jdbc.sql("INSERT INTO bank_replies (bank_reference, raw_reply) VALUES (:id, :raw)")
                    .param("id", paymentId)
                    .param("raw", rawReply)
                    .update();
        }
    }

    public void apply(UUID paymentId, Outcome outcome) {
        if (outcome == Outcome.CREDITED && finish(paymentId, "PAID", outcome)) {
            postings.settle(paymentId);
        } else if (outcome == Outcome.DECLINED && finish(paymentId, "REFUNDED", outcome)) {
            postings.refund(paymentId);
        } else if (outcome == Outcome.CREDITED || outcome == Outcome.DECLINED) {
            recordDisagreement(paymentId, outcome);
        } else {
            jdbc.sql("""
                    UPDATE payments
                    SET state = 'UNKNOWN', unknown_since = CURRENT_TIMESTAMP,
                        next_check_at = CURRENT_TIMESTAMP + INTERVAL '1 second'
                    WHERE id = :id AND state = 'PENDING'
                    """)
                    .param("id", paymentId)
                    .update();
        }
    }

    /** Keeps a late final reply that contradicts the ledger. The payment and its postings stay as they are. */
    public void recordDisagreement(UUID paymentId, Outcome outcome) {
        if (outcome != Outcome.CREDITED && outcome != Outcome.DECLINED) {
            return;
        }
        jdbc.sql("""
                INSERT INTO settlement_conflicts (bank_reference, reason, bank_answer, ledger_state, source)
                SELECT id, 'FINAL_ANSWER_CONFLICT', :answer, state, 'BANK_REPLY'
                FROM payments
                WHERE id = :id AND final_bank_answer IS NOT NULL AND final_bank_answer <> :answer
                ON CONFLICT DO NOTHING
                """)
                .param("id", paymentId)
                .param("answer", outcome.name())
                .update();
    }

    private boolean finish(UUID paymentId, String state, Outcome outcome) {
        return jdbc.sql("""
                UPDATE payments
                SET state = :state, final_bank_answer = :answer, next_check_at = NULL
                WHERE id = :id AND state IN ('PENDING', 'UNKNOWN')
                """)
                .param("id", paymentId)
                .param("state", state)
                .param("answer", outcome.name())
                .update() == 1;
    }
}
