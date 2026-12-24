package dev.idempledgr.outbox;

import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "idempledgr.outbox.enabled", matchIfMissing = true)
class OutboxPoller {
    private static final int MAX_PER_POLL = 32;
    private static final Duration POLL_BUDGET = Duration.ofMillis(200);

    private final OutboxWorker worker;

    OutboxPoller(OutboxWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${idempledgr.outbox.poll-interval:75ms}")
    void dispatch() {
        long started = System.nanoTime();
        for (int processed = 0; processed < MAX_PER_POLL && worker.dispatchNext(); processed++) {
            if (System.nanoTime() - started >= POLL_BUDGET.toNanos()) {
                return;
            }
        }
    }
}
