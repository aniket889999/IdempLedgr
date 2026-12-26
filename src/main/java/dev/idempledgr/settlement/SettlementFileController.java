package dev.idempledgr.settlement;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.idempledgr.Digests;
import dev.idempledgr.bank.BankProtocol;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.bank.BankProtocol.SettlementLine;
import dev.idempledgr.operator.Operators;
import dev.idempledgr.operator.Operators.Role;
import dev.idempledgr.settlement.SettlementImporter.Result;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class SettlementFileController {
    private static final Logger LOG = LoggerFactory.getLogger(SettlementFileController.class);
    private static final int MAX_FILE_BYTES = 1_048_576;

    private final SettlementImporter importer;
    private final Operators operators;
    private final BankSignature bankSignature;
    private final DeclineApprovals declines;

    SettlementFileController(SettlementImporter importer, Operators operators, BankSignature bankSignature,
                             DeclineApprovals declines) {
        this.importer = importer;
        this.operators = operators;
        this.bankSignature = bankSignature;
        this.declines = declines;
    }

    @PostMapping(value = "/settlement-files", consumes = "text/csv")
    ImportReport importFile(@RequestHeader(name = Operators.HEADER, required = false) String token,
                            @RequestHeader(name = BankProtocol.SETTLEMENT_SIGNATURE_HEADER, required = false) String signature,
                            HttpServletRequest request) throws IOException {
        String operator = operators.require(token, Role.UPLOAD);
        byte[] bytes = request.getInputStream().readNBytes(MAX_FILE_BYTES + 1);
        if (bytes.length > MAX_FILE_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Settlement CSV must be at most 1 MiB");
        }
        try {
            bankSignature.require(signature, bytes);
        } catch (ResponseStatusException refused) {
            LOG.warn("Refused a settlement file from operator {}: {}", operator, refused.getReason());
            throw refused;
        }
        List<NumberedLine> parsed = parse(bytes);
        UUID uploadId = importer.recordUpload(operator, Digests.sha256(bytes));

        List<RowResult> results = new ArrayList<>(parsed.size());
        int resolved = 0;
        int alreadyFinal = 0;
        int duplicates = 0;
        int awaitingApproval = 0;
        int rejected = 0;
        for (NumberedLine row : parsed) {
            Result result = importer.importLine(row.line(), uploadId);
            results.add(new RowResult(row.number(), row.line().bankReference(), result));
            switch (result) {
                case RESOLVED -> resolved++;
                case ALREADY_FINAL -> alreadyFinal++;
                case DUPLICATE -> duplicates++;
                case AWAITING_APPROVAL -> awaitingApproval++;
                default -> rejected++;
            }
        }
        return new ImportReport(parsed.size(), resolved, alreadyFinal, duplicates, awaitingApproval, rejected, results);
    }

    @PostMapping("/settlement-declines/{reference}/approval")
    DeclineApprovals.Decision approveDecline(@RequestHeader(name = Operators.HEADER, required = false) String token,
                                             @PathVariable UUID reference) {
        return declines.approve(reference, operators.require(token, Role.APPROVE));
    }

    private List<NumberedLine> parse(byte[] bytes) {
        String csv;
        try {
            csv = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalidEncoding) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Settlement CSV must be UTF-8");
        }
        List<String> lines = csv.lines().toList();
        if (lines.isEmpty() || !lines.getFirst().replaceFirst("^\uFEFF", "").equals(BankProtocol.SETTLEMENT_CSV_HEADER)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected header " + BankProtocol.SETTLEMENT_CSV_HEADER);
        }

        List<NumberedLine> parsed = new ArrayList<>();
        Map<UUID, SettlementLine> seen = new HashMap<>();
        for (int index = 1; index < lines.size(); index++) {
            if (lines.get(index).isBlank()) {
                continue;
            }
            int number = index + 1;
            SettlementLine line = parseLine(lines.get(index), number);
            SettlementLine previous = seen.putIfAbsent(line.bankReference(), line);
            if (previous != null && !previous.equals(line)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                        "Conflicting entries for the same bank reference at CSV line " + number);
            }
            parsed.add(new NumberedLine(number, line));
        }
        return parsed;
    }

    private SettlementLine parseLine(String csvLine, int number) {
        String[] fields = csvLine.split(",", -1);
        if (fields.length != 3) {
            throw invalidLine(number);
        }
        try {
            String referenceText = fields[0].strip();
            UUID reference = UUID.fromString(referenceText);
            Outcome answer = Outcome.valueOf(fields[1].strip());
            String amountText = fields[2].strip();
            long amount = Long.parseLong(amountText);
            if (!reference.toString().equalsIgnoreCase(referenceText) || answer == Outcome.NOT_FOUND
                    || amount <= 0 || !amountText.chars().allMatch(digit -> digit >= '0' && digit <= '9')) {
                throw invalidLine(number);
            }
            return new SettlementLine(reference, answer, amount);
        } catch (IllegalArgumentException invalidValue) {
            throw invalidLine(number);
        }
    }

    private ResponseStatusException invalidLine(int number) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "CSV line " + number + " needs a bank UUID, CREDITED or DECLINED, and positive whole paise");
    }

    record ImportReport(int rows, int resolved, int alreadyFinal, int duplicates, int awaitingApproval,
                        int rejected, List<RowResult> results) {}

    record RowResult(int line, UUID bankReference, Result result) {}

    private record NumberedLine(int number, SettlementLine line) {}
}
