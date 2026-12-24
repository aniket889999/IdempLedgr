package dev.idempledgr.demo;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/demo")
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
class DemoController {
    private final DemoData data;
    private final RestClient proxy;

    DemoController(DemoData data, @Value("${idempledgr.demo.toxiproxy-url:http://127.0.0.1:8474}") String proxyUrl) {
        this.data = data;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.proxy = RestClient.builder().baseUrl(proxyUrl).requestFactory(factory).build();
    }

    @GetMapping("/state")
    DemoData.State state() {
        return data.state();
    }

    @GetMapping("/bank-link")
    BankLink bankLink() {
        return readLink(() -> proxy.get().uri("/proxies/bank").retrieve().body(JsonNode.class));
    }

    @PutMapping("/bank-link")
    BankLink changeBankLink(@RequestBody BankLink link) {
        if (link.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Set enabled to true or false");
        }
        return readLink(() -> proxy.post().uri("/proxies/bank").contentType(MediaType.APPLICATION_JSON)
                .body(link).retrieve().body(JsonNode.class));
    }

    private BankLink readLink(Supplier<JsonNode> action) {
        try {
            JsonNode response = action.get();
            if (response != null && response.path("enabled").isBoolean()) {
                return new BankLink(response.path("enabled").booleanValue());
            }
        } catch (RestClientException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Start the demo bank proxy", unavailable);
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The bank proxy returned no link state");
    }

    record BankLink(Boolean enabled) {}
}
