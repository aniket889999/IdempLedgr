package dev.idempledgr.polling;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one claim-and-process step continuously on several threads. A thread rests only when nothing
 * is due, and a slow bank call holds up only its own thread.
 * PostgreSQL's SKIP LOCKED claims keep the threads on different payments.
 */
public final class WorkerPool implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(WorkerPool.class);
    private static final Duration PAUSE_AFTER_FAILURE = Duration.ofSeconds(1);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final String name;
    private final int workers;
    private final Duration idlePause;
    private final BooleanSupplier step;

    public WorkerPool(String name, int workers, Duration idlePause, BooleanSupplier step) {
        this.name = name;
        this.workers = workers;
        this.idlePause = idlePause;
        this.step = step;
    }

    public void start() {
        for (int worker = 0; worker < workers; worker++) {
            threads.submit(this::work);
        }
    }

    private void work() {
        boolean failing = false;
        while (!Thread.currentThread().isInterrupted()) {
            Duration pause = Duration.ZERO;
            try {
                if (!step.getAsBoolean()) {
                    pause = idlePause;
                }
                failing = false;
            } catch (RuntimeException failure) {
                if (threads.isShutdown()) {
                    return;
                }
                // The claim expires, so a later step retries this payment.
                if (failing) {
                    LOG.warn("{} step is still failing: {}", name, failure.toString());
                } else {
                    LOG.error("{} step failed", name, failure);
                }
                failing = true;
                pause = PAUSE_AFTER_FAILURE;
            }
            try {
                Thread.sleep(pause);
            } catch (InterruptedException stopping) {
                return;
            }
        }
    }

    @Override
    public void close() {
        threads.shutdownNow();
        try {
            threads.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
