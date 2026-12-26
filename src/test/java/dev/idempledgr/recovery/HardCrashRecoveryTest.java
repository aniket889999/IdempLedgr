package dev.idempledgr.recovery;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import dev.idempledgr.IdempLedgrApplication;
import dev.idempledgr.client.TestClients;
import dev.idempledgrbank.BankSimulatorApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@Testcontainers
class HardCrashRecoveryTest {
    private static final int ACKNOWLEDGED = 12;
    private static final int BLOCKED = 6;
    private static final long OPENING_BALANCE = 10_000L;
    private static final long AMOUNT = 25L;
    private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(35);
    private static final Pattern STARTED_PORT = Pattern.compile("Tomcat started on port (\\d+)");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @TempDir
    Path logs;

    private ConfigurableApplicationContext bank;
    private DriverManagerDataSource dataSource;
    private JdbcClient jdbc;
    private URI bankUri;
    private ObjectMapper json;

    @BeforeEach
    void startBank() {
        dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = JdbcClient.create(dataSource);
        SpringApplication application = new SpringApplication(BankSimulatorApplication.class);
        application.setRegisterShutdownHook(false);
        bank = application.run("--server.port=0", "--spring.main.banner-mode=off",
                "--logging.level.root=WARN", "--server.shutdown=immediate",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword());
        bankUri = localUri(bank.getEnvironment().getRequiredProperty("local.server.port"));
        json = bank.getBean(ObjectMapper.class);
    }

    @AfterEach
    void stopBank() {
        if (bank != null) {
            bank.close();
        }
    }

    @AfterAll
    static void closeHttpClient() {
        HTTP.shutdownNow();
    }

    @Test
    void killsLedgerDuringPaymentBurstAndRecoversEveryAcknowledgedPayment() throws Exception {
        UUID client = UUID.randomUUID();
        List<AcceptedPayment> accepted;
        long openingTotal;
        long crashPid;
        try (LedgerProcess ledger = startLedger("burst", false)) {
            UUID availableSender = openAccount(client);
            UUID blockedSender = openAccount(client);
            openingTotal = assertHealthyTotal(ledger);

            try (Connection gate = dataSource.getConnection()) {
                gate.setAutoCommit(false);
                int gatePid = lockAccount(gate, blockedSender);
                var blocked = burst(ledger, client, blockedSender, BLOCKED);
                var submitting = burst(ledger, client, availableSender, ACKNOWLEDGED);
                CompletableFuture.allOf(submitting.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
                accepted = submitting.stream().map(CompletableFuture::join).toList();
                assertThat(accepted).extracting(AcceptedPayment::id).doesNotHaveDuplicates();
                await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
                    assertThat(blocked).allSatisfy(response -> assertThat(response.isDone()).isFalse());
                    assertThat(jdbc.sql("SELECT COUNT(*) FROM pg_stat_activity WHERE :pid = ANY(pg_blocking_pids(pid))")
                            .param("pid", gatePid).query(Long.class).single()).isPositive();
                });
                crashPid = ledger.process().pid();
                assertThat(ledger.process().isAlive()).isTrue();
                ledger.kill();
                assertThat(ledger.process().isAlive()).isFalse();
                for (var response : blocked) {
                    assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(IOException.class)
                            .satisfies(failure -> assertThat(failure.getCause()).isNotInstanceOf(HttpTimeoutException.class));
                }
                gate.rollback();
            }
            assertThat(jdbc.sql("SELECT COUNT(*) FROM payments WHERE client_id = :client AND state = 'PENDING'")
                    .param("client", client).query(Long.class).single()).isEqualTo(ACKNOWLEDGED);
        }

        try (LedgerProcess recovered = startLedger("burst-recovered", true)) {
            awaitRecovery(accepted);
            assertThat(assertHealthyTotal(recovered)).isEqualTo(openingTotal);
        }
        System.out.printf("Hard crash during burst: PID %d died, %d returned HTTP 201, %d interrupted, "
                        + "%d recovered to PAID, total %d paise.%n",
                crashPid, accepted.size(), BLOCKED, accepted.size(), openingTotal);
    }

    @Test
    void killsLedgerAfterBankCreditBeforeReplyAndRecoversWithoutSecondCredit() throws Exception {
        UUID client = UUID.randomUUID();
        AcceptedPayment payment;
        long openingTotal;
        try (LedgerProcess seed = startLedger("lost-reply-seed", false)) {
            UUID sender = openAccount(client);
            openingTotal = assertHealthyTotal(seed);
            payment = submit(seed, client, sender).get(10, TimeUnit.SECONDS);
        }
        setBankFault(payment.id(), "DROP_REPLY_AFTER_CREDIT", 25_000);
        OffsetDateTime bankRecordedAt;
        long crashPid;
        try (LedgerProcess dispatching = startLedger("lost-reply-dispatching", true)) {
            await().atMost(Duration.ofSeconds(7)).untilAsserted(() -> assertSingleBankCredit(List.of(payment)));
            bankRecordedAt = creditTime(payment.id());
            assertAwaitingBankReply(payment.id());
            crashPid = dispatching.process().pid();
            assertThat(dispatching.process().isAlive()).isTrue();
            dispatching.kill();
            assertThat(dispatching.process().isAlive()).isFalse();
            assertAwaitingBankReply(payment.id());
        }

        setBankFault(payment.id(), "CREDIT", 0);
        try (LedgerProcess recovered = startLedger("lost-reply-recovered", true)) {
            awaitRecovery(List.of(payment));
            assertThat(creditTime(payment.id())).isEqualTo(bankRecordedAt);
            assertThat(assertHealthyTotal(recovered)).isEqualTo(openingTotal);
        }
        System.out.printf("Hard crash after bank credit: PID %d died while %s was PENDING, "
                        + "no reply saved, recovered to PAID with one bank credit, total %d paise.%n",
                crashPid, payment.id(), openingTotal);
    }

    private UUID openAccount(UUID owner) {
        UUID id = UUID.randomUUID();
        boolean hasOwnerColumn = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'accounts' AND column_name = 'owner_client_id')
                """).query(Boolean.class).single();
        String sql = hasOwnerColumn
                ? "INSERT INTO accounts (id, kind, balance_paise, owner_client_id) VALUES (:id, 'CUSTOMER', :balance, :owner)"
                : "INSERT INTO accounts (id, kind, balance_paise) VALUES (:id, 'CUSTOMER', :balance)";
        var insert = jdbc.sql(sql).param("id", id).param("balance", OPENING_BALANCE);
        if (hasOwnerColumn) {
            insert.param("owner", owner);
        }
        insert.update();
        return id;
    }

    private static int lockAccount(Connection gate, UUID sender) throws Exception {
        // This locks the balance while still allowing the payment foreign key to take a key-share lock.
        try (var statement = gate.prepareStatement("SELECT pg_backend_pid() FROM accounts WHERE id = ? FOR NO KEY UPDATE")) {
            statement.setObject(1, sender);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getInt(1);
            }
        }
    }

    private List<CompletableFuture<AcceptedPayment>> burst(LedgerProcess ledger, UUID client, UUID sender, int count) {
        return IntStream.range(0, count).mapToObj(index -> submit(ledger, client, sender)).toList();
    }

    private CompletableFuture<AcceptedPayment> submit(LedgerProcess ledger, UUID client, UUID sender) {
        String key = UUID.randomUUID().toString();
        String recipient = "crash-test-" + key;
        HttpRequest request = request(ledger.uri(), "/payments")
                .header("Authorization", TestClients.authorization(jdbc, client)).header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"senderAccountId":"%s","recipientReference":"%s","amountPaise":%d}
                        """.formatted(sender, recipient, AMOUNT))).build();
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
            return new AcceptedPayment(UUID.fromString(json.readTree(response.body()).path("id").asText()), recipient);
        });
    }

    private void setBankFault(UUID id, String mode, int delayMillis) throws Exception {
        var response = HTTP.send(request(bankUri, "/faults/" + id)
                .PUT(HttpRequest.BodyPublishers.ofString("""
                        {"mode":"%s","delayMillis":%d}
                        """.formatted(mode, delayMillis))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
    }

    private long assertHealthyTotal(LedgerProcess ledger) throws Exception {
        var response = HTTP.send(request(ledger.uri(), "/invariants").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode totals = json.readTree(response.body());
        assertThat(totals.path("healthy").asBoolean()).as(response.body()).isTrue();
        return Long.parseLong(totals.path("totalPaise").asText());
    }

    private void assertAwaitingBankReply(UUID id) {
        assertThat(jdbc.sql("""
                SELECT p.state = 'PENDING' AND o.claim_token IS NOT NULL AND o.sent_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM bank_replies r WHERE r.bank_reference = p.id)
                FROM payments p JOIN outbox o ON o.payment_id = p.id WHERE p.id = :id
                """).param("id", id).query(Boolean.class).single()).isTrue();
    }

    private void awaitRecovery(List<AcceptedPayment> accepted) {
        var ids = accepted.stream().map(AcceptedPayment::id).toList();
        await().atMost(RECOVERY_TIMEOUT).untilAsserted(() -> {
            assertThat(jdbc.sql("""
                    SELECT p.id, p.state, p.final_bank_answer,
                        COUNT(*) FILTER (WHERE e.posting_type = 'HOLD') AS holds,
                        COUNT(*) FILTER (WHERE e.posting_type = 'SETTLE') AS settles,
                        COUNT(*) FILTER (WHERE e.posting_type = 'REFUND') AS refunds
                    FROM payments p JOIN ledger_entries e ON e.payment_id = p.id
                    WHERE p.id IN (:ids) GROUP BY p.id
                    """).param("ids", ids).query((row, index) -> new LedgerPosting(row.getObject("id", UUID.class),
                    row.getString("state"), row.getString("final_bank_answer"),
                    row.getInt("holds"), row.getInt("settles"), row.getInt("refunds"))).list())
                    .containsExactlyInAnyOrderElementsOf(ids.stream()
                            .map(id -> new LedgerPosting(id, "PAID", "CREDITED", 2, 2, 0)).toList());
            assertSingleBankCredit(accepted);
        });
    }

    private void assertSingleBankCredit(List<AcceptedPayment> accepted) {
        var recipients = accepted.stream().map(AcceptedPayment::recipient).toList();
        assertThat(jdbc.sql("""
                SELECT bank_reference, recipient_reference, amount_paise, outcome
                FROM bank_simulator.credit_results WHERE recipient_reference IN (:recipients)
                """).param("recipients", recipients).query((row, index) -> new BankCredit(
                row.getObject("bank_reference", UUID.class), row.getString("recipient_reference"),
                row.getLong("amount_paise"), row.getString("outcome"))).list())
                .containsExactlyInAnyOrderElementsOf(accepted.stream()
                        .map(payment -> new BankCredit(payment.id(), payment.recipient(), AMOUNT, "CREDITED")).toList());
    }

    private OffsetDateTime creditTime(UUID id) {
        return jdbc.sql("SELECT recorded_at FROM bank_simulator.credit_results WHERE bank_reference = :id")
                .param("id", id).query(OffsetDateTime.class).single();
    }

    private LedgerProcess startLedger(String name, boolean dispatch) throws Exception {
        Path log = logs.resolve(name + ".log");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder command = new ProcessBuilder(java, "-cp", classpath, IdempLedgrApplication.class.getName(),
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--spring.datasource.hikari.maximum-pool-size=16", "--idempledgr.outbox.enabled=" + dispatch,
                "--idempledgr.outbox.lease=15s", "--idempledgr.bank.timeout=12s",
                "--idempledgr.bank.base-url=" + bankUri);
        command.environment().put("SPRING_DATASOURCE_URL", POSTGRES.getJdbcUrl());
        command.environment().put("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername());
        command.environment().put("SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword());
        Process process = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            return await().atMost(Duration.ofSeconds(30)).failFast("Ledger process exited", () -> !process.isAlive())
                    .until(() -> {
                        var started = STARTED_PORT.matcher(Files.readString(log));
                        return started.find() ? new LedgerProcess(process, localUri(started.group(1))) : null;
                    }, ledger -> ledger != null);
        } catch (RuntimeException | AssertionError failure) {
            try (var ledger = new LedgerProcess(process, null)) {
                throw new AssertionError("Ledger startup failed. Output:\n" + Files.readString(log), failure);
            }
        }
    }

    private static HttpRequest.Builder request(URI base, String path) {
        return HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
    }

    private static URI localUri(String port) {
        return URI.create("http://127.0.0.1:" + port);
    }

    private record AcceptedPayment(UUID id, String recipient) {}

    private record LedgerPosting(UUID id, String state, String answer, int holds, int settles, int refunds) {}

    private record BankCredit(UUID id, String recipient, long amount, String outcome) {}

    private record LedgerProcess(Process process, URI uri) implements AutoCloseable {
        void kill() throws InterruptedException {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).as("Ledger PID %d stopped", process.pid()).isTrue();
        }

        @Override
        public void close() throws InterruptedException {
            if (process.isAlive()) {
                kill();
            }
        }
    }
}
