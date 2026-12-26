package dev.idempledgr.interbank;

import java.util.PriorityQueue;

/** Virtual clock and event queue. Same seed, same run. */
public final class Sim {
    private record Event(long at, long seq, Runnable action) {}

    private final PriorityQueue<Event> queue = new PriorityQueue<>(
            (a, b) -> a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.seq, b.seq));
    private long now;
    private long seq;

    public Sim(long startMs) { now = startMs; }

    public long now() { return now; }

    public void after(long delayMs, Runnable action) {
        queue.add(new Event(now + Math.max(0, delayMs), seq++, action));
    }

    /** Runs the next event. Returns false when nothing is scheduled. */
    public boolean step() {
        Event e = queue.poll();
        if (e == null) return false;
        now = e.at;
        e.action.run();
        return true;
    }

    public void runUntil(long timeMs) {
        while (!queue.isEmpty() && queue.peek().at <= timeMs) step();
        now = Math.max(now, timeMs);
    }

    public void runFor(long ms) { runUntil(now + ms); }
}
