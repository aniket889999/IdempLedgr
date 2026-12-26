package dev.idempledgr.ledger;

import java.util.UUID;

import dev.idempledgr.ledger.LedgerDiagnostics.AccountStatement;
import dev.idempledgr.ledger.LedgerDiagnostics.Snapshot;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class LedgerReadController {
    private final LedgerDiagnostics diagnostics;

    LedgerReadController(LedgerDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
    }

    @GetMapping("/invariants")
    Snapshot invariants() {
        return diagnostics.snapshot();
    }

    @GetMapping("/accounts/{id}/entries")
    AccountStatement entries(@RequestHeader("X-Client-Id") UUID clientId, @PathVariable UUID id) {
        return diagnostics.statement(clientId, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer account not found"));
    }
}
