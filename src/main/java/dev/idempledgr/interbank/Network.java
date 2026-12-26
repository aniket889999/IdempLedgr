package dev.idempledgr.interbank;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

/** Unreliable network: loses, delays, reorders and repeats messages. */
public final class Network {
    public enum Fault { DROP, DUPLICATE, DELAY }
    public record Counts(long packetsLost, long duplicatePacketsInjected) {}

    private record Armed(Fault fault, long delayMs) {}

    private final Sim sim;
    private final Random random;
    private final EventLog log;
    private final Map<String, Node> nodes = new HashMap<>();
    private final Set<String> offline = new HashSet<>();
    private final Map<Msg.Type, Armed> armed = new HashMap<>();
    private Consumer<String> onReconnect = node -> {};

    private double dropRate, duplicateRate;
    private long minDelayMs = 200, maxDelayMs = 200;
    private long packetsLost, duplicatePacketsInjected;

    public Network(Sim sim, long seed, EventLog log) {
        this.sim = sim;
        this.random = new Random(seed);
        this.log = log;
    }

    public void add(Node node) { nodes.put(node.name(), node); }

    public void delays(long minMs, long maxMs) { minDelayMs = minMs; maxDelayMs = maxMs; }

    public void randomFaults(double drop, double duplicate) { dropRate = drop; duplicateRate = duplicate; }

    /** Cut a node off from everyone, or reconnect it. */
    public void setOffline(String node, boolean isOffline) {
        if (isOffline) offline.add(node);
        else if (offline.remove(node)) onReconnect.accept(node);
    }

    void onReconnect(Consumer<String> listener) { onReconnect = listener; }

    public boolean isOffline(String node) { return offline.contains(node); }

    /** Apply a fault to the next message of this type only. */
    public void failNext(Msg.Type type, Fault fault, long delayMs) { armed.put(type, new Armed(fault, delayMs)); }

    public void clearArmed() { armed.clear(); }

    public void send(Msg m) {
        Armed a = armed.remove(m.type());
        if (a != null && a.fault == Fault.DROP) {
            packetsLost++;
            log.add(m.paymentId(), "lost", m.type() + " from " + m.from() + " to " + m.to() + " was lost");
            return;
        }
        if (random.nextDouble() < dropRate) {
            packetsLost++;
            return;
        }
        long extra = 0;
        if (a != null && a.fault == Fault.DELAY) {
            extra = a.delayMs;
            log.add(m.paymentId(), "late", m.type() + " to " + m.to() + " is stuck for " + extra / 1000 + " s");
        }
        deliverAfter(extra + delay(), m);
        if (a != null && a.fault == Fault.DUPLICATE) {
            duplicatePacketsInjected++;
            log.add(m.paymentId(), "twice", m.type() + " to " + m.to() + " was sent twice");
            deliverAfter(delay() + 400, m);
        }
        if (random.nextDouble() < duplicateRate) {
            duplicatePacketsInjected++;
            deliverAfter(delay(), m);
        }
    }

    private long delay() {
        return minDelayMs + (long) (random.nextDouble() * (maxDelayMs - minDelayMs + 1));
    }

    private void deliverAfter(long ms, Msg m) {
        if (cut(m)) {
            packetsLost++;
            return;
        }
        sim.after(ms, () -> {
            Node to = nodes.get(m.to());
            if (!cut(m) && to != null && to.isUp()) to.handle(m);
            else packetsLost++;
        });
    }

    private boolean cut(Msg m) { return offline.contains(m.from()) || offline.contains(m.to()); }

    public Counts counts() { return new Counts(packetsLost, duplicatePacketsInjected); }
}
