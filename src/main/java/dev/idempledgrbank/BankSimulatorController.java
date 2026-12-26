package dev.idempledgrbank;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import dev.idempledgr.bank.BankProtocol;
import dev.idempledgr.bank.BankProtocol.Credit;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.bank.BankProtocol.Reply;
import dev.idempledgr.bank.BankProtocol.SettlementLine;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class BankSimulatorController {
    /** Payments to this test recipient are always declined, as if the account were closed. */
    private static final String CLOSED_ACCOUNT = "closed-account@demo";
    private static final Behavior NORMAL = new Behavior(Mode.CREDIT, 0);

    private final BankCreditStore store;
    private final SettlementSigner signer;
    private final ConcurrentMap<UUID, Behavior> faults = new ConcurrentHashMap<>();

    BankSimulatorController(BankCreditStore store, SettlementSigner signer) {
        this.store = store;
        this.signer = signer;
    }

    @PostMapping("/credits")
    ResponseEntity<Reply> credit(@RequestBody Credit credit) throws InterruptedException {
        if (credit.bankReference() == null || credit.recipientReference() == null
                || credit.recipientReference().isBlank() || credit.recipientReference().length() > 200
                || credit.amountPaise() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A bank reference, recipient, and positive amount are required");
        }
        Behavior behavior = faults.getOrDefault(credit.bankReference(),
                CLOSED_ACCOUNT.equals(credit.recipientReference()) ? new Behavior(Mode.DECLINE, 0) : NORMAL);
        if (behavior.mode() == Mode.DELAY_CREDIT || behavior.mode() == Mode.SILENT_BEFORE_CREDIT) {
            Thread.sleep(behavior.delayMillis());
        }
        if (behavior.mode() == Mode.SILENT_BEFORE_CREDIT) {
            return ResponseEntity.noContent().build();
        }

        Outcome proposed = behavior.mode() == Mode.DECLINE ? Outcome.DECLINED : Outcome.CREDITED;
        Reply reply = store.record(credit, proposed);
        if (behavior.mode() == Mode.DROP_REPLY_AFTER_CREDIT) {
            // The database commit has already happened before the sender times out.
            Thread.sleep(behavior.delayMillis());
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok(reply);
    }

    @GetMapping("/credits/{reference}")
    Reply status(@PathVariable UUID reference) {
        return store.status(reference);
    }

    @GetMapping(value = "/settlement-file", produces = "text/csv;charset=UTF-8")
    ResponseEntity<byte[]> settlementFile(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        LocalDate day = date == null ? LocalDate.now(ZoneOffset.UTC) : date;
        StringBuilder csv = new StringBuilder(BankProtocol.SETTLEMENT_CSV_HEADER).append('\n');
        for (SettlementLine line : store.settlementLines(day)) {
            csv.append(line.bankReference()).append(',')
                    .append(line.finalAnswer()).append(',')
                    .append(line.amountPaise()).append('\n');
        }
        byte[] file = csv.toString().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(BankProtocol.SETTLEMENT_SIGNATURE_HEADER, signer.sign(file))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"settlement-" + day + ".csv\"")
                .body(file);
    }

    @PutMapping("/faults/{reference}")
    ResponseEntity<Void> setBehavior(@PathVariable UUID reference, @RequestBody Behavior behavior) {
        if (behavior.mode() == null || behavior.delayMillis() < 0 || behavior.delayMillis() > 30_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A fault mode and a delay from 0 to 30000 ms are required");
        }
        if (behavior.mode() == Mode.CREDIT) {
            faults.remove(reference);
        } else {
            faults.put(reference, behavior);
        }
        return ResponseEntity.noContent().build();
    }

    enum Mode {
        CREDIT, DECLINE, DELAY_CREDIT, SILENT_BEFORE_CREDIT, DROP_REPLY_AFTER_CREDIT
    }

    record Behavior(Mode mode, long delayMillis) {}
}
