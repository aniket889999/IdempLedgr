package dev.idempledgr.review;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Read-only evidence for people. Only a final bank answer can move the held money. */
@Service
public class ReviewQueue {
    private static final int MAX_ITEMS = 100;
    private static final int MAX_REPLIES = 5;

    private final JdbcClient jdbc;

    public ReviewQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Review read() {
        return new Review(overduePayments(), conflicts());
    }

    private List<OverduePayment> overduePayments() {
        return jdbc.sql("""
                SELECT p.id, p.amount_paise, p.resolution_attempts, p.deadline_at, p.next_check_at,
                       GREATEST(0, EXTRACT(EPOCH FROM CURRENT_TIMESTAMP - COALESCE(p.unknown_since, p.created_at)))::BIGINT
                           AS unknown_seconds,
                       ARRAY(SELECT r.raw_reply FROM bank_replies r WHERE r.bank_reference = p.id
                             ORDER BY r.id DESC LIMIT :replies) AS replies
                FROM payments p
                WHERE p.state = 'UNKNOWN' AND p.deadline_at <= CURRENT_TIMESTAMP
                ORDER BY p.deadline_at, p.id LIMIT :items
                """)
                .param("replies", MAX_REPLIES).param("items", MAX_ITEMS)
                .query((row, index) -> {
                    List<String> replies = List.of((String[]) row.getArray("replies").getArray());
                    return new OverduePayment(row.getObject("id", UUID.class), row.getString("amount_paise"),
                            replies.isEmpty() ? "NO_BANK_REPLY" : "NO_FINAL_BANK_ANSWER",
                            row.getLong("unknown_seconds"), row.getLong("resolution_attempts"),
                            row.getObject("deadline_at", OffsetDateTime.class),
                            row.getObject("next_check_at", OffsetDateTime.class), replies);
                })
                .list();
    }

    private List<Conflict> conflicts() {
        return jdbc.sql("""
                SELECT c.bank_reference, c.reason, c.bank_answer, c.bank_amount_paise, c.ledger_state,
                       c.source, u.uploaded_by, c.recorded_at
                FROM settlement_conflicts c LEFT JOIN settlement_uploads u ON u.id = c.upload_id
                ORDER BY c.id DESC LIMIT :items
                """)
                .param("items", MAX_ITEMS)
                .query((row, index) -> new Conflict(row.getObject("bank_reference", UUID.class),
                        row.getString("reason"), row.getString("bank_answer"), row.getString("bank_amount_paise"),
                        row.getString("ledger_state"), row.getString("source"), row.getString("uploaded_by"),
                        row.getObject("recorded_at", OffsetDateTime.class)))
                .list();
    }

    public record Review(List<OverduePayment> overduePayments, List<Conflict> conflicts) {}

    public record OverduePayment(UUID paymentId, String amountPaise, String reason, long unknownSeconds,
                                 long checks, OffsetDateTime deadlineAt, OffsetDateTime nextCheckAt,
                                 List<String> latestBankReplies) {}

    public record Conflict(UUID bankReference, String reason, String bankAnswer, String bankAmountPaise,
                           String ledgerState, String source, String uploadedBy, OffsetDateTime recordedAt) {}
}
