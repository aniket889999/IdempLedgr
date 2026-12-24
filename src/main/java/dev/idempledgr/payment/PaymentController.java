package dev.idempledgr.payment;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import dev.idempledgr.payment.PaymentService.Draft;
import dev.idempledgr.payment.PaymentService.Payment;
import dev.idempledgr.payment.PaymentService.PaymentDetails;
import dev.idempledgr.payment.PaymentService.Submission;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/payments")
public class PaymentController {
    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping
    ResponseEntity<Payment> submit(
            @RequestHeader("X-Client-Id") UUID clientId,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody PaymentBody body) {
        if (key.isBlank() || key.length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key must be 1 to 128 characters");
        }

        Submission submission = payments.submit(clientId, key, body.toDraft());
        Payment payment = submission.payment();
        URI location = URI.create("/payments/" + payment.id());
        HttpStatus status = submission.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).location(location).body(payment);
    }

    @GetMapping("/{paymentId}")
    PaymentDetails get(
            @RequestHeader("X-Client-Id") UUID clientId,
            @PathVariable UUID paymentId) {
        return payments.get(clientId, paymentId);
    }

    record PaymentBody(UUID senderAccountId, JsonNode recipientReference, JsonNode amountPaise) {
        Draft toDraft() {
            if (senderAccountId == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "senderAccountId is required");
            }
            if (recipientReference == null || !recipientReference.isTextual()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "recipientReference must be a string");
            }
            String reference = recipientReference.asText();
            if (reference.isBlank() || reference.length() > 200 || reference.indexOf(0) >= 0
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(reference)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "recipientReference must be 1 to 200 characters");
            }
            if (amountPaise == null || !amountPaise.isIntegralNumber() || !amountPaise.canConvertToLong()
                    || amountPaise.asLong() <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "amountPaise must be a positive whole number");
            }
            return new Draft(senderAccountId, reference, amountPaise.asLong());
        }
    }
}
