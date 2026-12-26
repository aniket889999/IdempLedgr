package dev.idempledgr.outbox;

import java.time.Duration;

import dev.idempledgr.polling.WorkerPool;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "idempledgr.outbox.enabled", matchIfMissing = true)
class OutboxPoller {
    private final WorkerPool pool;

    OutboxPoller(OutboxWorker worker,
                 @Value("${idempledgr.outbox.workers:16}") int workers,
                 @Value("${idempledgr.outbox.poll-interval:75ms}") Duration interval) {
        this.pool = new WorkerPool("Outbox", workers, interval, worker::dispatchNext);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        pool.start();
    }

    @PreDestroy
    void stop() {
        pool.close();
    }
}
