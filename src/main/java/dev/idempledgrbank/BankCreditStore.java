package dev.idempledgrbank;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import dev.idempledgr.bank.BankProtocol;
import dev.idempledgr.bank.BankProtocol.Credit;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.bank.BankProtocol.Reply;
import dev.idempledgr.bank.BankProtocol.SettlementLine;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class BankCreditStore {
    private final JdbcClient jdbc;

    public BankCreditStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reply record(Credit credit, Outcome outcome) {
        // A CREDITED row is the receiver's credit and the durable answer for the reference.
        jdbc.sql("""
                INSERT INTO bank_simulator.credit_results
                       (bank_reference, recipient_reference, amount_paise, outcome)
                VALUES (:reference, :recipient, :amount, :outcome)
                ON CONFLICT (bank_reference) DO NOTHING
                """)
                .param("reference", credit.bankReference())
                .param("recipient", credit.recipientReference())
                .param("amount", credit.amountPaise())
                .param("outcome", outcome.name())
                .update();

        SavedCredit saved = jdbc.sql("""
                SELECT recipient_reference, amount_paise, outcome
                FROM bank_simulator.credit_results WHERE bank_reference = :reference
                """)
                .param("reference", credit.bankReference())
                .query((row, index) -> new SavedCredit(row.getString("recipient_reference"),
                        row.getLong("amount_paise"), Outcome.valueOf(row.getString("outcome"))))
                .single();
        if (saved.amountPaise() != credit.amountPaise()
                || !saved.recipientReference().equals(credit.recipientReference())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Bank reference already has a different credit request");
        }
        return new Reply(credit.bankReference(), saved.outcome());
    }

    public Reply status(UUID reference) {
        Outcome outcome = jdbc.sql("SELECT outcome FROM bank_simulator.credit_results WHERE bank_reference = :reference")
                .param("reference", reference)
                .query(String.class)
                .optional()
                .map(Outcome::valueOf)
                .orElse(Outcome.NOT_FOUND);
        return new Reply(reference, outcome);
    }

    /** IdempLedgr's own payments for one UTC day. The simple demo ledger's credits are not in its file. */
    public List<SettlementLine> settlementLines(LocalDate date) {
        return jdbc.sql("""
                SELECT bank_reference, outcome, amount_paise
                FROM bank_simulator.credit_results
                WHERE recorded_at >= :start AND recorded_at < :end
                  AND recipient_reference <> :simpleLedger
                ORDER BY bank_reference
                """)
                .param("simpleLedger", BankProtocol.SIMPLE_LEDGER_RECIPIENT)
                .param("start", date.atStartOfDay().atOffset(ZoneOffset.UTC))
                .param("end", date.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC))
                .query((row, index) -> new SettlementLine(row.getObject("bank_reference", UUID.class),
                        Outcome.valueOf(row.getString("outcome")), row.getLong("amount_paise")))
                .list();
    }

    private record SavedCredit(String recipientReference, long amountPaise, Outcome outcome) {}
}
