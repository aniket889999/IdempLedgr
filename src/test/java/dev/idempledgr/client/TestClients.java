package dev.idempledgr.client;

import java.time.Duration;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

public final class TestClients {
    private TestClients() {}

    /** Gives a synthetic client a token and returns its Authorization header. */
    public static String authorization(JdbcClient jdbc, UUID client) {
        String token = "test-" + client;
        new Clients(jdbc, Duration.ofDays(1)).register(client, token, "test");
        return "Bearer " + token;
    }
}
