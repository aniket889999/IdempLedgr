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
        } else if (outcome == null || outcome == Outcome.NOT_FOUND) {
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
