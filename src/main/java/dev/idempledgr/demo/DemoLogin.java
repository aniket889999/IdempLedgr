package dev.idempledgr.demo;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import dev.idempledgr.Digests;
import dev.idempledgr.client.Clients;
import dev.idempledgr.operator.Operators;
import dev.idempledgr.operator.Operators.Role;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Checks the passwords of the three demo users and knows the API token of each one. The ledger checks that
 * token on every request. The accounts are shared demo accounts, not personal ones.
 */
@Component
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class DemoLogin {
    enum Kind { CUSTOMER, OPERATOR, REVIEWER }

    private final Map<String, Login> logins;
    private final Clients clients;
    private final Operators operators;

    DemoLogin(Clients clients, Operators operators,
              @Value("${idempledgr.demo.client-token:idempledgr-local-client}") String clientToken,
              @Value("${idempledgr.demo.customer-password:customer-demo}") String customerPassword,
              @Value("${idempledgr.demo.operator-password:operator-demo}") String operatorPassword,
              @Value("${idempledgr.demo.reviewer-password:reviewer-demo}") String reviewerPassword) {
        this.clients = clients;
        this.operators = operators;
        this.logins = Map.of(
                "customer", new Login(Kind.CUSTOMER, customerPassword, clientToken),
                "operator", new Login(Kind.OPERATOR, operatorPassword, operators.operators().get("demo")),
                "reviewer", new Login(Kind.REVIEWER, reviewerPassword, operators.operators().get("reviewer")));
    }

    Kind signIn(String username, String password) {
        Login login = username == null ? null : logins.get(username.strip().toLowerCase(Locale.ROOT));
        // Compare a password even for an unknown name, so both failures look the same.
        boolean matches = MessageDigest.isEqual(digest(password == null ? "" : password),
                digest(login == null ? "no such user" : login.password()));
        if (login == null || !matches || login.token() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Wrong username or password");
        }
        return login.kind();
    }

    /** Returns null when no such user is configured. */
    String token(Kind kind) {
        return logins.get(kind.name().toLowerCase(Locale.ROOT)).token();
    }

    /** Accepts any signed-in demo user. */
    void requireAnyone(String authorization, String operatorToken) {
        if (operatorToken != null) {
            operators.require(operatorToken, Role.REVIEW);
        } else {
            requireCustomer(authorization);
        }
    }

    void requireCustomer(String authorization) {
        UUID client = clients.require(authorization);
        if (!client.equals(DemoData.DEMO_CLIENT)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the demo customer can use this page");
        }
    }

    private static byte[] digest(String value) {
        return Digests.sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private record Login(Kind kind, String password, String token) {}
}
