package dev.idempledgr.bank;

import java.util.UUID;

public final class BankProtocol {
    public static final String SETTLEMENT_CSV_HEADER = "bank_reference,final_answer,amount_paise";

    private BankProtocol() {}

    public record Credit(UUID bankReference, String recipientReference, long amountPaise) {}

    public record Reply(UUID bankReference, Outcome outcome) {}

    public record SettlementLine(UUID bankReference, Outcome finalAnswer, long amountPaise) {}

    public enum Outcome {
        CREDITED, DECLINED, NOT_FOUND
    }
}
