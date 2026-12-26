package dev.idempledgr.interbank;

public enum PaymentKind {
    /** Person to person: reversal due by T+1. */
    TRANSFER,
    /** Payment to a merchant: reversal due by T+5. */
    MERCHANT
}
