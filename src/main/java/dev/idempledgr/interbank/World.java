package dev.idempledgr.interbank;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Two banks and a switch, wired together. */
public final class World {
    public final Sim sim;
    public final EventLog log;
    public final Network network;
    public final Bank alpha, beta;
    public final PaymentSwitch sw;

    public World(long seed, long startMs, boolean logEvents, Function<String, Journal> journals, PaymentSwitch.Config config) {
        sim = new Sim(startMs);
        log = new EventLog(sim, logEvents);
        network = new Network(sim, seed, log);
        alpha = new Bank("AlphaBank", journals.apply("alpha"), network, sim, log);
        beta = new Bank("BetaBank", journals.apply("beta"), network, sim, log);
        network.add(alpha);
        network.add(beta);
        sw = new PaymentSwitch("Switch", Set.of("AlphaBank", "BetaBank"), journals.apply("switch"), network, sim, log, config);
        network.add(sw);
    }

    public List<Bank> banks() { return List.of(alpha, beta); }
    public List<Node> nodes() { return List.of(alpha, beta, sw); }
    public Audit audit() { return Audit.of(sw, banks()); }
}
