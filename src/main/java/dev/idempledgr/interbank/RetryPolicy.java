package dev.idempledgr.interbank;

import java.util.SplittableRandom;

/** How long the switch waits before asking an unresponsive bank again. */
@FunctionalInterface
public interface RetryPolicy {
    /** @param attempt 1 for the first retry in the current state */
    long delayMs(int attempt);

    default long delayMs(int attempt, String paymentId) { return delayMs(attempt); }

    static RetryPolicy fixed(long ms) {
        if (ms <= 0) throw new IllegalArgumentException("retry delay must be positive");
        return attempt -> ms;
    }

    static RetryPolicy exponential(long baseMs, long maxMs, long seed) {
        if (baseMs <= 0 || maxMs < baseMs) throw new IllegalArgumentException("invalid retry bounds");
        return new RetryPolicy() {
            @Override public long delayMs(int attempt) { return delayMs(attempt, ""); }

            @Override public long delayMs(int attempt, String paymentId) {
                if (attempt < 1) throw new IllegalArgumentException("retry attempts start at one");
                long delay = baseMs;
                for (int i = 1; i < attempt && delay < maxMs; i++) {
                    delay = delay > maxMs / 2 ? maxMs : delay * 2;
                }
                long room = Math.min(delay / 4, maxMs - delay);
                long salt = 0x9e3779b97f4a7c15L * attempt + 0xd1b54a32d192ed03L * paymentId.hashCode();
                return delay + new SplittableRandom(seed ^ salt).nextLong(room + 1);
            }
        };
    }
}
