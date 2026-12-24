package dev.idempledgr.bank;

import java.util.UUID;

public final class BankProtocol {
    private BankProtocol() {}

    public record Credit(UUID bankReference, String recipientReference, long amountPaise) {}

    public record Reply(UUID bankReference, Outcome outcome) {}

    public enum Outcome {
        CREDITED, DECLINED, NOT_FOUND
    }
}
