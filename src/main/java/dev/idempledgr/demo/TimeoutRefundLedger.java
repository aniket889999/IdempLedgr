package dev.idempledgr.demo;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import dev.idempledgr.bank.BankClient;
import dev.idempledgr.bank.BankProtocol;
import dev.idempledgr.bank.BankProtocol.Credit;
import dev.idempledgr.bank.BankProtocol.Outcome;

/**
 * A deliberately wrong ledger for the demo: it treats silence from the bank as a failure and refunds.
 * It keeps no real accounts and models no real company's system.
 */
final class TimeoutRefundLedger {
    enum State { SENDING, PAID, REFUNDED }

    private final BankClient bank;
    private final Map<UUID, State> payments = new ConcurrentHashMap<>();

    TimeoutRefundLedger(BankClient bank) {
        this.bank = bank;
    }

    void pay(UUID reference, long amountPaise) throws InterruptedException {
        payments.put(reference, State.SENDING);
        Outcome outcome = bank.sendCredit(new Credit(reference, BankProtocol.SIMPLE_LEDGER_RECIPIENT, amountPaise)).outcome();
        payments.put(reference, outcome == Outcome.CREDITED ? State.PAID : State.REFUNDED);
    }

    Map<UUID, State> payments() {
        return Map.copyOf(payments);
    }
}
