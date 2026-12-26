package dev.idempledgr.interbank;

import dev.idempledgr.interbank.Network.Fault;
import dev.idempledgr.interbank.Payment.State;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Needs no Docker or database. Run with ./run.sh test */
final class InterbankTest {
    private static final long DAY = 86_400_000;
    private static final long NOON = ist("2026-12-26T12:00");

    private interface Test { void run() throws Exception; }
    private final List<DynamicTest> tests = new ArrayList<>();

    @TestFactory
    List<DynamicTest> interbankPayments() {
        test("a normal payment succeeds", () -> {
            World w = world();
            Payment p = pay(w, "k1", 500_00);
            w.sim.runFor(10_000);
            same(State.SUCCESS, p.state());
            books(w, 500_00, 500_00);
        });
        test("too little money: declined, nothing moves", () -> {
            World w = world();
            Payment p = pay(w, "k1", 5_000_00);
            w.sim.runFor(10_000);
            same(State.FAILED, p.state());
            books(w, 1_000_00, 0);
        });
        test("unknown payee account: refunded", () -> {
            World w = world();
            Payment p = w.sw.submit("k1", "AlphaBank", "asha", "BetaBank", "nobody", 100, PaymentKind.TRANSFER);
            w.sim.runFor(10_000);
            same(State.REFUNDED, p.state());
            books(w, 1_000_00, 0);
        });
        test("internal bank accounts cannot be paid", () -> {
            World w = world();
            throwsA(IllegalArgumentException.class, () ->
                    w.sw.submit("k1", "AlphaBank", "asha", "BetaBank", Bank.SETTLEMENT, 100, PaymentKind.TRANSFER));
        });
        test("the same request twice is one payment", () -> {
            World w = world();
            Payment a = pay(w, "k1", 500_00), b = pay(w, "k1", 500_00);
            w.sim.runFor(10_000);
            same(a.id, b.id);
            books(w, 500_00, 500_00);
        });
        test("the same key for a different amount is refused", () -> {
            World w = world();
            pay(w, "k1", 500_00);
            throwsA(PaymentSwitch.KeyReused.class, () -> pay(w, "k1", 400_00));
        });
        test("debit and credit delivered twice move money once", () -> {
            World w = world();
            w.network.failNext(Msg.Type.DEBIT, Fault.DUPLICATE, 0);
            w.network.failNext(Msg.Type.CREDIT, Fault.DUPLICATE, 0);
            pay(w, "k1", 300_00);
            w.sim.runFor(10_000);
            books(w, 700_00, 300_00);
            same(2L, w.network.counts().duplicatePacketsInjected());
            same(1L, w.alpha.duplicatesBlocked());
            same(1L, w.beta.duplicatesBlocked());
        });
        test("reply lost after payment: unknown first, then success", () -> {
            World w = world();
            w.network.failNext(Msg.Type.CREDITED, Fault.DROP, 0);
            Payment p = pay(w, "k1", 500_00);
            w.sim.runFor(2_500);   // after the 2 s timeout, before the void is answered
            same(State.CREDIT_UNKNOWN, p.state());
            w.sim.runFor(10_000);
            same(State.SUCCESS, p.state());
            books(w, 500_00, 500_00);
        });
        test("reply lost after debit: money is not taken twice", () -> {
            World w = world();
            w.network.failNext(Msg.Type.DEBITED, Fault.DROP, 0);
            Payment p = pay(w, "k1", 500_00);
            w.sim.runFor(20_000);
            same(State.SUCCESS, p.state());
            books(w, 500_00, 500_00);
        });
        test("late credit after a void is refused, payer refunded", () -> {
            World w = world();
            w.network.failNext(Msg.Type.CREDIT, Fault.DELAY, 60_000);
            Payment p = pay(w, "k1", 500_00);
            w.sim.runFor(20_000);
            same(State.REFUNDED, p.state());
            w.sim.runFor(120_000);
            books(w, 1_000_00, 0);
        });
        test("late debit after a void takes no money", () -> {
            World w = world();
            w.network.failNext(Msg.Type.DEBIT, Fault.DELAY, 60_000);
            Payment p = pay(w, "k1", 500_00);
            w.sim.runFor(120_000);
            same(State.FAILED, p.state());
            books(w, 1_000_00, 0);
        });
        test("refund on timeout pays twice, and the audit catches it", () -> {
            World w = world();
            w.sw.setUnsafeRefunds(true);
            w.network.failNext(Msg.Type.CREDIT, Fault.DELAY, 60_000);
            pay(w, "k1", 500_00);
            w.sim.runFor(120_000);
            same(500_00L, w.audit().createdByError());
            same(1_500_00L, w.audit().customerMoney());
        });
        test("bank dies after saving the credit: paid exactly once", () -> {
            World w = world();
            w.beta.crashAfterNextCommit();
            Payment p = pay(w, "k1", 500_00);
            w.sim.runFor(30_000);
            same(State.CREDIT_UNKNOWN, p.state());
            w.beta.restart();
            w.sim.runFor(30_000);
            same(State.SUCCESS, p.state());
            books(w, 500_00, 500_00);
        });
        test("switch dies in every state and still finishes", () -> {
            for (int at = 0; at <= 1_600; at += 50) {
                World w = world();
                pay(w, "k1", 500_00);
                w.sim.runFor(at);
                w.sw.crash();
                w.sim.runFor(60_000);
                w.sw.restart();
                w.sim.runFor(60_000);
                same(1, w.sw.payments().size());
                same(true, w.sw.allFinal());
                same(List.of(), w.audit().problems());
            }
        });
        test("no refund while the payee bank is unreachable", () -> {
            World w = world();
            Payment p = cutOffWhilePaying(w, PaymentKind.TRANSFER);
            w.sim.runFor(3 * DAY);
            same(State.CREDIT_UNKNOWN, p.state());
            same(500_00L, w.audit().inTransit());
        });
        test("transfer refunded on T+3 pays Rs 200, once", () -> {
            World w = world();
            Payment p = cutOffWhilePaying(w, PaymentKind.TRANSFER);
            w.sim.runFor(3 * DAY);
            w.network.setOffline("BetaBank", false);
            w.network.failNext(Msg.Type.REVERSED, Fault.DROP, 0);     // forces a repeated refund request
            w.sim.runFor(60_000);
            same(State.REFUNDED, p.state());
            same(200_00L, p.compensation());
            same(1_200_00L, w.alpha.balance("asha"));
            same(200_00L, w.audit().compensationPaid());
            same(List.of(), w.audit().problems());
        });
        test("merchant payment refunded on T+3 is still in time", () -> {
            World w = world();
            Payment p = cutOffWhilePaying(w, PaymentKind.MERCHANT);
            w.sim.runFor(3 * DAY);
            w.network.setOffline("BetaBank", false);
            w.sim.runFor(60_000);
            same(State.REFUNDED, p.state());
            same(0L, p.compensation());
        });
        test("deadlines follow IST calendar days, not 24 hour periods", () -> {
            long paid = ist("2026-12-31T23:59");
            same(0L, RefundDeadline.compensation(paid, ist("2027-01-01T23:59"), PaymentKind.TRANSFER));
            same(100_00L, RefundDeadline.compensation(paid, ist("2027-01-02T00:00"), PaymentKind.TRANSFER));
            same(ist("2027-01-02T00:00"), RefundDeadline.lateFromMs(paid, PaymentKind.TRANSFER));
            same(0L, RefundDeadline.compensation(paid, ist("2027-01-05T23:59"), PaymentKind.MERCHANT));
            same(200_00L, RefundDeadline.compensation(paid, ist("2027-01-07T09:00"), PaymentKind.MERCHANT));
        });
        test("files on disk rebuild the same books", () -> {
            Path dir = Files.createTempDirectory("idempledgr-test");
            World w = onDisk(dir);
            w.alpha.openAccount("asha", 1_000_00);
            w.beta.openAccount("ravi", 0);
            pay(w, "k1", 250_00);
            w.sim.runFor(10_000);
            World again = onDisk(dir);
            same(w.alpha.balances(), again.alpha.balances());
            same(w.beta.balances(), again.beta.balances());
            same(State.SUCCESS, again.sw.payment("P1").state());
            same("P1", pay(again, "k1", 250_00).id);
        });
        test("half-written last journal record is dropped", () -> {
            Path f = Files.createTempDirectory("idempledgr-test").resolve("j");
            Journal.file(f).append("a", "1");
            Files.writeString(f, "deadbeef\tb\t", StandardOpenOption.APPEND);
            Journal j = Journal.file(f);
            j.append("c", "3");
            same(2, j.readAll().size());
            same("c", j.readAll().get(1)[0]);
        });
        test("damage inside the journal is reported, not skipped", () -> {
            Path f = Files.createTempDirectory("idempledgr-test").resolve("j");
            Journal j = Journal.file(f);
            j.append("DEBITED", "500");
            j.append("CREDITED", "500");
            Files.writeString(f, Files.readString(f).replaceFirst("500", "900"));
            throwsA(java.io.UncheckedIOException.class, () -> Journal.file(f));
        });
        test("final results are announced, and again after a restart", () -> {
            List<String> seen = new ArrayList<>();
            var c = PaymentSwitch.Config.standard();
            World w = new World(1, NOON, false, n -> Journal.inMemory(),
                    new PaymentSwitch.Config(c.replyTimeoutMs(), c.debitValidMs(), c.retry(), p -> seen.add(p.id + p.state())));
            w.alpha.openAccount("asha", 1_000_00);
            w.beta.openAccount("ravi", 0);
            pay(w, "k1", 100);
            w.sim.runFor(10_000);
            same(List.of("P1SUCCESS"), seen);
            w.sw.crash();
            w.sw.restart();
            same(List.of("P1SUCCESS", "P1SUCCESS"), seen);
        });
        test("300 random failure runs all end correctly", () -> {
            for (long seed = 1; seed <= 300; seed++) {
                Chaos.Result r = Chaos.run(seed, 40, false);
                if (!r.ok()) throw new AssertionError("seed " + seed + ": " + r);
            }
        });
        test("the same runs catch the unsafe variant", () -> {
            int broken = 0;
            for (long seed = 1; seed <= 50; seed++) if (!Chaos.run(seed, 40, true).audit().clean()) broken++;
            if (broken < 25) throw new AssertionError("only " + broken + " of 50 caught");
        });
        return tests;
    }

    private static World world() {
        World w = new World(1, NOON, false, n -> Journal.inMemory(), PaymentSwitch.Config.standard());
        w.alpha.openAccount("asha", 1_000_00);
        w.beta.openAccount("ravi", 0);
        return w;
    }

    private static World onDisk(Path dir) {
        return new World(1, NOON, false, n -> Journal.file(dir.resolve(n)), PaymentSwitch.Config.standard());
    }

    private static Payment pay(World w, String key, long paise) {
        return w.sw.submit(key, "AlphaBank", "asha", "BetaBank", "ravi", paise, PaymentKind.TRANSFER);
    }

    /** The debit happens, then BetaBank disappears before the credit reaches it. */
    private static Payment cutOffWhilePaying(World w, PaymentKind kind) {
        Payment p = w.sw.submit("k1", "AlphaBank", "asha", "BetaBank", "ravi", 500_00, kind);
        w.network.setOffline("BetaBank", true);
        return p;
    }

    private static void books(World w, long asha, long ravi) {
        same(asha, w.alpha.balance("asha"));
        same(ravi, w.beta.balance("ravi"));
        same(List.of(), w.audit().problems());
        same(0L, w.audit().inTransit());
    }

    private static long ist(String t) { return LocalDateTime.parse(t).atZone(RefundDeadline.IST).toInstant().toEpochMilli(); }

    private static void same(Object want, Object got) {
        if (!Objects.equals(want, got)) throw new AssertionError("wanted " + want + " but got " + got);
    }

    private static void throwsA(Class<? extends Exception> type, Test t) throws Exception {
        try {
            t.run();
        } catch (Exception e) {
            if (type.isInstance(e)) return;
            throw e;
        }
        throw new AssertionError("expected " + type.getSimpleName());
    }

    private void test(String name, Test t) {
        tests.add(DynamicTest.dynamicTest(name, () -> {
            t.run();
            System.out.println("ok    " + name);
        }));
    }
}
