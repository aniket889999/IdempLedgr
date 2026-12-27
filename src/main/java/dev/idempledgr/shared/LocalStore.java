package dev.idempledgr.shared;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps the values inside one copy of the ledger. */
final class LocalStore implements SharedStore {
    private static final int CLEAN_ABOVE = 10_000;

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    @Override
    public long count(String key, Duration window) {
        long now = System.nanoTime();
        removeExpired(now);
        return entries.compute(key, (name, old) -> old == null || old.expired(now)
                ? new Entry(1, null, now + window.toNanos())
                : new Entry(old.count() + 1, null, old.expiresAt())).count();
    }

    @Override
    public Optional<String> get(String key) {
        Entry entry = entries.get(key);
        return entry == null || entry.expired(System.nanoTime()) ? Optional.empty() : Optional.of(entry.value());
    }

    @Override
    public void put(String key, String value, Duration lifetime) {
        entries.put(key, new Entry(0, value, System.nanoTime() + lifetime.toNanos()));
    }

    private void removeExpired(long now) {
        if (entries.size() > CLEAN_ABOVE) {
            entries.values().removeIf(entry -> entry.expired(now));
        }
    }

    private record Entry(long count, String value, long expiresAt) {
        boolean expired(long now) {
            return now - expiresAt >= 0;
        }
    }
}
