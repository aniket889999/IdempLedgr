package dev.idempledgr.interbank;

import dev.idempledgr.interbank.Msg.Type;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * One bank with its own journal and double-entry books.
 *
 * The first request about a payment decides the answer. The answer and the
 * money movement are one journal record, and every repeat returns the stored
 * answer. Voiding a payment the bank has never seen stores a tombstone, so a
 * request that arrives later is refused.
 */
public final class Bank implements Node {
    public static final String OPENING = "~OPENING";
    public static final String SETTLEMENT = "~SETTLEMENT";
    public static final String COMPENSATION = "~COMPENSATION";

    /** The stored answer for one side of one payment. */
    public record Entry(Type status, String account, long amount, PaymentKind kind, long paidAtMs, long compensation) {}

    private final String name;
    private final Journal journal;
    private final Network network;
    private final Sim sim;
    private final EventLog log;

    private Map<String, Long> balances = new TreeMap<>();
    private Map<String, Entry> debits = new HashMap<>();
    private Map<String, Entry> credits = new HashMap<>();
    private boolean up = true;
    private boolean crashAfterNextCommit;
    private long duplicatesBlocked;

    public Bank(String name, Journal journal, Network network, Sim sim, EventLog log) {
        this.name = name;
        this.journal = journal;
        this.network = network;
        this.sim = sim;
        this.log = log;
        replay();
    }

    public void openAccount(String account, long openingPaise) {
        Checks.name(account);
        if (openingPaise < 0) throw new IllegalArgumentException("negative opening balance");
        if (!balances.containsKey(account)) commit("OPEN", "-", account, openingPaise, PaymentKind.TRANSFER, 0, 0);
    }

    @Override public void handle(Msg m) {
        if (!up) return;
        boolean debitSide = switch (m.type()) {
            case DEBIT, VOID_DEBIT, REVERSE -> true;
            case CREDIT, VOID_CREDIT -> false;
            default -> throw new IllegalArgumentException("not a bank request: " + m.type());
        };
        Map<String, Entry> side = debitSide ? debits : credits;
        Entry e = side.get(m.paymentId());
        if (e != null && !(e.account.equals(m.account()) && e.amount == m.amount())) {
            network.send(m.reply(Type.CONFLICT, 0));
            return;
        }
        Type result = decide(m, e);
        if (result == null) return;
        if (e == null || e.status != result) {
            long compensation = result == Type.REVERSED
                    ? RefundDeadline.compensation(m.paidAtMs(), sim.now(), m.kind()) : 0;
            commit(result.name(), m.paymentId(), m.account(), m.amount(), m.kind(), m.paidAtMs(), compensation);
            log.add(m.paymentId(), "bank", name + ": " + describe(result));
            if (crashAfterNextCommit) {
                log.add(m.paymentId(), "crash", name + " crashed after saving, before replying");
                crash();
                return;
            }
        } else {
            if ((m.type() == Type.DEBIT && result == Type.DEBITED)
                    || (m.type() == Type.CREDIT && result == Type.CREDITED)
                    || (m.type() == Type.REVERSE && result == Type.REVERSED)) duplicatesBlocked++;
            if (m.type() == Type.CREDIT && result == Type.CREDIT_VOIDED) {
                log.add(m.paymentId(), "guard", name + " refused a late credit: the payment was already voided");
            } else if (m.type() == Type.CREDIT && result == Type.CREDITED) {
                log.add(m.paymentId(), "guard", name + " saw a repeated credit and did not pay again");
            }
        }
        network.send(m.reply(result, side.get(m.paymentId()).compensation));
    }

    private Type decide(Msg m, Entry e) {
        return switch (m.type()) {
            case DEBIT -> e != null ? e.status
                    : canPay(m.account(), m.amount()) ? Type.DEBITED : Type.DECLINED;
            case VOID_DEBIT -> e != null ? e.status : Type.DEBIT_VOIDED;
            // Only a real debit can be reversed. Anything else is a caller bug: stay silent, move nothing.
            case REVERSE -> e != null && (e.status == Type.DEBITED || e.status == Type.REVERSED) ? Type.REVERSED : null;
            case CREDIT -> e != null ? e.status
                    : isCustomer(m.account()) ? Type.CREDITED : Type.REJECTED;
            case VOID_CREDIT -> e != null ? e.status : Type.CREDIT_VOIDED;
            default -> throw new IllegalStateException();
        };
    }

    private boolean isCustomer(String account) { return account.charAt(0) != '~' && balances.containsKey(account); }

    private boolean canPay(String account, long amount) { return isCustomer(account) && balances.get(account) >= amount; }

    private void commit(String op, String paymentId, String account, long amount, PaymentKind kind, long paidAt, long comp) {
        String[] record = {op, paymentId, account, Long.toString(amount), kind.name(), Long.toString(paidAt), Long.toString(comp)};
        journal.append(record);
        apply(record);
    }

    private void apply(String[] r) {
        String id = r[1], account = r[2];
        long amount = Long.parseLong(r[3]), comp = Long.parseLong(r[6]);
        if (r[0].equals("OPEN")) {
            balances.put(account, 0L);
            post(OPENING, account, amount);
            return;
        }
        Type status = Type.valueOf(r[0]);
        Entry e = new Entry(status, account, amount, PaymentKind.valueOf(r[4]), Long.parseLong(r[5]), comp);
        switch (status) {
            case DEBITED -> { debits.put(id, e); post(account, SETTLEMENT, amount); }
            case REVERSED -> {
                debits.put(id, e);
                post(SETTLEMENT, account, amount);
                if (comp > 0) post(COMPENSATION, account, comp);
            }
            case DECLINED, DEBIT_VOIDED -> debits.put(id, e);
            case CREDITED -> { credits.put(id, e); post(SETTLEMENT, account, amount); }
            case REJECTED, CREDIT_VOIDED -> credits.put(id, e);
            default -> throw new IllegalStateException("unknown journal record " + r[0]);
        }
    }

    private void post(String from, String to, long amount) {
        balances.merge(from, -amount, Math::addExact);
        balances.merge(to, amount, Math::addExact);
    }

    private void replay() { journal.readAll().forEach(this::apply); }

    private static String describe(Type t) {
        return switch (t) {
            case DEBITED -> "money taken from payer";
            case DECLINED -> "payment declined";
            case DEBIT_VOIDED -> "debit voided, no money taken";
            case REVERSED -> "money returned to payer";
            case CREDITED -> "money paid to payee";
            case REJECTED -> "credit rejected, no such account";
            case CREDIT_VOIDED -> "credit voided, any late credit will be refused";
            default -> t.name();
        };
    }

    /** Test hook: save the next decision, then die before answering. */
    public void crashAfterNextCommit() { crashAfterNextCommit = true; }

    public void disarmCrash() { crashAfterNextCommit = false; }

    @Override public void crash() {
        up = false;
        crashAfterNextCommit = false;
        balances = new TreeMap<>();
        debits = new HashMap<>();
        credits = new HashMap<>();
    }

    @Override public void restart() {
        if (up) return;
        replay();
        up = true;
        log.add("", "restart", name + " restarted and rebuilt its books from the journal");
    }

    @Override public String name() { return name; }
    @Override public boolean isUp() { return up; }
    public Map<String, Long> balances() { return Collections.unmodifiableMap(balances); }
    public Map<String, Entry> debits() { return Collections.unmodifiableMap(debits); }
    public Map<String, Entry> credits() { return Collections.unmodifiableMap(credits); }
    public long balance(String account) { return balances.getOrDefault(account, 0L); }
    public long duplicatesBlocked() { return duplicatesBlocked; }
}
