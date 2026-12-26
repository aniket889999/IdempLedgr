package dev.idempledgr.interbank;

/**
 * Told when a payment reaches a final state, after that state is journaled.
 * Delivery is at least once: every final payment is announced again when the
 * switch restarts, so implementations must be idempotent on payment id.
 * Must not block and must not move money.
 */
@FunctionalInterface
public interface FinalityListener {
    void onFinal(Payment payment);

    FinalityListener NONE = p -> {};
}
