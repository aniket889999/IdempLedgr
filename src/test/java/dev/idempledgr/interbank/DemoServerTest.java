package dev.idempledgr.interbank;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** Presses the buttons of the real "Break a payment" server. Skipping a day saves waiting in real time. */
class DemoServerTest {
    @TempDir static Path directory;
    private static final HttpClient client = HttpClient.newHttpClient();
    private static final ObjectMapper json = new ObjectMapper();
    private static Process server;
    private static String address;

    @BeforeAll static void start() throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        address = "http://localhost:" + port;
        server = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + directory, "-cp", "target/classes", DemoServer.class.getName(), Integer.toString(port))
                .redirectErrorStream(true).redirectOutput(directory.resolve("server.log").toFile()).start();
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (true) {
            try {
                send("GET", "/api/state");
                return;
            } catch (IOException notReady) {
                assertThat(server.isAlive() && System.nanoTime() < deadline).as("demo server starts").isTrue();
                Thread.sleep(100);
            }
        }
    }

    @AfterAll static void stop() throws InterruptedException {
        server.destroyForcibly().waitFor();
    }

    @BeforeEach void startOver() throws Exception {
        act("unsafe&on=false");
        act("reset");
    }

    @Test void thePageLoads() throws Exception {
        HttpResponse<String> page = send("GET", "/");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("IdempLedgr", "Skip 1 day");
    }

    @ParameterizedTest
    @CsvSource({"normal,SUCCESS", "reply-lost,SUCCESS", "twice,SUCCESS", "crash,SUCCESS", "late,REFUNDED"})
    void everyButtonEndsWithTheMoneyInOnePlace(String scenario, String expected) throws Exception {
        act("pay&scenario=" + scenario + "&rupees=500&kind=TRANSFER");
        JsonNode state = act("day");

        assertThat(state.get("payments").size()).isEqualTo(1);
        assertThat(state.get("payments").get(0).get("state").asText()).isEqualTo(expected);
        long moved = expected.equals("SUCCESS") ? 500_00 : 0;
        assertThat(balance(state, "asha")).isEqualTo(10_000_00 - moved);
        assertThat(balance(state, "ravi")).isEqualTo(2_000_00 + moved);
        assertThat(state.get("audit").get("problems").size()).isZero();
        assertThat(state.get("audit").get("inTransit").asLong()).isZero();
    }

    @Test void unsafeModePaysTwiceAndTheAuditReportsIt() throws Exception {
        act("unsafe&on=true");
        act("pay&scenario=late&rupees=500&kind=TRANSFER");
        JsonNode state = act("day");

        assertThat(balance(state, "asha")).isEqualTo(10_000_00);
        assertThat(balance(state, "ravi")).isEqualTo(2_500_00);
        assertThat(state.get("audit").get("created").asLong()).isEqualTo(500_00);
        assertThat(state.get("audit").get("problems").size()).isPositive();
    }

    @Test void aLongOutageHoldsTheMoneyThenRefundsItWithCompensation() throws Exception {
        act("cut&node=BetaBank");
        act("pay&scenario=normal&rupees=500&kind=TRANSFER");
        act("day");
        act("day");
        JsonNode silent = act("day");
        assertThat(silent.get("payments").get(0).get("state").asText()).isEqualTo("CREDIT_UNKNOWN");
        assertThat(silent.get("audit").get("inTransit").asLong()).isEqualTo(500_00);
        assertThat(balance(silent, "asha")).isEqualTo(9_500_00);

        act("reconnect&node=BetaBank");
        JsonNode state = act("day");
        JsonNode payment = state.get("payments").get(0);
        assertThat(payment.get("state").asText()).isEqualTo("REFUNDED");
        // Two days late, or three if the refund crossed midnight.
        long compensation = payment.get("compensation").asLong();
        assertThat(compensation).isIn(200_00L, 300_00L);
        assertThat(balance(state, "asha")).isEqualTo(10_000_00 + compensation);
        assertThat(state.get("audit").get("problems").size()).isZero();
    }

    private static long balance(JsonNode state, String account) {
        return StreamSupport.stream(state.get("nodes").spliterator(), false).map(node -> node.get("accounts").get(account))
                .filter(value -> value != null).findFirst().orElseThrow().asLong();
    }

    private static JsonNode act(String action) throws Exception {
        HttpResponse<String> response = send("POST", "/api/do?action=" + action);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private static HttpResponse<String> send(String method, String path) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(address + path)).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }
}
