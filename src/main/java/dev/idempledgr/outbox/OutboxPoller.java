package dev.idempledgr.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "idempledgr.outbox.enabled", matchIfMissing = true)
class OutboxPoller {
    private final OutboxWorker worker;

    OutboxPoller(OutboxWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${idempledgr.outbox.poll-interval:250ms}")
    void dispatch() {
        worker.dispatchNext();
    }
}
