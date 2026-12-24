package dev.idempledgr.bank;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.idempledgr.bank.BankProtocol.Credit;
import dev.idempledgr.bank.BankProtocol.Outcome;
import dev.idempledgr.bank.BankProtocol.Reply;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class BankClient {
    private final URI creditEndpoint;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper json;

    public BankClient(
            @Value("${idempledgr.bank.base-url:http://127.0.0.1:8081}") URI baseUrl,
            @Value("${idempledgr.bank.timeout:2s}") Duration timeout,
            ObjectMapper json) {
        this.creditEndpoint = baseUrl.resolve("/credits");
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
        this.json = json;
    }

    public Attempt sendCredit(Credit credit) throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(creditEndpoint)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(credit)))
                .build();
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> response;
        try {
            response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException noReply) {
            pending.cancel(true);
            return new Attempt(null, null);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            throw interrupted;
        }

        String raw = response.body();
        if (response.statusCode() >= 200 && response.statusCode() < 300 && !raw.isBlank()) {
            try {
                Reply reply = json.readValue(raw, Reply.class);
                if (reply != null && credit.bankReference().equals(reply.bankReference())) {
                    return new Attempt(reply.outcome(), raw);
                }
            } catch (JacksonException invalidReply) {
                return new Attempt(null, raw);
            }
        }
        return new Attempt(null, raw);
    }

    @PreDestroy
    public void close() {
        http.shutdownNow();
    }

    public record Attempt(Outcome outcome, String rawReply) {}
}
