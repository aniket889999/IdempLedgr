package dev.idempledgr.bank;

import java.util.UUID;

public final class BankProtocol {
    public static final String SETTLEMENT_CSV_HEADER = "bank_reference,final_answer,amount_paise";
    public static final String SETTLEMENT_SIGNATURE_HEADER = "X-Bank-Signature";

    /** Marks credits sent by the demo's simple ledger, which is a separate customer of the bank. */
    public static final String SIMPLE_LEDGER_RECIPIENT = "simple-ledger-demo";

    private BankProtocol() {}

    public record Credit(UUID bankReference, String recipientReference, long amountPaise) {}

    public record Reply(UUID bankReference, Outcome outcome) {}

    public record SettlementLine(UUID bankReference, Outcome finalAnswer, long amountPaise) {}

    public enum Outcome {
        CREDITED, DECLINED, NOT_FOUND
    }
}
