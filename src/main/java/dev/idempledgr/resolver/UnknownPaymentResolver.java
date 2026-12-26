package dev.idempledgr.resolver;

import java.util.List;
import java.util.Optional;

import dev.idempledgr.bank.BankClient;
import dev.idempledgr.bank.BankClient.Attempt;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.resolver.ResolutionStore.Check;
import org.springframework.stereotype.Component;

@Component
public class UnknownPaymentResolver {
    private final ResolutionStore store;
    private final BankClient bank;

    public UnknownPaymentResolver(ResolutionStore store, BankClient bank) {
        this.store = store;
        this.bank = bank;
    }

    public boolean resolveNext() {
        Optional<Check> due = store.claimNext();
        if (due.isEmpty()) {
            return false;
        }

        Check check = due.get();
        try {
            Attempt status = bank.checkStatus(check.credit().bankReference());
            List<Attempt> replies = status.outcome() == Outcome.NOT_FOUND
                    ? List.of(status, bank.sendCredit(check.credit()))
                    : List.of(status);
            store.complete(check, replies);
            return true;
        } catch (InterruptedException interrupted) {
            // After the claim expires, another resolver can check the same reference.
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
