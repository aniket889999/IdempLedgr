package dev.idempledgr.client;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;

import dev.idempledgr.Digests;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Turns a secret bearer token into the client it was issued to. The database keeps only its SHA-256. */
@Service
public class Clients {
    private static final String SCHEME = "Bearer ";
    private static final int TOKEN_BYTES = 32;

    private final JdbcClient jdbc;
    private final Duration lifetime;
    private final SecureRandom random = new SecureRandom();

    public Clients(JdbcClient jdbc, @Value("${idempledgr.client-token-lifetime:90d}") Duration lifetime) {
        this.jdbc = jdbc;
        this.lifetime = lifetime;
    }

    public UUID require(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
            throw new InvalidToken();
        }
        return jdbc.sql("SELECT client_id FROM client_tokens WHERE token_sha256 = :hash AND revoked_at IS NULL AND expires_at > CURRENT_TIMESTAMP")
                .param("hash", hash(authorization.substring(SCHEME.length()).strip()))
                .query(UUID.class).optional()
                .orElseThrow(InvalidToken::new);
    }

    /** Returns the new token. It cannot be read again later. */
    public IssuedToken issue(UUID clientId, String operator) {
        byte[] secret = new byte[TOKEN_BYTES];
        random.nextBytes(secret);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        return new IssuedToken(clientId, token, register(clientId, token, operator));
    }

    /** Registering the same token again renews it, unless it was revoked. Returns when it expires. */
    public OffsetDateTime register(UUID clientId, String token, String issuedBy) {
        return jdbc.sql("""
                INSERT INTO client_tokens (token_sha256, client_id, issued_by, expires_at)
                VALUES (:hash, :client, :by, CURRENT_TIMESTAMP + :seconds * INTERVAL '1 second')
                ON CONFLICT (token_sha256) DO UPDATE SET expires_at = EXCLUDED.expires_at
                RETURNING expires_at
                """)
                .param("hash", hash(token)).param("client", clientId).param("by", issuedBy)
                .param("seconds", lifetime.toSeconds()).query(OffsetDateTime.class).single();
    }

    public void revokeAll(UUID clientId) {
        jdbc.sql("UPDATE client_tokens SET revoked_at = CURRENT_TIMESTAMP WHERE client_id = :client AND revoked_at IS NULL")
                .param("client", clientId).update();
    }

    private static byte[] hash(String token) {
        return Digests.sha256(token.getBytes(StandardCharsets.UTF_8));
    }

    public record IssuedToken(UUID clientId, String token, OffsetDateTime expiresAt) {}

    private static final class InvalidToken extends ResponseStatusException {
        InvalidToken() {
            super(HttpStatus.UNAUTHORIZED, "A valid client token is required");
        }

        @Override
        public HttpHeaders getHeaders() {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            return headers;
        }
    }
}
