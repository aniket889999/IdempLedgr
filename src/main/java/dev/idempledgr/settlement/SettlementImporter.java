package dev.idempledgr.settlement;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.bank.BankProtocol.SettlementLine;
import dev.idempledgr.outbox.PaymentOutcomes;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SettlementImporter {
    private static final Set<Result> CONFLICTS = EnumSet.of(Result.FINAL_ANSWER_CONFLICT,
            Result.STORED_LINE_CONFLICT, Result.AMOUNT_MISMATCH, Result.UNKNOWN_REFERENCE);

    private final JdbcClient jdbc;
    private final PaymentOutcomes outcomes;

    public SettlementImporter(JdbcClient jdbc, PaymentOutcomes outcomes) {
        this.jdbc = jdbc;
        this.outcomes = outcomes;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Result importLine(SettlementLine line, UUID uploadId) {
        Result result = reconcile(line, uploadId);
        if (CONFLICTS.contains(result)) {
            recordConflict(line, result, uploadId);
        }
        return result;
    }

    private Result reconcile(SettlementLine line, UUID uploadId) {
        UUID reference = line.bankReference();
        // Competing imports and bank replies must agree on this payment's final state.
        Optional<Payment> match = jdbc.sql("""
                SELECT amount_paise, state, final_bank_answer FROM payments WHERE id = :reference
                FOR NO KEY UPDATE
                """)
                .param("reference", reference)
                .query((row, index) -> new Payment(row.getLong("amount_paise"), row.getString("state"),
                        row.getString("final_bank_answer")))
                .optional();
        if (match.isEmpty()) {
            return Result.UNKNOWN_REFERENCE;
        }
        Payment payment = match.get();
        if (line.amountPaise() != payment.amountPaise()) {
            return Result.AMOUNT_MISMATCH;
        }
        if ("PENDING".equals(payment.state())) {
            return Result.PAYMENT_PENDING;
        }
        if (payment.finalAnswer() != null && !line.finalAnswer().name().equals(payment.finalAnswer())) {
            return Result.FINAL_ANSWER_CONFLICT;
        }

        if ("UNKNOWN".equals(payment.state()) && line.finalAnswer() == Outcome.DECLINED) {
            requestApproval(line, uploadId);
            return Result.AWAITING_APPROVAL;
        }
        int inserted = jdbc.sql("""
                INSERT INTO settlement_lines (bank_reference, final_answer, amount_paise, upload_id)
                VALUES (:reference, :answer, :amount, :upload)
                ON CONFLICT (bank_reference) DO NOTHING
                """)
                .param("reference", reference)
                .param("answer", line.finalAnswer().name())
                .param("amount", line.amountPaise())
                .param("upload", uploadId)
                .update();
        if (inserted == 0 && !existingLine(reference).equals(line)) {
            return Result.STORED_LINE_CONFLICT;
        }
        if ("UNKNOWN".equals(payment.state())) {
            outcomes.apply(reference, line.finalAnswer());
            return Result.RESOLVED;
        }
        return inserted == 0 ? Result.DUPLICATE : Result.ALREADY_FINAL;
    }

    @Transactional
    public UUID recordUpload(String uploadedBy, byte[] sha256) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO settlement_uploads (id, uploaded_by, file_sha256) VALUES (:id, :by, :hash)")
                .param("id", id).param("by", uploadedBy).param("hash", sha256).update();
        return id;
    }

    // The first upload owns the request, so replaying the file cannot change who must approve it.
    private void requestApproval(SettlementLine line, UUID uploadId) {
        jdbc.sql("""
                INSERT INTO decline_approvals (bank_reference, amount_paise, upload_id, requested_by)
                SELECT :reference, :amount, id, uploaded_by FROM settlement_uploads WHERE id = :upload
                ON CONFLICT (bank_reference) DO NOTHING
                """)
                .param("reference", line.bankReference())
                .param("amount", line.amountPaise())
                .param("upload", uploadId)
                .update();
    }

    // Replaying the same file keeps one conflict, attributed to its first upload.
    private void recordConflict(SettlementLine line, Result reason, UUID uploadId) {
        jdbc.sql("""
                INSERT INTO settlement_conflicts (bank_reference, reason, bank_answer, bank_amount_paise,
                                                  ledger_state, source, upload_id)
                VALUES (:reference, :reason, :answer, :amount,
                        (SELECT state FROM payments WHERE id = :reference), 'SETTLEMENT_FILE', :upload)
                ON CONFLICT DO NOTHING
                """)
                .param("reference", line.bankReference())
                .param("reason", reason.name())
                .param("answer", line.finalAnswer().name())
                .param("amount", line.amountPaise())
                .param("upload", uploadId)
                .update();
    }

    private SettlementLine existingLine(UUID reference) {
        return jdbc.sql("SELECT final_answer, amount_paise FROM settlement_lines WHERE bank_reference = :reference")
                .param("reference", reference)
                .query((row, index) -> new SettlementLine(reference,
                        Outcome.valueOf(row.getString("final_answer")), row.getLong("amount_paise")))
                .single();
    }

    enum Result {
        RESOLVED, AWAITING_APPROVAL, ALREADY_FINAL, DUPLICATE, UNKNOWN_REFERENCE, AMOUNT_MISMATCH, PAYMENT_PENDING,
        FINAL_ANSWER_CONFLICT, STORED_LINE_CONFLICT
    }

    private record Payment(long amountPaise, String state, String finalAnswer) {}
}
