package dev.idempledgr.demo;

import java.net.http.HttpClient;
import java.time.Duration;

import dev.idempledgr.bank.BankProtocol;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

/** Downloads the bank's signed settlement file directly, so it still works while the live link is broken. */
@Component
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class BankFilePortal {
    private final RestClient bank;

    BankFilePortal(@Value("${idempledgr.demo.bank-url:http://127.0.0.1:8081}") String bankUrl) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.bank = RestClient.builder().baseUrl(bankUrl).requestFactory(factory).build();
    }

    BankFile today() {
        try {
            ResponseEntity<String> file = bank.get().uri("/settlement-file").retrieve().toEntity(String.class);
            return new BankFile(file.getBody(), file.getHeaders().getFirst(BankProtocol.SETTLEMENT_SIGNATURE_HEADER));
        } catch (RestClientException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The bank's file service is not available", unavailable);
        }
    }

    record BankFile(String csv, String signature) {}
}
