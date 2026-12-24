package dev.idempledgr.resolver;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "idempledgr.resolver.enabled", matchIfMissing = true)
class ResolutionPoller {
    private final UnknownPaymentResolver resolver;

    ResolutionPoller(UnknownPaymentResolver resolver) {
        this.resolver = resolver;
    }

    @Scheduled(fixedDelayString = "${idempledgr.resolver.poll-interval:250ms}")
    void check() {
        resolver.resolveNext();
    }
}
