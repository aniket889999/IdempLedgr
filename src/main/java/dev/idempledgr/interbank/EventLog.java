package dev.idempledgr.interbank;

import java.util.ArrayDeque;
import java.util.List;

/** Recent events for the demo screen. Not a source of truth. */
public final class EventLog {
    public record Entry(long id, long atMs, String paymentId, String tag, String text) {}

    private static final int KEEP = 300;
    private final Sim sim;
    private final boolean enabled;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private long nextId = 1;

    public EventLog(Sim sim, boolean enabled) { this.sim = sim; this.enabled = enabled; }

    public void add(String paymentId, String tag, String text) {
        if (!enabled) return;
        entries.addLast(new Entry(nextId++, sim.now(), paymentId, tag, text));
        if (entries.size() > KEEP) entries.removeFirst();
    }

    public List<Entry> all() { return List.copyOf(entries); }
}
