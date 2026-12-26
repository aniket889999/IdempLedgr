package dev.idempledgr.outbox;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import dev.idempledgr.bank.BankClient.Attempt;
import dev.idempledgr.bank.BankProtocol.Credit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OutboxStore {
    private final JdbcClient jdbc;
    private final PaymentOutcomes outcomes;
    private final Duration lease;

    public OutboxStore(JdbcClient jdbc, PaymentOutcomes outcomes,
                       @Value("${idempledgr.outbox.lease:10s}") Duration lease) {
        this.jdbc = jdbc;
        this.outcomes = outcomes;
        this.lease = lease;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Claim> claimNext() {
        return jdbc.sql("""
                WITH next_job AS (
                    SELECT id
                    FROM outbox
                    WHERE sent_at IS NULL AND (lease_until IS NULL OR lease_until <= CURRENT_TIMESTAMP)
                    ORDER BY id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox AS job
                SET claim_token = :token, lease_until = CURRENT_TIMESTAMP + :leaseMillis * INTERVAL '1 millisecond'
                FROM next_job, payments AS p
                WHERE job.id = next_job.id AND p.id = job.payment_id
                RETURNING job.id, job.claim_token, p.id AS payment_id, p.recipient_reference, p.amount_paise
                """)
                .param("token", UUID.randomUUID())
                .param("leaseMillis", lease.toMillis())
                .query((row, index) -> new Claim(row.getLong("id"), row.getObject("claim_token", UUID.class),
                        new Credit(row.getObject("payment_id", UUID.class), row.getString("recipient_reference"),
                                row.getLong("amount_paise"))))
                .optional();
    }

    @Transactional
    public boolean complete(Claim claim, Attempt attempt) {
        int completed = jdbc.sql("""
                UPDATE outbox
                SET sent_at = CURRENT_TIMESTAMP, claim_token = NULL, lease_until = NULL
                WHERE id = :id AND claim_token = :token AND sent_at IS NULL
                """)
                .param("id", claim.id())
                .param("token", claim.token())
                .update();
        UUID reference = claim.credit().bankReference();
        outcomes.recordReply(reference, attempt.rawReply());
        if (completed == 0) {
            outcomes.recordDisagreement(reference, attempt.outcome());
            return false;
        }

        outcomes.apply(reference, attempt.outcome());
        return true;
    }

    public record Claim(long id, UUID token, Credit credit) {}
}
