package dev.idempledgr.demo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import dev.idempledgr.demo.DemoLogin.Kind;
import dev.idempledgr.operator.Operators;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps the API tokens on the server. The browser gets a signed cookie that page scripts cannot read, and
 * this filter adds the matching token to each request. Every copy of the ledger can check the cookie.
 */
@Component
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class DemoSessions extends OncePerRequestFilter {
    static final String COOKIE = "idempledgr_session";
    private static final Duration LIFETIME = Duration.ofHours(12);
    private static final String ALGORITHM = "HmacSHA256";

    private final DemoLogin login;

    DemoSessions(DemoLogin login) {
        this.login = login;
    }

    ResponseCookie open(Kind kind, boolean secure) {
        String claim = kind + "." + Instant.now().plus(LIFETIME).getEpochSecond();
        return cookie(claim + "." + sign(claim, login.token(kind)), LIFETIME, secure);
    }

    ResponseCookie close(boolean secure) {
        return cookie("", Duration.ZERO, secure);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean hasToken = request.getHeader(HttpHeaders.AUTHORIZATION) != null
                || request.getHeader(Operators.HEADER) != null;
        Optional<Kind> kind = hasToken ? Optional.empty() : signedIn(request);
        chain.doFilter(kind.isPresent() ? withToken(request, kind.get()) : request, response);
    }

    private Optional<Kind> signedIn(HttpServletRequest request) {
        for (Cookie cookie : request.getCookies() == null ? new Cookie[0] : request.getCookies()) {
            String[] parts = cookie.getValue().split("\\.", -1);
            if (!COOKIE.equals(cookie.getName()) || parts.length != 3) {
                continue;
            }
            try {
                Kind kind = Kind.valueOf(parts[0]);
                String token = login.token(kind);
                if (token != null && Long.parseLong(parts[1]) > Instant.now().getEpochSecond()
                        && MessageDigest.isEqual(parts[2].getBytes(StandardCharsets.UTF_8),
                                sign(parts[0] + "." + parts[1], token).getBytes(StandardCharsets.UTF_8))) {
                    return Optional.of(kind);
                }
            } catch (IllegalArgumentException damaged) {
                // Treated as signed out.
            }
        }
        return Optional.empty();
    }

    private HttpServletRequest withToken(HttpServletRequest request, Kind kind) {
        String header = kind == Kind.CUSTOMER ? HttpHeaders.AUTHORIZATION : Operators.HEADER;
        String value = (kind == Kind.CUSTOMER ? "Bearer " : "") + login.token(kind);
        return new HttpServletRequestWrapper(request) {
            @Override
            public String getHeader(String name) {
                return header.equalsIgnoreCase(name) ? value : super.getHeader(name);
            }

            @Override
            public Enumeration<String> getHeaders(String name) {
                return header.equalsIgnoreCase(name) ? Collections.enumeration(List.of(value)) : super.getHeaders(name);
            }
        };
    }

    private static ResponseCookie cookie(String value, Duration lifetime, boolean secure) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(secure).sameSite("Strict").path("/")
                .maxAge(lifetime).build();
    }

    /** Signed with the user's own API token, so replacing that token also ends its sessions. */
    private static String sign(String claim, String token) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(("session:" + claim).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException missing) {
            throw new IllegalStateException(ALGORITHM + " is unavailable", missing);
        }
    }
}
