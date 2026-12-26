package dev.idempledgr.payment;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Explains to the sender, in plain words, where the money is and why. */
@Service
class PaymentStory {
    private final JdbcClient jdbc;

    PaymentStory(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Story tell(UUID clientId, UUID paymentId) {
        return jdbc.sql("""
                SELECT p.state, p.amount_paise, p.created_at, p.unknown_since, p.resolution_attempts, p.next_check_at,
                       (SELECT MIN(r.received_at) FROM bank_replies r
                        WHERE r.bank_reference = p.id AND r.raw_reply LIKE '%"NOT_FOUND"%') AS not_found_at,
                       (SELECT MIN(e.created_at) FROM ledger_entries e
                        WHERE e.payment_id = p.id AND e.posting_type IN ('SETTLE', 'REFUND')) AS finished_at
                FROM payments p WHERE p.id = :id AND p.client_id = :client
                """)
                .param("id", paymentId).param("client", clientId)
                .query((row, index) -> {
                    String state = row.getString("state");
                    List<Step> steps = new ArrayList<>();
                    add(steps, row.getObject("created_at", OffsetDateTime.class),
                            "The money left your account. It is held safely, not lost.");
                    add(steps, row.getObject("unknown_since", OffsetDateTime.class),
                            "The bank gave no final answer. The money stays held, because the receiver may already have it.");
                    add(steps, row.getObject("not_found_at", OffsetDateTime.class),
                            "The bank had no record yet. That is not a decline, so the same payment was sent again.");
                    add(steps, row.getObject("finished_at", OffsetDateTime.class), "PAID".equals(state)
                            ? "The bank confirmed that the receiver was paid."
                            : "The bank gave a final decline. The money went back to your account.");
                    steps.sort(Comparator.comparing(Step::at));
                    return new Story(paymentId, state, row.getString("amount_paise"), headline(state), steps,
                            row.getLong("resolution_attempts"), row.getObject("next_check_at", OffsetDateTime.class));
                })
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found"));
    }

    private static void add(List<Step> steps, OffsetDateTime at, String text) {
        if (at != null) {
            steps.add(new Step(at, text));
        }
    }

    private static String headline(String state) {
        return switch (state) {
            case "PENDING" -> "Your payment is on its way to the bank.";
            case "UNKNOWN" -> "Your money is safe. We are waiting for the bank’s final answer.";
            case "PAID" -> "Paid. The receiver has the money.";
            case "REFUNDED" -> "Declined by the bank. The money is back in your account.";
            default -> throw new IllegalStateException("Unexpected state " + state);
        };
    }

    record Story(UUID paymentId, String state, String amountPaise, String headline, List<Step> steps,
                 long bankChecks, OffsetDateTime nextCheckAt) {}

    record Step(OffsetDateTime at, String text) {}
}
