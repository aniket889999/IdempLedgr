package dev.idempledgr.outbox;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Tells the API to stop taking new payments while too many still wait to be sent to the bank. */
@Component
public class DispatchBacklog {
    private final JdbcClient jdbc;
    private final int limit;
    private volatile boolean full;

    public DispatchBacklog(JdbcClient jdbc, @Value("${idempledgr.outbox.max-backlog:5000}") int limit) {
        this.jdbc = jdbc;
        this.limit = limit;
    }

    /** Reads at most the limit, so a long queue does not slow the check down. */
    @Scheduled(fixedDelayString = "${idempledgr.outbox.backlog-interval:250ms}")
    public void measure() {
        long waiting = jdbc.sql("""
                SELECT COUNT(*) FROM (SELECT 1 FROM outbox WHERE sent_at IS NULL LIMIT :limit) waiting
                """).param("limit", limit).query(Long.class).single();
        full = waiting >= limit;
    }

    public boolean isFull() {
        return full;
    }
}
