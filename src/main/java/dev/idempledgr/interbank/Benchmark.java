package dev.idempledgr.interbank;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/** Elapsed time on file-backed journals. The simulation clock never enters these measurements. */
public final class Benchmark {
    private static final long START = 1_798_700_000_000L;
    private static final int TRIALS = 5;
    private static final int WARMUP = 100;
    private static final int REBUILD_PAYMENTS = 100_000;
    private static final int SYNC_SAMPLES = 1_000;

    private Benchmark() {}

    public static void main(String[] args) throws IOException {
        int perTrial = args.length == 0 ? 500 : Integer.parseInt(args[0]);
        if (perTrial < 1 || args.length > 1) throw new IllegalArgumentException("bench [payments-per-run]");
        Path root = Files.createTempDirectory("idempledgr-bench-");
        try {
            var disk = Files.getFileStore(root);
            System.out.printf("JDK %s, OS %s %s, filesystem %s%n", Runtime.version(), System.getProperty("os.name"),
                    System.getProperty("os.arch"), disk.type());
            System.out.printf("Warm-up: %d payments per trial and one untimed replay. Payments per trial: %d%n", WARMUP, perTrial);
            Trial[] trials = new Trial[TRIALS];
            for (int i = 0; i < trials.length; i++) {
                trials[i] = paymentTrial(root.resolve("trial-" + i), perTrial);
                System.out.printf(Locale.ROOT, "Run %d: %.2f payments/s, p50 %.3f ms, p95 %.3f ms, p99 %.3f ms%n",
                        i + 1, trials[i].rate, trials[i].p50, trials[i].p95, trials[i].p99);
            }
            describe("Payments/s", trials, Trial::rate);
            describe("Payment p50 (ms)", trials, Trial::p50);
            describe("Payment p95 (ms)", trials, Trial::p95);
            describe("Payment p99 (ms)", trials, Trial::p99);

            Path recovery = root.resolve("rebuild");
            System.out.printf("Exporting an untimed fixture of %d settled payments for replay.%n", REBUILD_PAYMENTS);
            prepareReplayFixture(recovery);
            replay(recovery); // warm the read path before the five measured reopens
            double[] replays = new double[TRIALS], force = new double[TRIALS];
            for (int i = 0; i < TRIALS; i++) {
                replays[i] = replay(recovery);
                force[i] = syncTrial(root.resolve("sync-" + i));
                System.out.printf(Locale.ROOT, "Run %d: rebuild %.3f ms, mean force(false) %.3f ms per append%n",
                        i + 1, replays[i], force[i]);
            }
            describe("Rebuild 100,000 payments (ms)", replays);
            describe("One force(false), mean (ms)", force);
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private record Trial(double rate, double p50, double p95, double p99) {}

    private static Trial paymentTrial(Path path, int count) {
        return inWorld(path, world -> {
            openAccounts(world, WARMUP + (long) count);
            for (int i = 0; i < WARMUP; i++) pay(world, i);
            long started = System.nanoTime();
            long[] nanos = new long[count];
            for (int i = 0; i < count; i++) {
                long paymentStarted = System.nanoTime();
                pay(world, WARMUP + i);
                nanos[i] = System.nanoTime() - paymentStarted;
            }
            double rate = count * 1_000_000_000.0 / (System.nanoTime() - started);
            verify(world, WARMUP + count);
            Arrays.sort(nanos);
            return new Trial(rate, percentile(nanos, 0.50), percentile(nanos, 0.95), percentile(nanos, 0.99));
        });
    }

    private static double replay(Path path) {
        long started = System.nanoTime();
        return inWorld(path, world -> {
            double millis = (System.nanoTime() - started) / 1_000_000.0;
            verify(world, REBUILD_PAYMENTS);
            return millis;
        });
    }

    /** Export settled in-memory records after the run. This writer is only for the untimed fixture. */
    private static void prepareReplayFixture(Path path) throws IOException {
        var journals = Map.of("alpha", Journal.inMemory(), "beta", Journal.inMemory(), "switch", Journal.inMemory());
        World world = new World(1, START, false, journals::get, PaymentSwitch.Config.standard());
        openAccounts(world, REBUILD_PAYMENTS);
        for (int i = 0; i < REBUILD_PAYMENTS; i++) pay(world, i);
        verify(world, REBUILD_PAYMENTS);
        Files.createDirectory(path);
        for (var entry : journals.entrySet()) {
            try (var writer = Files.newBufferedWriter(path.resolve(entry.getKey()))) {
                for (String[] record : entry.getValue().readAll()) writer.write(Journal.FileJournal.encode(record));
            }
        }
    }

    private static double syncTrial(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer record = ByteBuffer.wrap(new byte[128]);
            long syncNanos = 0;
            for (int i = 0; i < 100 + SYNC_SAMPLES; i++) {
                record.rewind();
                while (record.hasRemaining()) channel.write(record);
                long started = System.nanoTime();
                channel.force(false);
                if (i >= 100) syncNanos += System.nanoTime() - started;
            }
            return syncNanos / (SYNC_SAMPLES * 1_000_000.0);
        }
    }

    private static <T> T inWorld(Path path, Function<World, T> action) {
        try (Journal alpha = Journal.file(path.resolve("alpha")); Journal beta = Journal.file(path.resolve("beta"));
             Journal sw = Journal.file(path.resolve("switch"))) {
            World world = new World(1, START, false, name -> switch (name) {
                case "alpha" -> alpha;
                case "beta" -> beta;
                case "switch" -> sw;
                default -> throw new IllegalArgumentException(name);
            }, PaymentSwitch.Config.standard());
            return action.apply(world);
        }
    }

    private static void openAccounts(World world, long count) {
        world.alpha.openAccount("payer", count);
        world.beta.openAccount("payee", 0);
    }

    private static void pay(World world, int number) {
        Payment payment = world.sw.submit("key-" + number, "AlphaBank", "payer", "BetaBank", "payee", 1, PaymentKind.TRANSFER);
        while (!payment.state().isFinal() && world.sim.step()) { /* drain this payment before submitting the next */ }
        if (payment.state() != Payment.State.SUCCESS) throw new IllegalStateException("payment did not settle: " + payment.id);
    }

    private static void verify(World world, int count) {
        if (world.sw.payments().size() != count || !world.sw.allFinal()
                || world.beta.balance("payee") != count || !world.audit().clean())
            throw new IllegalStateException("benchmark books or payments do not match");
    }

    private static double percentile(long[] sorted, double quantile) {
        return sorted[(int) Math.ceil(quantile * sorted.length) - 1] / 1_000_000.0;
    }

    private static void describe(String label, Trial[] values, ToDoubleFunction<Trial> metric) {
        describe(label, Arrays.stream(values).mapToDouble(metric).toArray());
    }

    private static void describe(String label, double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        System.out.printf(Locale.ROOT, "%s: median %.3f, range %.3f–%.3f%n",
                label, sorted[sorted.length / 2], sorted[0], sorted[sorted.length - 1]);
    }
}
