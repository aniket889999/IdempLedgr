package dev.idempledgr.demo;

import java.time.Duration;
import java.util.Optional;

import dev.idempledgr.shared.SharedStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Reuses the staff overview for a moment. It is the heaviest read and is the same for everyone who opens it.
 * Balances, payments and approvals are always read from the database.
 */
@Component
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class OverviewCache {
    private static final String KEY = "overview";

    private final DemoData data;
    private final SharedStore store;
    private final ObjectMapper json;
    private final Duration lifetime;

    OverviewCache(DemoData data, SharedStore store, ObjectMapper json,
                  @Value("${idempledgr.cache.overview-lifetime:1s}") Duration lifetime) {
        this.data = data;
        this.store = store;
        this.json = json;
        this.lifetime = lifetime;
    }

    String read() {
        if (!lifetime.isPositive()) {
            return json.writeValueAsString(data.state());
        }
        Optional<String> saved = store.get(KEY);
        return saved.isPresent() ? saved.get() : refresh();
    }

    /** One request in this copy reads the database, and the others wait for its result. */
    private synchronized String refresh() {
        return store.get(KEY).orElseGet(() -> {
            String fresh = json.writeValueAsString(data.state());
            store.put(KEY, fresh, lifetime);
            return fresh;
        });
    }
}
