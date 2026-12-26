package dev.idempledgr.resolver;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.idempledgr.bank.BankClient.Attempt;
import dev.idempledgr.bank.BankProtocol.Credit;
import dev.idempledgr.outbox.PaymentOutcomes;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ResolutionStore {
    private static final long MAX_BACKOFF_SECONDS = 300L;

    private final JdbcClient jdbc;
    private final PaymentOutcomes outcomes;
    private final Duration lease;

    public ResolutionStore(JdbcClient jdbc, PaymentOutcomes outcomes,
                           @Value("${idempledgr.resolver.lease:15s}") Duration lease) {
        this.jdbc = jdbc;
        this.outcomes = outcomes;
        this.lease = lease;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Check> claimNext() {
        return jdbc.sql("""
                WITH due AS (
                    SELECT id
                    FROM payments
                    WHERE state = 'UNKNOWN' AND next_check_at <= CURRENT_TIMESTAMP
                    ORDER BY next_check_at, id
                    LIMIT 1
                    FOR NO KEY UPDATE SKIP LOCKED
                )
                UPDATE payments AS p
                SET resolution_attempts = p.resolution_attempts + 1,
                    next_check_at = CURRENT_TIMESTAMP + :leaseMillis * INTERVAL '1 millisecond'
                FROM due
                WHERE p.id = due.id
                RETURNING p.id, p.recipient_reference, p.amount_paise, p.resolution_attempts
                """)
                .param("leaseMillis", lease.toMillis())
                .query((row, index) -> new Check(
                        new Credit(row.getObject("id", UUID.class), row.getString("recipient_reference"),
                                row.getLong("amount_paise")),
                        row.getLong("resolution_attempts")))
                .optional();
    }

    @Transactional
    public boolean complete(Check check, List<Attempt> replies) {
        UUID paymentId = check.credit().bankReference();
        long backoffSeconds = Math.min(MAX_BACKOFF_SECONDS, 1L << (int) Math.min(check.attempt(), 9L));
        // The attempt number prevents a stale worker from changing a newer check.
        int updated = jdbc.sql("""
                UPDATE payments
                SET next_check_at = CURRENT_TIMESTAMP + :delay * INTERVAL '1 second'
                WHERE id = :id AND state = 'UNKNOWN' AND resolution_attempts = :attempt
                """)
                .param("id", paymentId)
                .param("delay", backoffSeconds)
                .param("attempt", check.attempt())
                .update();
        for (Attempt reply : replies) {
            outcomes.recordReply(paymentId, reply.rawReply());
        }
        if (updated == 0) {
            outcomes.recordDisagreement(paymentId, replies.getLast().outcome());
            return false;
        }

        outcomes.apply(paymentId, replies.getLast().outcome());
        return true;
    }

    public record Check(Credit credit, long attempt) {}
}
