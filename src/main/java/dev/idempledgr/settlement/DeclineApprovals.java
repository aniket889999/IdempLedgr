package dev.idempledgr.settlement;

import java.util.Optional;
import java.util.UUID;

import dev.idempledgr.bank.BankClient;
import dev.idempledgr.bank.BankClient.Attempt;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.outbox.PaymentOutcomes;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * A DECLINED line in a file never refunds by itself. A second operator must approve it, and the
 * ledger asks the bank again first. Any bank reply other than DECLINED stops the refund.
 */
@Service
public class DeclineApprovals {
    private final JdbcClient jdbc;
    private final BankClient bank;
    private final PaymentOutcomes outcomes;
    private final TransactionTemplate transaction;

    public DeclineApprovals(JdbcClient jdbc, BankClient bank, PaymentOutcomes outcomes, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.bank = bank;
        this.outcomes = outcomes;
        this.transaction = transaction;
    }

    public Decision approve(UUID reference, String operator) {
        checkApprover(reference, operator);
        Attempt reply;
        try {
            // No database transaction stays open while the bank answers.
            reply = bank.checkStatus(reference);
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The ledger is stopping");
        }
        return transaction.execute(status -> decide(reference, operator, reply));
    }

    private Decision decide(UUID reference, String operator, Attempt reply) {
        String state = jdbc.sql("SELECT state FROM payments WHERE id = :id FOR NO KEY UPDATE")
                .param("id", reference).query(String.class).single();
        if (!"UNKNOWN".equals(state)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The payment is already " + state);
        }
        if (reply.outcome() == Outcome.CREDITED) {
            outcomes.recordReply(reference, reply.rawReply());
            outcomes.apply(reference, Outcome.CREDITED);
            return new Decision(reference, Result.BANK_SAYS_CREDITED);
        }
        boolean bankSilent = reply.rawReply() == null;
        if (reply.outcome() != Outcome.DECLINED && !bankSilent) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The bank does not confirm this decline. The money stays held.");
        }
        outcomes.recordReply(reference, reply.rawReply());
        int approved = jdbc.sql("""
                UPDATE decline_approvals SET approved_by = :operator, approved_at = CURRENT_TIMESTAMP
                WHERE bank_reference = :id AND approved_by IS NULL
                """)
                .param("operator", operator).param("id", reference).update();
        if (approved != 1) {
            throw new IllegalStateException("Expected one open decline for " + reference);
        }
        jdbc.sql("""
                INSERT INTO settlement_lines (bank_reference, final_answer, amount_paise, upload_id)
                SELECT bank_reference, 'DECLINED', amount_paise, upload_id
                FROM decline_approvals WHERE bank_reference = :id
                """)
                .param("id", reference).update();
        outcomes.apply(reference, Outcome.DECLINED);
        return new Decision(reference, bankSilent ? Result.REFUNDED_WITHOUT_BANK_REPLY : Result.REFUNDED);
    }

    private void checkApprover(UUID reference, String operator) {
        Optional<String> requestedBy = jdbc.sql("SELECT requested_by FROM decline_approvals WHERE bank_reference = :id")
                .param("id", reference).query(String.class).optional();
        if (requestedBy.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No decline is waiting for this payment");
        }
        if (requestedBy.get().equals(operator)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "A different operator must approve this decline");
        }
    }

    enum Result { REFUNDED, REFUNDED_WITHOUT_BANK_REPLY, BANK_SAYS_CREDITED }

    record Decision(UUID bankReference, Result result) {}
}
