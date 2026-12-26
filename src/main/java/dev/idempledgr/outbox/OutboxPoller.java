package dev.idempledgr.outbox;

import dev.idempledgr.polling.ParallelPoll;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "idempledgr.outbox.enabled", matchIfMissing = true)
class OutboxPoller {
    private final OutboxWorker worker;
    private final ParallelPoll poll = new ParallelPoll();

    OutboxPoller(OutboxWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${idempledgr.outbox.poll-interval:75ms}")
    void dispatch() {
        poll.run(worker::dispatchNext);
    }

    @PreDestroy
    void stop() {
        poll.close();
    }
}
