package dev.idempledgr.interbank;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Local finality announcements can be replayed from the switch journal until this outbox records them. */
public final class FinalityOutbox implements FinalityListener {
    public record Record(String id, String result, String evidenceHash) {}
    public enum Submission { RECORDED, CONFLICT, UNAVAILABLE }
    public record Drain(int published, int pending, int conflicts) {}
    @FunctionalInterface public interface Chain { Submission recordFinal(Record record); }

    private final Journal journal;
    private final Mac hmac;
    private final String run;
    private final Map<String, Record> staged = new LinkedHashMap<>();
    private final Map<String, Record> pending = new LinkedHashMap<>();
    private final Map<String, Record> known = new HashMap<>();
    private int conflicts;

    public FinalityOutbox(Journal journal, byte[] secret) {
        if (secret.length < 32) throw new IllegalArgumentException("finality HMAC key needs at least 32 bytes");
        this.journal = journal;
        try {
            hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(secret, "HmacSHA256"));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not initialize the finality HMAC", error);
        }
        var rows = journal.readAll();
        if (rows.isEmpty()) {
            run = UUID.randomUUID().toString();
            journal.append("RUN", run);
        } else {
            String[] first = rows.getFirst();
            if (!first[0].equals("RUN")) throw new IllegalStateException("outbox has no run identifier");
            run = UUID.fromString(first[1]).toString();
            rows.subList(1, rows.size()).forEach(this::restore);
        }
    }

    @Override public void onFinal(Payment payment) {
        if (!payment.state().isFinal()) throw new IllegalArgumentException("payment is still open");
        String id = run + ":" + payment.id;
        if (known.containsKey(id) || staged.containsKey(id)) return;
        // Both inputs and outcome remain available in the switch journal if the process stops here.
        String evidence = String.join("\t", "idempledgr-final-v1", id, payment.state().name(), payment.key,
                payment.payerBank, payment.payerAccount, payment.payeeBank, payment.payeeAccount,
                Long.toString(payment.amount), payment.kind.name(), Long.toString(payment.createdAtMs),
                Long.toString(payment.changedAtMs()), Long.toString(payment.compensation()));
        String digest = HexFormat.of().formatHex(hmac.doFinal(evidence.getBytes(StandardCharsets.UTF_8)));
        staged.put(id, new Record(id, payment.state().name(), digest));
    }

    /** Save before publishing. Call outside the switch's simulated event loop. */
    public void flush() {
        var iterator = staged.values().iterator();
        while (iterator.hasNext()) {
            Record record = iterator.next();
            journal.append("QUEUE", record.id, record.result, record.evidenceHash);
            remember(record);
            iterator.remove();
        }
    }

    public Drain drain(Chain chain) {
        flush();
        int published = 0;
        var iterator = pending.values().iterator();
        while (iterator.hasNext()) {
            Record record = iterator.next();
            Submission submission = Objects.requireNonNull(chain.recordFinal(record));
            if (submission == Submission.UNAVAILABLE) break;
            if (submission == Submission.CONFLICT) {
                journal.append("CONFLICT", record.id);
                conflicts++;
            } else {
                journal.append("ACK", record.id);
                published++;
            }
            iterator.remove();
        }
        return new Drain(published, pending.size(), conflicts);
    }

    public int pending() { return pending.size() + staged.size(); }

    public String run() { return run; }

    private void restore(String[] row) {
        switch (row[0]) {
            case "QUEUE" -> remember(new Record(row[1], row[2], row[3]));
            case "ACK" -> pending.remove(row[1]);
            case "CONFLICT" -> {
                pending.remove(row[1]);
                conflicts++;
            }
            default -> throw new IllegalStateException("unknown outbox record " + row[0]);
        }
    }

    private void remember(Record record) {
        known.put(record.id, record);
        pending.put(record.id, record);
    }
}
