package dev.idempledgr.shared;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shares the values between copies through Redis. While Redis is down, each copy uses its own memory. */
final class RedisStore implements SharedStore, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RedisStore.class);
    private static final Duration TIMEOUT = Duration.ofMillis(250);
    private static final long RETRY_NANOS = Duration.ofSeconds(5).toNanos();
    private static final String PREFIX = "idempledgr:";
    // One script, so a counter can never be left without an expiry.
    private static final String COUNT = """
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
            return n
            """;

    private final RedisClient client;
    private final SharedStore fallback = new LocalStore();
    private volatile StatefulRedisConnection<String, String> connection;
    private volatile boolean down;
    private volatile long retryAt;

    RedisStore(String url) {
        RedisURI uri = RedisURI.create(url);
        uri.setTimeout(TIMEOUT);
        client = RedisClient.create(uri);
        client.setOptions(ClientOptions.builder()
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS).build());
    }

    @Override
    public long count(String key, Duration window) {
        return use(redis -> redis.<Long>eval(COUNT, ScriptOutputType.INTEGER, new String[] {PREFIX + key},
                Long.toString(window.toMillis())), store -> store.count(key, window));
    }

    @Override
    public Optional<String> get(String key) {
        return use(redis -> Optional.ofNullable(redis.get(PREFIX + key)), store -> store.get(key));
    }

    @Override
    public void put(String key, String value, Duration lifetime) {
        use(redis -> redis.set(PREFIX + key, value, SetArgs.Builder.px(lifetime.toMillis())), store -> {
            store.put(key, value, lifetime);
            return null;
        });
    }

    private <T> T use(Function<RedisCommands<String, String>, T> command, Function<SharedStore, T> otherwise) {
        if (down && System.nanoTime() - retryAt < 0) {
            return otherwise.apply(fallback);
        }
        try {
            T result = command.apply(connection().sync());
            if (down) {
                down = false;
                LOG.info("Redis is back");
            }
            return result;
        } catch (RedisException unavailable) {
            if (!down) {
                LOG.warn("Redis is unavailable, so this copy uses its own memory: {}", unavailable.toString());
            }
            retryAt = System.nanoTime() + RETRY_NANOS;
            down = true;
            return otherwise.apply(fallback);
        }
    }

    private StatefulRedisConnection<String, String> connection() {
        StatefulRedisConnection<String, String> open = connection;
        if (open != null) {
            return open;
        }
        synchronized (this) {
            if (connection == null) {
                connection = client.connect();
            }
            return connection;
        }
    }

    @Override
    public void close() {
        client.shutdown(Duration.ZERO, Duration.ofSeconds(1));
    }
}
