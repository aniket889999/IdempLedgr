package dev.idempledgr.interbank;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/** Local example with a persistent switch, persistent outbox, and an optional peer CLI. */
public final class Drunix {
    private Drunix() {}

    public static void main(String[] args) {
        if (args.length != 2 || !(args[0].equals("queue") || args[0].equals("publish")))
            throw new IllegalArgumentException("drunix queue|publish <run-directory>");
        String key = System.getenv("IDEMPLEDGR_DRUNIX_HMAC_KEY");
        if (key == null) throw new IllegalArgumentException("Set IDEMPLEDGR_DRUNIX_HMAC_KEY to a hex key for this run");
        Path dir = Path.of(args[1]);
        try (Journal outboxJournal = Journal.file(dir.resolve("finality")); Journal alpha = Journal.file(dir.resolve("alpha"));
             Journal beta = Journal.file(dir.resolve("beta")); Journal sw = Journal.file(dir.resolve("switch"))) {
            FinalityOutbox outbox = new FinalityOutbox(outboxJournal, HexFormat.of().parseHex(key));
            var defaults = PaymentSwitch.Config.standard();
            var config = new PaymentSwitch.Config(defaults.replyTimeoutMs(), defaults.debitValidMs(), defaults.retry(), outbox);
            World world = new World(1, 1_798_700_000_000L, false, name -> switch (name) {
                case "alpha" -> alpha;
                case "beta" -> beta;
                case "switch" -> sw;
                default -> throw new IllegalArgumentException(name);
            }, config);
            world.alpha.openAccount("demo-payer", 10_000);
            world.beta.openAccount("demo-payee", 0);
            Payment payment = world.sw.submit("demo", "AlphaBank", "demo-payer", "BetaBank", "demo-payee",
                    3_500, PaymentKind.TRANSFER);
            world.sim.runFor(15_000);
            if (payment.state() != Payment.State.SUCCESS || !world.audit().clean())
                throw new IllegalStateException("The local payment did not settle correctly");
            outbox.flush();
            System.out.printf("Payment %s: %s. Durable outbox pending: %d%n", outbox.run() + ":" + payment.id,
                    payment.state(), outbox.pending());
            if (args[0].equals("publish")) System.out.println(outbox.drain(Drunix::publish));
        }
    }

    private static FinalityOutbox.Submission publish(FinalityOutbox.Record record) {
        Process process = null;
        try {
            process = new ProcessBuilder("bash", "drunix/peer.sh", "record", record.id(), record.result(), record.evidenceHash())
                    .inheritIO().start();
            if (!process.waitFor(45, TimeUnit.SECONDS)) return FinalityOutbox.Submission.UNAVAILABLE;
            return switch (process.exitValue()) {
                case 0 -> FinalityOutbox.Submission.RECORDED;
                case 3 -> FinalityOutbox.Submission.CONFLICT;
                default -> FinalityOutbox.Submission.UNAVAILABLE;
            };
        } catch (IOException unavailable) {
            System.err.println("Could not start the Drunix peer command: " + unavailable.getMessage());
            return FinalityOutbox.Submission.UNAVAILABLE;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return FinalityOutbox.Submission.UNAVAILABLE;
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
