package dev.idempledgr.outbox;

import java.util.Optional;

import dev.idempledgr.bank.BankClient;
import dev.idempledgr.bank.BankClient.Attempt;
import dev.idempledgr.outbox.OutboxStore.Claim;
import org.springframework.stereotype.Component;

@Component
public class OutboxWorker {
    private final OutboxStore store;
    private final BankClient bank;

    public OutboxWorker(OutboxStore store, BankClient bank) {
        this.store = store;
        this.bank = bank;
    }

    public boolean dispatchNext() {
        Optional<Claim> next = store.claimNext();
        if (next.isEmpty()) {
            return false;
        }
        Claim claim = next.get();
        try {
            Attempt attempt = bank.sendCredit(claim.credit());
            store.complete(claim, attempt);
            return true;
        } catch (InterruptedException interrupted) {
            // An interrupted worker leaves the lease for a later worker to reclaim.
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
