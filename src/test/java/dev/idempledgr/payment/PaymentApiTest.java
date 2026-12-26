package dev.idempledgr.payment;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import dev.idempledgr.client.TestClients;
import dev.idempledgr.outbox.DispatchBacklog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"idempledgr.outbox.enabled=false", "idempledgr.resolver.enabled=false",
                "idempledgr.operators.alice=operator-token", "idempledgr.roles.alice=CLIENTS",
                "idempledgr.operators.bob=reader-token", "idempledgr.roles.bob=REVIEW",
                "idempledgr.outbox.max-backlog=5000", "idempledgr.outbox.backlog-interval=1h"})
@Testcontainers
class PaymentApiTest {
    private static final int MAX_IN_FLIGHT_REQUESTS = 100;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @AfterAll
    static void closeHttpClient() {
        HTTP.close();
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private DispatchBacklog backlog;

    @Test
    void oneHundredConcurrentRetriesDebitOnceAndReturnOnePaymentId() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 100L);
        HttpRequest retry = paymentRequest(client, "same-payment", sender, "100");
        List<HttpRequest> requests = IntStream.range(0, 100).mapToObj(index -> retry).toList();

        List<HttpResponse<String>> responses = sendConcurrently(requests);

        assertThat(responses).allSatisfy(response -> assertThat(response.statusCode())
                .as(response.body()).isIn(200, 201));
        assertThat(responses.stream().filter(response -> response.statusCode() == 201).count()).isEqualTo(1);
        assertThat(responses.stream().map(this::body).map(payment -> payment.get("id").asText()).distinct())
                .hasSize(1);
        assertThat(balance(sender)).isZero();
        assertFootprint(client, 1);
    }

    @Test
    void oneThousandConcurrentPaymentsConserveMoneyAndNeverOverdraw() throws Exception {
        UUID client = UUID.randomUUID();
        long openingBalance = 1_003L;
        long amount = 20L;
        List<UUID> senders = IntStream.range(0, 10).mapToObj(index -> openAccount(client, openingBalance)).toList();
        List<HttpRequest> requests = IntStream.range(0, 1_000)
                .mapToObj(index -> paymentRequest(client, "race-" + index,
                        senders.get(index % senders.size()), Long.toString(amount)))
                .toList();

        List<HttpResponse<String>> responses = sendConcurrently(requests);

        assertThat(responses).allSatisfy(response -> {
            assertThat(response.statusCode()).as(response.body()).isIn(201, 422);
            if (response.statusCode() == 422) {
                assertThat(body(response).get("detail").asText()).isEqualTo("Insufficient funds");
            }
        });
        long accepted = responses.stream().filter(response -> response.statusCode() == 201).count();
        assertThat(accepted).isEqualTo(500);
        assertThat(senders).allSatisfy(sender -> assertThat(balance(sender)).isEqualTo(3L));
        assertFootprint(client, accepted);

        BigDecimal customerFunds = jdbc.sql("""
                SELECT SUM(balance_paise) FROM accounts WHERE id IN (:senders)
                """)
                .param("senders", senders).query(BigDecimal.class).single();
        BigDecimal moneyHeld = jdbc.sql("""
                SELECT SUM(e.delta_paise)
                FROM ledger_entries e
                JOIN payments p ON p.id = e.payment_id
                JOIN accounts a ON a.id = e.account_id
                WHERE p.client_id = :client AND a.kind = 'IN_TRANSIT'
                """)
                .param("client", client).query(BigDecimal.class).single();
        assertThat(moneyHeld).isEqualByComparingTo(BigDecimal.valueOf(accepted * amount));
        assertThat(customerFunds.add(moneyHeld))
                .isEqualByComparingTo(BigDecimal.valueOf(senders.size() * openingBalance));
    }

    @Test
    void sameKeyWithDifferentAmountReturns422WithoutMovingMoneyAgain() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 100L);
        HttpResponse<String> original = send(paymentRequest(client, "edit-amount", sender, "30"));
        assertThat(original.statusCode()).as(original.body()).isEqualTo(201);

        HttpResponse<String> changed = send(paymentRequest(client, "edit-amount", sender, "31"));

        assertThat(changed.statusCode()).isEqualTo(422);
        assertThat(body(changed).get("detail").asText()).contains("different request");
        assertThat(balance(sender)).isEqualTo(70L);
        assertFootprint(client, 1);
    }

    @Test
    void concurrentDifferentRequestsThatShareAKeyProduceOnlyOnePayment() throws Exception {
        UUID client = UUID.randomUUID();
        UUID firstSender = openAccount(client, 100L);
        UUID secondSender = openAccount(client, 100L);
        List<HttpResponse<String>> responses = sendConcurrently(List.of(
                paymentRequest(client, "racing-key", firstSender, "30"),
                paymentRequest(client, "racing-key", secondSender, "30")));

        assertThat(responses.stream().map(HttpResponse::statusCode)).containsExactlyInAnyOrder(201, 422);
        HttpResponse<String> conflict = responses.stream()
                .filter(response -> response.statusCode() == 422).findFirst().orElseThrow();
        assertThat(body(conflict).get("detail").asText()).contains("different request");
        assertThat(List.of(balance(firstSender), balance(secondSender))).containsExactlyInAnyOrder(70L, 100L);
        assertFootprint(client, 1);
    }

    @Test
    void anotherClientCanUseTheSameKeyButCannotReadTheFirstClientsPayment() throws Exception {
        UUID firstClient = UUID.randomUUID();
        UUID secondClient = UUID.randomUUID();
        UUID firstSender = openAccount(firstClient, 100L);
        UUID secondSender = openAccount(secondClient, 100L);
        HttpResponse<String> first = send(paymentRequest(firstClient, "key", firstSender, "20"));
        HttpResponse<String> second = send(paymentRequest(secondClient, "key", secondSender, "20"));
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        assertThat(body(first).get("id").asText()).isNotEqualTo(body(second).get("id").asText());

        String path = first.headers().firstValue("Location").orElseThrow();
        assertThat(send(getRequest(secondClient, path)).statusCode()).isEqualTo(404);
        HttpResponse<String> result = send(getRequest(firstClient, path));
        assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
        JsonNode details = body(result);
        JsonNode payment = details.get("payment");
        assertThat(payment.get("state").asText()).isEqualTo("PENDING");
        assertThat(payment.get("id").asText()).isEqualTo(body(first).get("id").asText());
        OffsetDateTime createdAt = OffsetDateTime.parse(payment.get("createdAt").asText());
        assertThat(OffsetDateTime.parse(payment.get("deadlineAt").asText())).isEqualTo(createdAt.plusHours(24));
        assertThat(details.get("history").size()).isEqualTo(1);
        assertThat(details.get("history").get(0).get("type").asText()).isEqualTo("HOLD");
    }

    @Test
    void aClientCannotDebitOrReadAnotherClientsAccount() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        UUID sender = openAccount(owner, 100L);

        HttpResponse<String> theft = send(paymentRequest(stranger, "theft", sender, "20"));

        assertThat(theft.statusCode()).as(theft.body()).isEqualTo(404);
        assertThat(balance(sender)).isEqualTo(100L);
        assertFootprint(stranger, 0);
        assertThat(send(getRequest(stranger, "/accounts/" + sender + "/entries")).statusCode()).isEqualTo(404);
        assertThat(send(getRequest(owner, "/accounts/" + sender + "/entries")).statusCode()).isEqualTo(200);
        assertThat(send(paymentRequest(owner, "theft", sender, "20")).statusCode()).isEqualTo(201);
    }

    @Test
    void reusingAKeyWithAnotherClientsAccountReturns404AndMovesNoMoney() throws Exception {
        UUID client = UUID.randomUUID();
        UUID otherClient = UUID.randomUUID();
        UUID ownSender = openAccount(client, 100L);
        UUID otherSender = openAccount(otherClient, 100L);
        HttpResponse<String> original = send(paymentRequest(client, "reused-key", ownSender, "20"));
        assertThat(original.statusCode()).as(original.body()).isEqualTo(201);

        HttpResponse<String> crossed = send(paymentRequest(client, "reused-key", otherSender, "20"));

        assertThat(crossed.statusCode()).as(crossed.body()).isEqualTo(404);
        assertThat(balance(ownSender)).isEqualTo(80L);
        assertThat(balance(otherSender)).isEqualTo(100L);
        assertFootprint(client, 1);
        assertFootprint(otherClient, 0);
        HttpResponse<String> replay = send(paymentRequest(client, "reused-key", ownSender, "20"));
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(body(replay).get("id").asText()).isEqualTo(body(original).get("id").asText());
    }

    @Test
    void missingWrongAndRevokedTokensAreRefusedAndMoveNoMoney() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 100L);
        for (String header : List.of("Bearer wrong", "Bearer ", client.toString())) {
            HttpResponse<String> refused = send(paymentWith(header, sender));
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(401);
            assertThat(refused.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        }
        HttpRequest noToken = HttpRequest.newBuilder(uri("/accounts/" + sender + "/entries")).GET().build();
        assertThat(send(noToken).statusCode()).isEqualTo(401);

        assertThat(send(tokenRequest(client, "wrong").POST(HttpRequest.BodyPublishers.noBody()).build()).statusCode())
                .isEqualTo(401);
        assertThat(send(tokenRequest(client, "reader-token").POST(HttpRequest.BodyPublishers.noBody()).build())
                .statusCode()).isEqualTo(403);
        HttpResponse<String> issued = send(tokenRequest(client, "operator-token")
                .POST(HttpRequest.BodyPublishers.noBody()).build());
        assertThat(issued.statusCode()).as(issued.body()).isEqualTo(201);
        String bearer = "Bearer " + body(issued).get("token").asText();
        assertThat(send(paymentWith(bearer, sender)).statusCode()).isEqualTo(201);
        assertThat(jdbc.sql("SELECT issued_by FROM client_tokens WHERE client_id = :id")
                .param("id", client).query(String.class).single()).isEqualTo("alice");

        assertThat(OffsetDateTime.parse(body(issued).get("expiresAt").asText()))
                .isBetween(OffsetDateTime.now().plusDays(89), OffsetDateTime.now().plusDays(91));
        expireTokens(client, "CURRENT_TIMESTAMP - INTERVAL '1 second'");
        assertThat(send(paymentWith(bearer, sender)).statusCode()).isEqualTo(401);
        expireTokens(client, "CURRENT_TIMESTAMP + INTERVAL '1 day'");
        assertThat(send(paymentWith(bearer, sender)).statusCode()).isEqualTo(200);

        assertThat(send(tokenRequest(client, "operator-token").DELETE().build()).statusCode()).isEqualTo(204);
        assertThat(send(paymentWith(bearer, sender)).statusCode()).isEqualTo(401);
        assertThat(balance(sender)).isEqualTo(80L);
        assertFootprint(client, 1);
    }

    @Test
    void aFullQueueRefusesNewPaymentsButStillAnswersRetries() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 100L);
        HttpResponse<String> accepted = send(paymentRequest(client, "before", sender, "20"));
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);
        DispatchBacklog fullAtOne = new DispatchBacklog(jdbc, 1);
        fullAtOne.measure();
        assertThat(fullAtOne.isFull()).isTrue();
        backlogFull(true);
        try {
            HttpResponse<String> refused = send(paymentRequest(client, "during", sender, "20"));
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(503);
            assertThat(refused.headers().firstValue("Retry-After")).hasValue("5");
            assertThat(send(paymentRequest(client, "before", sender, "20")).statusCode()).isEqualTo(200);
            assertThat(balance(sender)).isEqualTo(80L);
            assertFootprint(client, 1);
        } finally {
            backlogFull(false);
        }
        assertThat(send(paymentRequest(client, "during", sender, "20")).statusCode()).isEqualTo(201);
        assertThat(balance(sender)).isEqualTo(60L);
    }

    private void backlogFull(boolean full) {
        ReflectionTestUtils.setField(backlog, "full", full);
    }

    private void expireTokens(UUID client, String when) {
        jdbc.sql("UPDATE client_tokens SET expires_at = " + when + " WHERE client_id = :id").param("id", client).update();
    }

    private HttpRequest paymentWith(String authorization, UUID sender) {
        return HttpRequest.newBuilder(uri("/payments")).header("Authorization", authorization)
                .header("Idempotency-Key", "token-test").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(paymentJson(sender, "20"))).build();
    }

    private HttpRequest.Builder tokenRequest(UUID client, String operatorToken) {
        return HttpRequest.newBuilder(uri("/clients/" + client + "/tokens")).header("X-Operator-Token", operatorToken);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    @Test
    void rejectedRequestCreatesNoPaymentAndLeavesTheKeyAvailable() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 10L);
        HttpResponse<String> rejected = send(paymentRequest(client, "insufficient", sender, "11"));

        assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(422);
        assertThat(balance(sender)).isEqualTo(10L);
        assertFootprint(client, 0);

        assertThat(send(paymentRequest(client, "insufficient", sender, "10")).statusCode()).isEqualTo(201);
        assertThat(balance(sender)).isZero();
        assertFootprint(client, 1);
    }

    @Test
    void aValidWholeAmountAboveAnIntegerFitsInTheApiAndLedger() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 5_000_000_100L);
        HttpResponse<String> response = send(paymentRequest(client, "bigint", sender, "2500000000"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(body(response).get("amountPaise").asLong()).isEqualTo(2_500_000_000L);
        assertThat(balance(sender)).isEqualTo(2_500_000_100L);
        assertFootprint(client, 1);
    }

    @Test
    void missingIdempotencyKeyIsRejectedBeforeMoneyMoves() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 100L);
        HttpRequest request = request(client, "/payments")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(paymentJson(sender, "20")))
                .build();

        assertThat(send(request).statusCode()).isEqualTo(400);
        assertThat(balance(sender)).isEqualTo(100L);
        assertFootprint(client, 0);
    }

    @Test
    void duplicateAmountFieldIsRejectedBeforeMoneyMoves() throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 100L);
        String payload = """
                {"senderAccountId":"%s","recipientReference":"demo-receiver","amountPaise":20,"amountPaise":30}
                """.formatted(sender);
        HttpRequest request = request(client, "/payments")
                .header("Idempotency-Key", "duplicate-amount")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        assertThat(send(request).statusCode()).isEqualTo(400);
        assertThat(balance(sender)).isEqualTo(100L);
        assertFootprint(client, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "1.0", "\"20\"", "0", "-1", "9223372036854775808", "null"})
    void invalidAmountIsRejectedBeforeMoneyMoves(String amount) throws Exception {
        UUID client = UUID.randomUUID();
        UUID sender = openAccount(client, 100L);
        HttpResponse<String> response = send(paymentRequest(client, "invalid-amount", sender, amount));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(balance(sender)).isEqualTo(100L);
        assertFootprint(client, 0);
    }

    private List<HttpResponse<String>> sendConcurrently(List<HttpRequest> requests) throws Exception {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch start = new CountDownLatch(1);
        // Limit the socket burst while keeping payment requests in flight concurrently.
        Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT_REQUESTS);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>(requests.size());
            for (HttpRequest request : requests) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    inFlight.acquire();
                    try {
                        return send(request);
                    } finally {
                        inFlight.release();
                    }
                }));
            }
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            List<HttpResponse<String>> responses = new ArrayList<>(requests.size());
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            }
            return responses;
        }
    }

    private HttpRequest paymentRequest(UUID client, String key, UUID sender, String amountLiteral) {
        return request(client, "/payments")
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(paymentJson(sender, amountLiteral)))
                .build();
    }

    private static String paymentJson(UUID sender, String amountLiteral) {
        return """
                {"senderAccountId":"%s","recipientReference":"demo-receiver","amountPaise":%s}
                """.formatted(sender, amountLiteral);
    }

    private HttpRequest getRequest(UUID client, String path) {
        return request(client, path).GET().build();
    }

    private HttpRequest.Builder request(UUID client, String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", TestClients.authorization(jdbc, client));
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode body(HttpResponse<String> response) {
        return json.readTree(response.body());
    }

    private UUID openAccount(UUID client, long balance) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO accounts (id, kind, balance_paise, owner_client_id) VALUES (:id, 'CUSTOMER', :balance, :client)")
                .param("id", id).param("balance", balance).param("client", client).update();
        return id;
    }

    private long balance(UUID sender) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :id")
                .param("id", sender).query(Long.class).single();
    }

    private void assertFootprint(UUID client, long expectedPayments) {
        assertThat(jdbc.sql("SELECT COUNT(*) FROM payments WHERE client_id = :client")
                .param("client", client).query(Long.class).single()).isEqualTo(expectedPayments);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM ledger_entries e JOIN payments p ON p.id = e.payment_id
                WHERE p.client_id = :client
                """)
                .param("client", client).query(Long.class).single()).isEqualTo(2 * expectedPayments);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM outbox o JOIN payments p ON p.id = o.payment_id
                WHERE p.client_id = :client
                """)
                .param("client", client).query(Long.class).single()).isEqualTo(expectedPayments);
    }
}
