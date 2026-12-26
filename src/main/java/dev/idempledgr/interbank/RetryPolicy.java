package dev.idempledgr.interbank;

/** How long the switch waits before asking an unresponsive bank again. */
@FunctionalInterface
public interface RetryPolicy {
    /** @param attempt 1 for the first retry in the current state */
    long delayMs(int attempt);

    static RetryPolicy fixed(long ms) {
        return attempt -> ms;
    }
}
