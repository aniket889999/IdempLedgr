package dev.idempledgr.review;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Evidence for people. Nothing here moves money: only a final bank answer can. */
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
        return new Review(overduePayments(), waitingDeclines(), openConflicts());
    }

    /** Records how a person handled the conflict. The payment and its postings stay as they are. */
    @Transactional
    public void closeConflict(long id, String operator, String note) {
        int closed = jdbc.sql("""
                INSERT INTO conflict_resolutions (conflict_id, resolved_by, note)
                SELECT id, :operator, :note FROM settlement_conflicts WHERE id = :id
                ON CONFLICT (conflict_id) DO NOTHING
                """)
                .param("id", id).param("operator", operator).param("note", note).update();
        if (closed == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No open conflict has this id");
        }
    }

    private List<WaitingDecline> waitingDeclines() {
        return jdbc.sql("""
                SELECT d.bank_reference, d.amount_paise, d.requested_by, d.requested_at
                FROM decline_approvals d JOIN payments p ON p.id = d.bank_reference
                WHERE d.approved_by IS NULL AND p.state = 'UNKNOWN'
                ORDER BY d.requested_at, d.bank_reference LIMIT :items
                """)
                .param("items", MAX_ITEMS)
                .query((row, index) -> new WaitingDecline(row.getObject("bank_reference", UUID.class),
                        row.getString("amount_paise"), row.getString("requested_by"),
                        row.getObject("requested_at", OffsetDateTime.class)))
                .list();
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

    private List<Conflict> openConflicts() {
        return jdbc.sql("""
                SELECT c.id, c.bank_reference, c.reason, c.bank_answer, c.bank_amount_paise, c.ledger_state,
                       c.source, u.uploaded_by, c.recorded_at
                FROM settlement_conflicts c LEFT JOIN settlement_uploads u ON u.id = c.upload_id
                WHERE NOT EXISTS (SELECT 1 FROM conflict_resolutions r WHERE r.conflict_id = c.id)
                ORDER BY c.id DESC LIMIT :items
                """)
                .param("items", MAX_ITEMS)
                .query((row, index) -> new Conflict(row.getLong("id"), row.getObject("bank_reference", UUID.class),
                        row.getString("reason"), row.getString("bank_answer"), row.getString("bank_amount_paise"),
                        row.getString("ledger_state"), row.getString("source"), row.getString("uploaded_by"),
                        row.getObject("recorded_at", OffsetDateTime.class)))
                .list();
    }

    public record Review(List<OverduePayment> overduePayments, List<WaitingDecline> waitingDeclines,
                         List<Conflict> conflicts) {}

    public record WaitingDecline(UUID bankReference, String amountPaise, String requestedBy, OffsetDateTime requestedAt) {}

    public record OverduePayment(UUID paymentId, String amountPaise, String reason, long unknownSeconds,
                                 long checks, OffsetDateTime deadlineAt, OffsetDateTime nextCheckAt,
                                 List<String> latestBankReplies) {}

    public record Conflict(long id, UUID bankReference, String reason, String bankAnswer, String bankAmountPaise,
                           String ledgerState, String source, String uploadedBy, OffsetDateTime recordedAt) {}
}
