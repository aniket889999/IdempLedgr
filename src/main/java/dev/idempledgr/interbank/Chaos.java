package dev.idempledgr.interbank;

import java.util.EnumMap;
import java.util.Map;
import java.util.Random;

/** Random payments under random failures. A failing seed can be replayed exactly. */
public final class Chaos {
    public record Result(long seed, int payments, Map<Payment.State, Integer> outcomes, int crashes, int outages,
                         boolean finished, Audit audit, Network.Counts packets, long duplicatesBlocked) {
        public boolean ok() { return finished && audit.clean(); }
    }

    private static final long START = 1_798_700_000_000L;
    private static final long HOUR = 3_600_000, DAY = 24 * HOUR;

    private Chaos() {}

    public static Result run(long seed, int payments, boolean unsafe) {
        Random r = new Random(seed);
        var config = new PaymentSwitch.Config(1_000, 60_000, RetryPolicy.exponential(20_000, 300_000, seed), FinalityListener.NONE);
        World w = new World(seed, START, false, name -> Journal.inMemory(), config);
        w.sw.setUnsafeRefunds(unsafe);
        for (Bank b : w.banks()) for (int i = 0; i < 4; i++) b.openAccount("user" + i, 1_000_00);
        w.network.delays(10, 2_500);           // often slower than the 1 s timeout
        w.network.randomFaults(0.20, 0.20);

        int[] crashes = {0}, outages = {0};
        for (int i = 0; i < payments; i++) {
            String key = "key" + (r.nextInt(10) == 0 && i > 0 ? r.nextInt(i) : i);   // some keys repeat
            String from = r.nextBoolean() ? "AlphaBank" : "BetaBank", to = r.nextBoolean() ? "AlphaBank" : "BetaBank";
            String payer = "user" + r.nextInt(4), payee = r.nextInt(20) == 0 ? "nobody" : "user" + r.nextInt(4);
            long amount = 1 + r.nextInt(400_00);
            PaymentKind kind = r.nextBoolean() ? PaymentKind.TRANSFER : PaymentKind.MERCHANT;
            w.sim.after(r.nextInt(120_000), () -> {
                try {
                    if (w.sw.isUp()) w.sw.submit(key, from, payer, to, payee, amount, kind);
                } catch (PaymentSwitch.KeyReused expected) {
                    // the switch refused a reused key, as it should
                }
            });
        }
        for (int i = 0; i < 6; i++) {
            Node n = w.nodes().get(r.nextInt(3));
            long at = r.nextInt(120_000);
            long down = r.nextInt(4) == 0 ? (long) (r.nextDouble() * 8 * DAY) : r.nextInt(30_000);
            if (r.nextBoolean()) {
                boolean afterCommit = r.nextBoolean();
                w.sim.after(at, () -> {
                    crashes[0]++;
                    if (afterCommit && n instanceof Bank b && b.isUp()) b.crashAfterNextCommit(); else n.crash();
                });
                w.sim.after(at + down, n::restart);
            } else {
                w.sim.after(at, () -> { outages[0]++; w.network.setOffline(n.name(), true); });
                w.sim.after(at + down, () -> w.network.setOffline(n.name(), false));
            }
        }

        // Check the books throughout, not only at the end.
        int steps = 0;
        while (w.sim.now() < START + 9 * DAY && w.sim.step()) {
            if (++steps % 20 == 0 && w.nodes().stream().allMatch(Node::isUp)) {
                Audit a = w.audit();
                if (!a.clean()) return result(w, seed, crashes[0], outages[0], a);
            }
        }
        // The world heals; everything must now finish.
        for (Bank b : w.banks()) b.disarmCrash();
        for (Node n : w.nodes()) { n.restart(); w.network.setOffline(n.name(), false); }
        w.network.randomFaults(0, 0);
        w.sim.runFor(HOUR);
        return result(w, seed, crashes[0], outages[0], w.audit());
    }

    private static Result result(World world, long seed, int crashes, int outages, Audit audit) {
        long blocked = world.banks().stream().mapToLong(Bank::duplicatesBlocked).sum();
        return new Result(seed, world.sw.payments().size(), outcomes(world), crashes, outages,
                world.sw.allFinal(), audit, world.network.counts(), blocked);
    }

    private static Map<Payment.State, Integer> outcomes(World w) {
        Map<Payment.State, Integer> m = new EnumMap<>(Payment.State.class);
        w.sw.payments().forEach(p -> m.merge(p.state(), 1, Integer::sum));
        return m;
    }

    /** Arguments: number of runs (default 1000), payments per run (default 40), "unsafe" for the broken variant. */
    public static void main(String[] args) {
        int runs = args.length > 0 ? Integer.parseInt(args[0]) : 1000;
        int each = args.length > 1 ? Integer.parseInt(args[1]) : 40;
        boolean unsafe = args.length > 2 && args[2].equals("unsafe");
        Map<Payment.State, Integer> total = new EnumMap<>(Payment.State.class);
        int bad = 0, payments = 0, crashes = 0, outages = 0;
        long compensation = 0, lost = 0, duplicatePackets = 0, blocked = 0, violations = 0;
        for (long seed = 1; seed <= runs; seed++) {
            Result r = run(seed, each, unsafe);
            r.outcomes.forEach((k, v) -> total.merge(k, v, Integer::sum));
            payments += r.payments;
            crashes += r.crashes;
            outages += r.outages;
            compensation += r.audit.compensationPaid();
            lost += r.packets.packetsLost();
            duplicatePackets += r.packets.duplicatePacketsInjected();
            blocked += r.duplicatesBlocked;
            violations += r.audit.problems().size();
            if (!r.ok() && bad++ < 3) System.out.println("seed " + seed + " finished=" + r.finished + " " + r.audit.problems());
        }
        System.out.printf("%s: %d runs, %d payments, %d crashes, %d outages%n", unsafe ? "UNSAFE" : "SAFE", runs, payments, crashes, outages);
        System.out.println("outcomes " + total + ", compensation Rs " + compensation / 100);
        System.out.printf("Seeds 1..%d: %d packets lost, %d duplicate packets injected, %d duplicate postings blocked, %d rule violations%n",
                runs, lost, duplicatePackets, blocked, violations);
        System.out.println(bad == 0 ? "All runs correct" : bad + " runs broke the rules");
        if (bad > 0 && !unsafe) System.exit(1);
    }
}
