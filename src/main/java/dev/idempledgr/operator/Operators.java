package dev.idempledgr.operator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Named operator tokens and what each operator may do. An operator without a role can do nothing. */
@ConfigurationProperties("idempledgr")
public record Operators(Map<String, String> operators, Map<String, Set<Role>> roles) {
    public static final String HEADER = "X-Operator-Token";

    public enum Role {
        /** Read the review queue. */
        REVIEW,
        /** Upload settlement files. */
        UPLOAD,
        /** Approve declines and close conflicts. */
        APPROVE,
        /** Issue and revoke client tokens. */
        CLIENTS
    }

    public Operators {
        operators = operators == null ? Map.of() : Map.copyOf(operators);
        roles = roles == null ? Map.of() : Map.copyOf(roles);
        if (operators.values().stream().distinct().count() != operators.size()) {
            throw new IllegalArgumentException("Each operator needs a different token");
        }
        if (!operators.keySet().containsAll(roles.keySet())) {
            throw new IllegalArgumentException("Every role must belong to a configured operator");
        }
    }

    /** Returns the operator's name so that actions can be attributed. */
    public String require(String token, Role role) {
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
        if (!roles.getOrDefault(match, Set.of()).contains(role)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This operator needs the " + role + " role");
        }
        return match;
    }
}
