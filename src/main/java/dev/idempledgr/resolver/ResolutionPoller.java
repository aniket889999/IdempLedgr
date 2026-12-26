package dev.idempledgr.resolver;

import java.time.Duration;

import dev.idempledgr.polling.WorkerPool;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "idempledgr.resolver.enabled", matchIfMissing = true)
class ResolutionPoller {
    private final WorkerPool pool;

    ResolutionPoller(UnknownPaymentResolver resolver,
                     @Value("${idempledgr.resolver.workers:8}") int workers,
                     @Value("${idempledgr.resolver.poll-interval:250ms}") Duration interval) {
        this.pool = new WorkerPool("Resolver", workers, interval, resolver::resolveNext);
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
