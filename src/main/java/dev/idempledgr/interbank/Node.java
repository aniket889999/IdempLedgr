package dev.idempledgr.interbank;

public interface Node {
    String name();
    boolean isUp();
    void handle(Msg msg);
    /** Lose everything in memory. The journal survives. */
    void crash();
    /** Rebuild state from the journal. */
    void restart();
}
