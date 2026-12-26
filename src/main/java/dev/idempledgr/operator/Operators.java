package dev.idempledgr.operator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Named operator tokens. With none configured, every operator request is refused. */
@ConfigurationProperties("idempledgr")
public record Operators(Map<String, String> operators) {
    public static final String HEADER = "X-Operator-Token";

    public Operators {
        operators = operators == null ? Map.of() : Map.copyOf(operators);
        if (operators.values().stream().distinct().count() != operators.size()) {
            throw new IllegalArgumentException("Each operator needs a different token");
        }
    }

    /** Returns the operator's name so that actions can be attributed. */
    public String require(String token) {
        String match = null;
        if (token != null && !token.isBlank()) {
            byte[] presented = token.getBytes(StandardCharsets.UTF_8);
            for (var operator : operators.entrySet()) {
                if (MessageDigest.isEqual(presented, operator.getValue().getBytes(StandardCharsets.UTF_8))) {
                    match = operator.getKey();
                }
            }
        }
        if (match == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "A valid " + HEADER + " is required");
        }
        return match;
    }
}
