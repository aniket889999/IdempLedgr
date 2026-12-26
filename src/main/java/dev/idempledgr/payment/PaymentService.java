package dev.idempledgr.payment;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.idempledgr.Digests;
import dev.idempledgr.ledger.LedgerPostings;
import dev.idempledgr.outbox.DispatchBacklog;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PaymentService {
    private static final String PAYMENT_COLUMNS = """
            id, sender_account_id, recipient_reference, amount_paise, state, created_at, deadline_at,
            (state = 'UNKNOWN' AND deadline_at <= CURRENT_TIMESTAMP) AS review_required
            """;

    private final JdbcClient jdbc;
    private final LedgerPostings postings;
    private final DispatchBacklog backlog;

    public PaymentService(JdbcClient jdbc, LedgerPostings postings, DispatchBacklog backlog) {
        this.jdbc = jdbc;
        this.postings = postings;
        this.backlog = backlog;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Submission submit(UUID clientId, String key, Draft draft) {
        // Check ownership first so a reused key cannot reveal more than a fresh one.
        boolean ownsSender = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM accounts
                               WHERE id = :sender AND kind = 'CUSTOMER' AND owner_client_id = :client)
                """)
                .param("sender", draft.senderAccountId())
                .param("client", clientId)
                .query(Boolean.class)
                .single();
        if (!ownsSender) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Sender account not found");
        }

        byte[] requestHash = hash(draft);
        Optional<Payment> created = jdbc.sql("""
                INSERT INTO payments (id, client_id, idempotency_key, request_hash, sender_account_id,
                                      recipient_reference, amount_paise, deadline_at)
                SELECT :id, :client, :key, :hash, id, :recipient, :amount, CURRENT_TIMESTAMP + INTERVAL '24 hours'
                FROM accounts
                WHERE id = :sender AND kind = 'CUSTOMER' AND owner_client_id = :client
                ON CONFLICT (client_id, idempotency_key) DO NOTHING
                RETURNING
                """ + PAYMENT_COLUMNS)
                .param("id", UUID.randomUUID())
                .param("client", clientId)
                .param("key", key)
                .param("hash", requestHash)
                .param("sender", draft.senderAccountId())
                .param("recipient", draft.recipientReference())
                .param("amount", draft.amountPaise())
                .query(PaymentService::mapPayment)
                .optional();

        if (created.isEmpty()) {
            return replay(clientId, key, requestHash);
        }
        // Retries of accepted payments are answered above even while the queue is full.
        if (backlog.isFull()) {
            throw new QueueFull();
        }

        // A payment foreign key also locks this account's key. This balance lock
        // can coexist with those key locks while serializing all balance updates.
        long balance = jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :sender FOR NO KEY UPDATE")
                .param("sender", draft.senderAccountId())
                .query(Long.class)
                .single();
        if (balance < draft.amountPaise()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Insufficient funds");
        }

        Payment payment = created.get();
        postings.hold(payment.id());
        jdbc.sql("INSERT INTO outbox (payment_id) VALUES (:id)").param("id", payment.id()).update();
        return new Submission(payment, true);
    }

    private Submission replay(UUID clientId, String key, byte[] requestHash) {
        // This separate statement can see a competing insert that just committed.
        SavedRequest original = jdbc.sql("SELECT " + PAYMENT_COLUMNS + """
                , request_hash FROM payments WHERE client_id = :client AND idempotency_key = :key
                """)
                .param("client", clientId)
                .param("key", key)
                .query((row, index) -> new SavedRequest(mapPayment(row, index), row.getBytes("request_hash")))
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Sender account not found"));
        if (!Arrays.equals(original.requestHash(), requestHash)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Idempotency-Key is already used for a different request");
        }
        return new Submission(original.payment(), false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PaymentDetails get(UUID clientId, UUID paymentId) {
        Payment payment = jdbc.sql("SELECT " + PAYMENT_COLUMNS + """
                FROM payments WHERE id = :id AND client_id = :client
                """)
                .param("id", paymentId)
                .param("client", clientId)
                .query(PaymentService::mapPayment)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found"));
        List<Posting> history = jdbc.sql("""
                SELECT posting_type, MIN(created_at) AS posted_at
                FROM ledger_entries
                WHERE payment_id = :id
                GROUP BY posting_type
                ORDER BY MIN(id)
                """)
                .param("id", paymentId)
                .query((row, index) -> new Posting(row.getString("posting_type"),
                        row.getObject("posted_at", OffsetDateTime.class)))
                .list();
        return new PaymentDetails(payment, history);
    }

    private static Payment mapPayment(ResultSet row, int index) throws SQLException {
        return new Payment(
                row.getObject("id", UUID.class),
                row.getObject("sender_account_id", UUID.class),
                row.getString("recipient_reference"),
                row.getLong("amount_paise"),
                row.getString("state"),
                row.getObject("created_at", OffsetDateTime.class),
                row.getObject("deadline_at", OffsetDateTime.class),
                row.getBoolean("review_required"));
    }

    private static byte[] hash(Draft draft) {
        // The UUID and integer cannot contain a line break. The reference is last.
        String canonical = draft.senderAccountId() + "\n" + draft.amountPaise() + "\n" + draft.recipientReference();
        return Digests.sha256(canonical.getBytes(StandardCharsets.UTF_8));
    }

    private static final class QueueFull extends ResponseStatusException {
        QueueFull() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "Too many payments are waiting for the bank. Retry with the same Idempotency-Key.");
        }

        @Override
        public HttpHeaders getHeaders() {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, "5");
            return headers;
        }
    }

    public record Draft(UUID senderAccountId, String recipientReference, long amountPaise) {}

    public record Payment(UUID id, UUID senderAccountId, String recipientReference, long amountPaise,
                   String state, OffsetDateTime createdAt, OffsetDateTime deadlineAt, boolean reviewRequired) {}

    record Posting(String type, OffsetDateTime postedAt) {}

    record PaymentDetails(Payment payment, List<Posting> history) {}

    public record Submission(Payment payment, boolean created) {}

    private record SavedRequest(Payment payment, byte[] requestHash) {}
}
