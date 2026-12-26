package dev.idempledgr.ledger;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.stereotype.Component;

@Component
class LedgerMetrics implements MeterBinder {
    private final LedgerDiagnostics diagnostics;
    private final LedgerAudit audit;

    LedgerMetrics(LedgerDiagnostics diagnostics, LedgerAudit audit) {
        this.diagnostics = diagnostics;
        this.audit = audit;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("idempledgr.payments.unknown", diagnostics, LedgerDiagnostics::unknownPayments)
                .description("Payments waiting for a final bank answer").register(registry);
        Gauge.builder("idempledgr.payments.unknown.oldest", diagnostics, LedgerDiagnostics::oldestUnknownSeconds)
                .baseUnit("seconds").description("Time since the oldest unresolved payment became unknown").register(registry);
        Gauge.builder("idempledgr.payments.review", diagnostics, LedgerDiagnostics::reviewRequiredPayments)
                .description("Unresolved payments past their deadline").register(registry);
        Gauge.builder("idempledgr.ledger.violations", diagnostics, service -> service.snapshot().violations())
                .description("Ledger invariant violations in the latest read").register(registry);
        Gauge.builder("idempledgr.ledger.full.audit.violations", audit, LedgerAudit::lastFullViolations)
                .description("Violations found by the latest full audit").register(registry);
        Gauge.builder("idempledgr.payments.undispatched", diagnostics, LedgerDiagnostics::undispatchedPayments)
                .description("Accepted payments not yet sent to the bank").register(registry);
    }
}
