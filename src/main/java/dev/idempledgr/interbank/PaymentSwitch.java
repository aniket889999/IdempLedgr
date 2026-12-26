package dev.idempledgr.interbank;

import dev.idempledgr.interbank.Msg.Type;
import dev.idempledgr.interbank.Payment.State;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Drives each payment to SUCCESS, REFUNDED or FAILED.
 *
 * A timeout never decides anything. It moves the payment to an UNKNOWN state,
 * where the switch asks the bank to void it. The bank's reply is final either
 * way: "already done" or "voided for good". Matches spec/InterbankPayment.tla.
 */
public final class PaymentSwitch implements Node {
    public record Config(long replyTimeoutMs, long debitValidMs, RetryPolicy retry, FinalityListener onFinal,
                         int requestsPerBankPerSecond) {
        public Config(long replyTimeoutMs, long debitValidMs, RetryPolicy retry, FinalityListener onFinal) {
            this(replyTimeoutMs, debitValidMs, retry, onFinal, 100);
        }

        public Config {
            if (replyTimeoutMs <= 0 || debitValidMs < 0 || requestsPerBankPerSecond < 1 || requestsPerBankPerSecond > 1_000)
                throw new IllegalArgumentException("invalid switch timeout or request limit");
            Objects.requireNonNull(retry);
            Objects.requireNonNull(onFinal);
        }

        public static Config standard() {
            return new Config(2_000, 5 * 60_000, RetryPolicy.exponential(5_000, 300_000, 1), FinalityListener.NONE);
        }
    }

    public static final class KeyReused extends RuntimeException {
        private static final long serialVersionUID = 1L;
        KeyReused(String key) { super("idempotency key was already used for a different payment: " + key); }
    }

    private final String name;
    private final Set<String> banks;
    private final Journal journal;
    private final Network network;
    private final Sim sim;
    private final EventLog log;
    private final Config config;
    private final long requestGapMs;
    private final Map<String, BankQueue> queues = new HashMap<>();

    private Map<String, Payment> payments = new LinkedHashMap<>();
    private Map<String, String> idByKey = new HashMap<>();
    private boolean up = true;
    private boolean unsafeRefunds;
    private long timers;
    private long contradictions;
    private long resumeAfter;

    public PaymentSwitch(String name, Set<String> banks, Journal journal, Network network, Sim sim, EventLog log, Config config) {
        this.name = name;
        this.banks = Set.copyOf(banks);
        this.journal = journal;
        this.network = network;
        this.sim = sim;
        this.log = log;
        this.config = config;
        requestGapMs = Math.ceilDiv(1_000L, config.requestsPerBankPerSecond);
        network.onReconnect(this::bankReconnected);
        resume();
    }

    /** Same key and same details return the same payment. Same key with different details throws. */
    public Payment submit(String key, String payerBank, String payerAccount, String payeeBank, String payeeAccount,
                          long amountPaise, PaymentKind kind) {
        if (!up) throw new IllegalStateException(name + " is down");
        Checks.name(key); Checks.name(payerAccount); Checks.name(payeeAccount);
        if (amountPaise <= 0) throw new IllegalArgumentException("amount must be positive");
        if (!banks.contains(payerBank) || !banks.contains(payeeBank)) throw new IllegalArgumentException("unknown bank");
        Payment p = new Payment("P" + (payments.size() + 1), key, payerBank, payerAccount, payeeBank, payeeAccount,
                amountPaise, kind, sim.now());
        String existingId = idByKey.get(key);
        if (existingId != null) {
            Payment existing = payments.get(existingId);
            if (!existing.sameRequest(p)) throw new KeyReused(key);
            log.add(existing.id, "guard", "Same request again: returned " + existing.id + ", started nothing new");
            return existing;
        }
        journal.append("NEW", p.id, key, payerBank, payerAccount, payeeBank, payeeAccount,
                Long.toString(amountPaise), kind.name(), Long.toString(p.createdAtMs));
        remember(p);
        log.add(p.id, "state", "Payment accepted");
        drive(p);
        return p;
    }

    @Override public void handle(Msg m) {
        if (!up) return;
        Payment p = payments.get(m.paymentId());
        if (p == null) return;
        boolean debiting = p.state == State.DEBIT_PENDING || p.state == State.DEBIT_UNKNOWN;
        boolean crediting = p.state == State.CREDIT_PENDING || p.state == State.CREDIT_UNKNOWN;
        switch (m.type()) {
            case DEBITED -> {
                if (!debiting) return;
                // Nothing has been sent to the payee bank yet, so refunding a stale debit is safe.
                boolean stale = sim.now() - p.createdAtMs > config.debitValidMs;
                move(p, stale ? State.REFUND_PENDING : State.CREDIT_PENDING, 0);
            }
            case DECLINED, DEBIT_VOIDED -> { if (debiting) move(p, State.FAILED, 0); }
            case CREDITED -> {
                if (crediting) move(p, State.SUCCESS, 0);
                else if (p.state == State.REFUND_PENDING || p.state == State.REFUNDED) {
                    contradictions++;
                    log.add(p.id, "alarm", "Payee bank says PAID, but this payment is being refunded");
                }
            }
            case REJECTED, CREDIT_VOIDED -> { if (crediting) move(p, State.REFUND_PENDING, 0); }
            case REVERSED -> { if (p.state == State.REFUND_PENDING) move(p, State.REFUNDED, m.compensation()); }
            case CONFLICT -> {
                contradictions++;
                log.add(p.id, "alarm", m.from() + " holds different details for this payment");
            }
            default -> throw new IllegalArgumentException("not a reply: " + m.type());
        }
    }

    private void move(Payment p, State next, long compensation) {
        journal.append("STATE", p.id, next.name(), Long.toString(sim.now()), Long.toString(compensation));
        apply(p, next, sim.now(), compensation);
        log.add(p.id, "state", describe(next));
        if (next.isFinal()) config.onFinal.onFinal(p); else drive(p);
    }

    private static void apply(Payment p, State next, long at, long compensation) {
        p.state = next;
        p.changedAtMs = at;
        p.compensation = compensation;
        p.attempt = 0;
        p.timer = 0;
        p.sentInState = false;
    }

    /** Queue the request the current state calls for. Time spent in the queue is not a bank timeout. */
    private void drive(Payment p) {
        Type request = switch (p.state) {
            case DEBIT_PENDING -> Type.DEBIT;
            case DEBIT_UNKNOWN -> Type.VOID_DEBIT;
            case CREDIT_PENDING -> Type.CREDIT;
            case CREDIT_UNKNOWN -> Type.VOID_CREDIT;
            case REFUND_PENDING -> Type.REVERSE;
            default -> throw new IllegalStateException("final payment: " + p.id);
        };
        String bank = destination(p);
        boolean toPayee = p.state == State.CREDIT_PENDING || p.state == State.CREDIT_UNKNOWN;
        Msg message = new Msg(request, p.id, name, bank, toPayee ? p.payeeAccount : p.payerAccount,
                p.amount, p.kind, p.createdAtMs, 0);
        boolean first = !p.sentInState && (request == Type.DEBIT || request == Type.CREDIT);
        queues.computeIfAbsent(bank, BankQueue::new).add(new Dispatch(p, p.state, message), first);
    }

    private static String destination(Payment p) {
        return p.state == State.CREDIT_PENDING || p.state == State.CREDIT_UNKNOWN ? p.payeeBank : p.payerBank;
    }

    private void send(Dispatch job) {
        Payment p = job.payment;
        journal.append("SEND", p.id, p.state.name(), Integer.toString(p.attempt), Long.toString(sim.now()));
        p.sentInState = true;
        network.send(job.message);
        boolean pending = p.state == State.DEBIT_PENDING || p.state == State.CREDIT_PENDING;
        int nextAttempt = p.attempt < Integer.MAX_VALUE ? p.attempt + 1 : p.attempt;
        long wait = pending ? config.replyTimeoutMs : config.retry.delayMs(nextAttempt, p.id);
        long timer = p.timer = ++timers;
        sim.after(wait, () -> {
            if (up && payments.get(p.id) == p && p.timer == timer) {
                p.timer = 0;
                onTimeout(p);
            }
        });
    }

    private void onTimeout(Payment p) {
        switch (p.state) {
            case DEBIT_PENDING -> move(p, State.DEBIT_UNKNOWN, 0);
            case CREDIT_PENDING -> move(p, unsafeRefunds ? State.REFUND_PENDING : State.CREDIT_UNKNOWN, 0);
            default -> retry(p);
        }
    }

    private void retry(Payment p) {
        if (p.attempt < Integer.MAX_VALUE) p.attempt++;
        if (p.attempt <= 3 || Integer.bitCount(p.attempt) == 1)
            log.add(p.id, "retry", "No reply yet, asking again (try " + p.attempt + ")");
        drive(p);
    }

    private void bankReconnected(String bank) {
        if (!up) return;
        for (Payment p : payments.values()) {
            if (p.timer != 0 && destination(p).equals(bank)
                    && (p.state == State.DEBIT_UNKNOWN || p.state == State.CREDIT_UNKNOWN || p.state == State.REFUND_PENDING)) {
                p.timer = 0;
                retry(p);
            }
        }
    }

    private record Dispatch(Payment payment, State state, Msg message) {}

    private final class BankQueue {
        private final String bank;
        private final ArrayDeque<Dispatch> first = new ArrayDeque<>();
        private final ArrayDeque<Dispatch> other = new ArrayDeque<>();
        private long nextAt = Math.max(sim.now(), resumeAfter);
        private boolean scheduled;

        BankQueue(String bank) { this.bank = bank; }

        void add(Dispatch job, boolean priority) {
            (priority ? first : other).addLast(job);
            schedule();
        }

        private void schedule() {
            if (scheduled || (first.isEmpty() && other.isEmpty())) return;
            scheduled = true;
            sim.after(nextAt - sim.now(), this::dispatch);
        }

        private void dispatch() {
            scheduled = false;
            if (!up || queues.get(bank) != this) return;
            while (!first.isEmpty() || !other.isEmpty()) {
                Dispatch job = (first.isEmpty() ? other : first).removeFirst();
                if (job.payment.state != job.state) continue;
                nextAt = sim.now() + requestGapMs;
                send(job);
                break;
            }
            schedule();
        }
    }

    private void remember(Payment p) {
        payments.put(p.id, p);
        idByKey.put(p.key, p.id);
    }

    private void resume() {
        var records = journal.readAll();
        // Leave a full rate window after recovery. A prior process may have just sent requests.
        resumeAfter = sim.now() + (records.isEmpty() ? 0 : 1_000);
        for (String[] r : records) {
            switch (r[0]) {
                case "NEW" -> remember(new Payment(r[1], r[2], r[3], r[4], r[5], r[6], Long.parseLong(r[7]),
                        PaymentKind.valueOf(r[8]), Long.parseLong(r[9])));
                case "STATE" -> apply(payments.get(r[1]), State.valueOf(r[2]), Long.parseLong(r[3]), Long.parseLong(r[4]));
                case "SEND" -> {
                    Payment p = payments.get(r[1]);
                    p.sentInState = true;
                    p.attempt = Integer.parseInt(r[3]);
                }
                default -> throw new IllegalStateException("unknown switch journal record " + r[0]);
            }
        }
        for (Payment p : payments.values())
            if (p.state.isFinal()) config.onFinal.onFinal(p); else drive(p);
    }

    private static String describe(State s) {
        return switch (s) {
            case DEBIT_PENDING -> "Asking payer bank for the money";
            case DEBIT_UNKNOWN -> "Payer bank is silent: result UNKNOWN, asking it to void or confirm";
            case CREDIT_PENDING -> "Payer debited, asking payee bank to pay";
            case CREDIT_UNKNOWN -> "Payee bank is silent: result UNKNOWN, asking it to void or confirm";
            case REFUND_PENDING -> "Returning the money to the payer";
            case SUCCESS -> "SUCCESS";
            case REFUNDED -> "REFUNDED";
            case FAILED -> "FAILED, no money was taken";
        };
    }

    /** Demo only: refund on timeout, the bug this design prevents. */
    public void setUnsafeRefunds(boolean on) { unsafeRefunds = on; }

    @Override public void crash() {
        up = false;
        queues.clear();
        payments = new LinkedHashMap<>();
        idByKey = new HashMap<>();
    }

    @Override public void restart() {
        if (up) return;
        up = true;
        log.add("", "restart", name + " restarted and picked up unfinished payments");
        resume();
    }

    @Override public String name() { return name; }
    @Override public boolean isUp() { return up; }
    public Collection<Payment> payments() { return Collections.unmodifiableCollection(payments.values()); }
    public Payment payment(String id) { return payments.get(id); }
    public long contradictions() { return contradictions; }
    public boolean allFinal() { return payments.values().stream().allMatch(p -> p.state.isFinal()); }
}
