package dev.idempledgr.shared;

import java.io.IOException;
import java.time.Duration;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Limits how many requests one address can send each minute. Logins, changes and reads are counted apart.
 * A refused payment was never accepted, so the sender can safely retry it with the same Idempotency-Key.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
@ConditionalOnProperty(name = "idempledgr.rate-limit.enabled", havingValue = "true")
class RateLimitFilter extends OncePerRequestFilter {
    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final SharedStore store;
    private final int logins;
    private final int changes;
    private final int reads;

    RateLimitFilter(SharedStore store,
                    @Value("${idempledgr.rate-limit.logins:20}") int logins,
                    @Value("${idempledgr.rate-limit.changes:60}") int changes,
                    @Value("${idempledgr.rate-limit.reads:1200}") int reads) {
        this.store = store;
        this.logins = logins;
        this.changes = changes;
        this.reads = reads;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
        boolean login = "POST".equals(request.getMethod()) && request.getRequestURI().startsWith("/demo/session");
        String kind = login ? "login" : read ? "read" : "change";
        int limit = login ? logins : read ? reads : changes;
        if (store.count("rate:" + kind + ":" + request.getRemoteAddr(), WINDOW) <= limit) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(WINDOW.toSeconds()));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write("""
                {"title":"Too Many Requests","status":429,"detail":"Too many requests. Wait a minute and try again"}""");
    }
}
