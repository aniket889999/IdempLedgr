package dev.idempledgr.demo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.idempledgr.bank.BankClient;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.payment.PaymentService;
import dev.idempledgr.payment.PaymentService.Draft;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Sends the same payments through this ledger and a ledger that refunds on timeout, while the bank's
 * replies are lost. Both use the same bank and link, and the bank's own records decide what was lost.
 */
@Service
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class LedgerComparison {
    private static final Logger LOG = LoggerFactory.getLogger(LedgerComparison.class);
    private static final int PAYMENTS = 20;
    private static final long AMOUNT_PAISE = 3_500L;
    private static final Duration LIMIT = Duration.ofSeconds(120);

    enum Phase { READY, REPLIES_LOST, BANK_BACK, DONE, FAILED }

    private final JdbcClient jdbc;
    private final PaymentService payments;
    private final BankClient bank;
    private final BankProxy proxy;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private volatile Run current = new Run(null, List.of(), Map.of(), Phase.READY);

    LedgerComparison(JdbcClient jdbc, PaymentService payments, BankClient bank, BankProxy proxy) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.bank = bank;
        this.proxy = proxy;
    }

    @EventListener(ApplicationReadyEvent.class)
    void repairLinkAfterACrash() {
        try {
            proxy.restoreReplies();
        } catch (ResponseStatusException noProxy) {
            LOG.info("The demo bank proxy is not running, so the comparison is unavailable");
        }
    }

    synchronized Report start() {
        if (running()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A comparison is already running");
        }
        if (proxy.link() != BankProxy.Link.ONLINE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Set the bank to Online first");
        }
        proxy.loseReplies();
        TimeoutRefundLedger simple = new TimeoutRefundLedger(bank);
        current = new Run(simple, List.of(), Map.of(), Phase.REPLIES_LOST);
        threads.submit(() -> run(simple));
        return report();
    }

    boolean running() {
        return current.phase() == Phase.REPLIES_LOST || current.phase() == Phase.BANK_BACK;
    }

    Report report() {
        Run run = current;
        Map<UUID, Boolean> refundedBySimple = new HashMap<>();
        int simplePaid = 0;
        if (run.simple() != null) {
            for (var payment : run.simple().payments().entrySet()) {
                refundedBySimple.put(payment.getKey(), payment.getValue() == TimeoutRefundLedger.State.REFUNDED);
                simplePaid += payment.getValue() == TimeoutRefundLedger.State.PAID ? 1 : 0;
            }
        }
        Map<UUID, Boolean> refundedByOurs = new HashMap<>();
        int oursPaid = 0;
        for (var payment : states(run.ours()).entrySet()) {
            refundedByOurs.put(payment.getKey(), "REFUNDED".equals(payment.getValue()));
            oursPaid += "PAID".equals(payment.getValue()) ? 1 : 0;
        }
        return new Report(run.phase(), PAYMENTS, Long.toString(AMOUNT_PAISE),
                side(simplePaid, refundedBySimple, run.bankOutcomes()),
                side(oursPaid, refundedByOurs, run.bankOutcomes()));
    }

    private void run(TimeoutRefundLedger simple) {
        List<UUID> ours = new ArrayList<>();
        try {
            try {
                List<Callable<Void>> simplePayments = new ArrayList<>();
                UUID run = UUID.randomUUID();
                for (int index = 0; index < PAYMENTS; index++) {
                    UUID sender = DemoData.DEMO_IDS.get(index % DemoData.DEMO_IDS.size());
                    Draft draft = new Draft(sender, "comparison-demo", AMOUNT_PAISE);
                    ours.add(payments.submit(DemoData.DEMO_CLIENT, "comparison-" + run + "-" + index, draft).payment().id());
                    simplePayments.add(() -> {
                        simple.pay(UUID.randomUUID(), AMOUNT_PAISE);
                        return null;
                    });
                }
                current = new Run(simple, List.copyOf(ours), Map.of(), Phase.REPLIES_LOST);
                for (Future<Void> payment : threads.invokeAll(simplePayments)) {
                    payment.get();
                }
                // Every payment must have met the silent bank before the link is repaired.
                await(ours, "PENDING");
            } finally {
                proxy.restoreReplies();
            }
            current = new Run(simple, List.copyOf(ours), Map.of(), Phase.BANK_BACK);
            Map<UUID, Outcome> outcomes = new HashMap<>();
            List<UUID> references = new ArrayList<>(ours);
            references.addAll(simple.payments().keySet());
            await(ours, "PENDING", "UNKNOWN");
            for (UUID reference : references) {
                Outcome outcome = bank.checkStatus(reference).outcome();
                if (outcome == null) {
                    throw new IllegalStateException("The bank did not report " + reference);
                }
                outcomes.put(reference, outcome);
            }
            current = new Run(simple, List.copyOf(ours), Map.copyOf(outcomes), Phase.DONE);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            } else {
                LOG.error("The ledger comparison failed", failure);
            }
            current = new Run(simple, List.copyOf(ours), Map.of(), Phase.FAILED);
        }
    }

    private void await(List<UUID> ids, String... leaving) throws InterruptedException {
        long deadline = System.nanoTime() + LIMIT.toNanos();
        List<String> waiting = List.of(leaving);
        while (states(ids).values().stream().anyMatch(waiting::contains)) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("Payments were still " + waiting + " after " + LIMIT);
            }
            Thread.sleep(200);
        }
    }

    private Map<UUID, String> states(List<UUID> ids) {
        Map<UUID, String> states = new HashMap<>();
        if (!ids.isEmpty()) {
            jdbc.sql("SELECT id, state FROM payments WHERE id IN (:ids)").param("ids", ids)
                    .query(row -> {
                        states.put(row.getObject("id", UUID.class), row.getString("state"));
                    });
        }
        return states;
    }

    private static Side side(int paid, Map<UUID, Boolean> refunded, Map<UUID, Outcome> bank) {
        int refunds = (int) refunded.values().stream().filter(value -> value).count();
        int paidTwice = (int) refunded.entrySet().stream()
                .filter(payment -> payment.getValue() && bank.get(payment.getKey()) == Outcome.CREDITED).count();
        return new Side(refunded.size() - paid - refunds, paid, refunds, paidTwice, Long.toString(paidTwice * AMOUNT_PAISE));
    }

    @PreDestroy
    void stop() {
        threads.shutdownNow();
    }

    private record Run(TimeoutRefundLedger simple, List<UUID> ours, Map<UUID, Outcome> bankOutcomes, Phase phase) {}

    /** refundedButCredited counts payments where the sender got a refund and the bank also paid the receiver. */
    record Side(int waiting, int paid, int refunded, int refundedButCredited, String lostPaise) {}

    record Report(Phase phase, int payments, String amountPaise, Side simpleLedger, Side idempLedgr) {}
}
