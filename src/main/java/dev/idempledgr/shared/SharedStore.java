package dev.idempledgr.shared;

import java.time.Duration;
import java.util.Optional;

/**
 * Short-lived values that every copy of the ledger can use: request counts and the cached overview.
 * It may lose them at any time, so nothing that decides where money goes may be kept here.
 */
public interface SharedStore {
    /** Adds one to a counter that starts again after the window, and returns the new count. */
    long count(String key, Duration window);

    Optional<String> get(String key);

    void put(String key, String value, Duration lifetime);
}
