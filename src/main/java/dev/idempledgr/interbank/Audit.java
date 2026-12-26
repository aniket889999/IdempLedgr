package dev.idempledgr.interbank;

import dev.idempledgr.interbank.Bank.Entry;
import dev.idempledgr.interbank.Msg.Type;
import dev.idempledgr.interbank.Payment.State;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Compares the books of all banks with each other and with the switch.
 * Only meaningful while every node is up.
 */
public record Audit(long customerMoney, long inTransit, long compensationPaid, long opening,
                    long createdByError, List<String> problems) {

    public static Audit of(PaymentSwitch sw, Collection<Bank> banks) {
        List<String> problems = new ArrayList<>();
        Map<String, Entry> debits = new HashMap<>(), credits = new HashMap<>();
        long customers = 0, settlement = 0, opening = 0, compensation = 0;
        for (Bank b : banks) {
            debits.putAll(b.debits());
            credits.putAll(b.credits());
            long sum = 0;
            for (var a : b.balances().entrySet()) {
                sum += a.getValue();
                if (a.getKey().charAt(0) != '~') {
                    customers += a.getValue();
                    if (a.getValue() < 0) problems.add(a.getKey() + " is overdrawn");
                }
            }
            if (sum != 0) problems.add(b.name() + "'s books do not balance");
            settlement += b.balance(Bank.SETTLEMENT);
            opening -= b.balance(Bank.OPENING);
            compensation -= b.balance(Bank.COMPENSATION);
        }

        long expectedInTransit = 0, created = 0;
        for (var d : debits.entrySet()) {
            Entry c = credits.get(d.getKey());
            boolean paid = c != null && c.status() == Type.CREDITED;
            if (d.getValue().status() == Type.DEBITED && !paid) expectedInTransit += d.getValue().amount();
            if (d.getValue().status() == Type.REVERSED && paid) {
                created += d.getValue().amount();
                problems.add(d.getKey() + " was both paid and refunded");
            }
        }
        for (var c : credits.entrySet()) {
            Entry d = debits.get(c.getKey());
            if (c.getValue().status() == Type.CREDITED
                    && (d == null || d.status() != Type.DEBITED && d.status() != Type.REVERSED))
                problems.add(c.getKey() + " was paid without a debit");
        }
        if (settlement != expectedInTransit - created) problems.add("settlement accounts do not match open payments");

        for (Payment p : sw.payments()) {
            Entry d = debits.get(p.id), c = credits.get(p.id);
            boolean paid = c != null && c.status() == Type.CREDITED;
            Type ds = d == null ? null : d.status();
            boolean ok = switch (p.state()) {
                case SUCCESS -> ds == Type.DEBITED && paid;
                case REFUNDED -> ds == Type.REVERSED && !paid;
                case FAILED -> (ds == Type.DECLINED || ds == Type.DEBIT_VOIDED) && c == null;
                default -> true;
            };
            if (!ok) problems.add(p.id + " is " + p.state() + " but the banks disagree");
        }
        return new Audit(customers, expectedInTransit, compensation, opening, created, List.copyOf(problems));
    }

    public boolean clean() { return problems.isEmpty(); }
}
