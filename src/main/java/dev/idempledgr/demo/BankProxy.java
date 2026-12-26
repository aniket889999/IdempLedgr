package dev.idempledgr.demo;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** Controls the Toxiproxy link between the ledger and the simulated bank. */
@Component
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class BankProxy {
    private static final String LOST_REPLIES = "comparison-lost-replies";

    enum Link { ONLINE, REPLIES_LOST, OFFLINE }

    private final RestClient proxy;

    BankProxy(@Value("${idempledgr.demo.toxiproxy-url:http://127.0.0.1:8474}") String proxyUrl) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.proxy = RestClient.builder().baseUrl(proxyUrl).requestFactory(factory).build();
    }

    Link link() {
        JsonNode state = call(() -> proxy.get().uri("/proxies/bank").retrieve().body(JsonNode.class));
        if (state == null || !state.path("enabled").isBoolean()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The bank proxy returned no link state");
        }
        if (!state.path("enabled").booleanValue()) {
            return Link.OFFLINE;
        }
        return state.path("toxics").isEmpty() ? Link.ONLINE : Link.REPLIES_LOST;
    }

    void change(Link link) {
        if (link == Link.REPLIES_LOST) {
            loseReplies();
        } else {
            restoreReplies();
        }
        setEnabled(link != Link.OFFLINE);
    }

    private void setEnabled(boolean enabled) {
        call(() -> proxy.post().uri("/proxies/bank").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("enabled", enabled)).retrieve().toBodilessEntity());
    }

    /** Requests still reach the bank, but none of its replies come back. */
    void loseReplies() {
        restoreReplies();
        call(() -> proxy.post().uri("/proxies/bank/toxics").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", LOST_REPLIES, "type", "timeout", "stream", "downstream",
                        "attributes", Map.of("timeout", 0)))
                .retrieve().toBodilessEntity());
    }

    void restoreReplies() {
        call(() -> {
            try {
                return proxy.delete().uri("/proxies/bank/toxics/" + LOST_REPLIES).retrieve().toBodilessEntity();
            } catch (HttpClientErrorException.NotFound alreadyRestored) {
                return null;
            }
        });
    }

    private static <T> T call(Supplier<T> action) {
        try {
            return action.get();
        } catch (RestClientException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Start the demo bank proxy", unavailable);
        }
    }
}
