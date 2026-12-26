package dev.idempledgr.interbank;

/** The switch's view of one payment. Changed only by PaymentSwitch. */
public final class Payment {
    public enum State {
        DEBIT_PENDING, DEBIT_UNKNOWN, CREDIT_PENDING, CREDIT_UNKNOWN, REFUND_PENDING,
        SUCCESS, REFUNDED,
        /** No money ever left the payer. */
        FAILED;

        public boolean isFinal() { return this == SUCCESS || this == REFUNDED || this == FAILED; }
    }

    public final String id, key, payerBank, payerAccount, payeeBank, payeeAccount;
    public final long amount, createdAtMs;
    public final PaymentKind kind;
    State state = State.DEBIT_PENDING;
    long changedAtMs, compensation;
    int attempt;
    boolean sentInState;
    /** Changes with every timer, so an old timer can tell it is stale. */
    long timer;

    Payment(String id, String key, String payerBank, String payerAccount, String payeeBank, String payeeAccount,
            long amount, PaymentKind kind, long createdAtMs) {
        this.id = id;
        this.key = key;
        this.payerBank = payerBank;
        this.payerAccount = payerAccount;
        this.payeeBank = payeeBank;
        this.payeeAccount = payeeAccount;
        this.amount = amount;
        this.kind = kind;
        this.createdAtMs = createdAtMs;
        this.changedAtMs = createdAtMs;
    }

    public State state() { return state; }
    public long changedAtMs() { return changedAtMs; }
    public long compensation() { return compensation; }
    public int attempt() { return attempt; }

    boolean sameRequest(Payment o) {
        return payerBank.equals(o.payerBank) && payerAccount.equals(o.payerAccount) && payeeBank.equals(o.payeeBank)
                && payeeAccount.equals(o.payeeAccount) && amount == o.amount && kind == o.kind;
    }
}
