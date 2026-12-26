package dev.idempledgr.polling;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one claim-and-process step on several threads until the work or the time budget runs out.
 * PostgreSQL's SKIP LOCKED claims keep the threads on different payments.
 */
public final class ParallelPoll implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ParallelPoll.class);
    private static final int WORKERS = 8;
    private static final Duration BUDGET = Duration.ofMillis(200);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    public void run(BooleanSupplier step) {
        long started = System.nanoTime();
        Callable<Void> worker = () -> {
            while (step.getAsBoolean() && System.nanoTime() - started < BUDGET.toNanos()) {
                // Keep claiming until nothing is due or the budget is spent.
            }
            return null;
        };
        try {
            for (var result : threads.invokeAll(Collections.nCopies(WORKERS, worker))) {
                try {
                    result.get();
                } catch (ExecutionException failed) {
                    // The claim expires, so a later poll retries this payment.
                    LOG.error("A payment poll step failed", failed.getCause());
                }
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        threads.shutdownNow();
    }
}
