package dev.idempledgr.demo;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import dev.idempledgr.client.Clients;
import dev.idempledgr.ledger.LedgerDiagnostics;
import dev.idempledgr.ledger.LedgerDiagnostics.Snapshot;
import dev.idempledgr.review.ReviewQueue;
import dev.idempledgr.review.ReviewQueue.Review;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name = "idempledgr.demo.enabled", havingValue = "true")
public class DemoData implements ApplicationRunner {
    private static final long DEMO_OPENING_BALANCE = 1_000_000L;
    private static final UUID DEMO_CLIENT = new UUID(0L, 0x701L);
    private static final List<UUID> DEMO_IDS = IntStream.rangeClosed(1, 10)
            .mapToObj(number -> new UUID(0L, 100L + number)).toList();

    private final JdbcClient jdbc;
    private final LedgerDiagnostics diagnostics;
    private final ReviewQueue review;
    private final Clients clients;
    private final String clientToken;

    public DemoData(JdbcClient jdbc, LedgerDiagnostics diagnostics, ReviewQueue review, Clients clients,
                    @Value("${idempledgr.demo.client-token:idempledgr-local-client}") String clientToken) {
        this.jdbc = jdbc;
        this.diagnostics = diagnostics;
        this.review = review;
        this.clients = clients;
        this.clientToken = clientToken;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        clients.register(DEMO_CLIENT, clientToken, "demo setup");
        for (UUID id : DEMO_IDS) {
            jdbc.sql("""
                    INSERT INTO accounts (id, kind, balance_paise, owner_client_id)
                    VALUES (:id, 'CUSTOMER', :amount, :client)
                    ON CONFLICT (id) DO UPDATE SET owner_client_id = EXCLUDED.owner_client_id
                    """)
                    .param("id", id).param("amount", DEMO_OPENING_BALANCE)
                    .param("client", DEMO_CLIENT).update();
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public State state() {
        List<Account> accounts = jdbc.sql("""
                SELECT id, balance_paise FROM accounts WHERE id IN (:ids) ORDER BY id
                """)
                .param("ids", DEMO_IDS)
                .query((row, index) -> new Account(row.getObject("id", UUID.class), "Sender " + (index + 1),
                        row.getString("balance_paise")))
                .list();

        List<Payment> payments = jdbc.sql("""
                SELECT id, sender_account_id, amount_paise, state, deadline_at
                FROM payments WHERE sender_account_id IN (:ids)
                ORDER BY created_at DESC, id DESC LIMIT 12
                """)
                .param("ids", DEMO_IDS)
                .query((row, index) -> new Payment(row.getObject("id", UUID.class),
                        row.getObject("sender_account_id", UUID.class), row.getString("amount_paise"),
                        row.getString("state"), row.getObject("deadline_at", OffsetDateTime.class)))
                .list();
        return new State(clientToken, accounts, payments, diagnostics.snapshot(), diagnostics.unknownPayments(),
                diagnostics.oldestUnknownSeconds(), diagnostics.reviewRequiredPayments(), review.read());
    }

    record Account(UUID id, String label, String balancePaise) {}

    record Payment(UUID id, UUID senderAccountId, String amountPaise, String state, OffsetDateTime deadlineAt) {}

    /** The page needs the demo client's token. Demo mode is for synthetic money on localhost only. */
    record State(String clientToken, List<Account> accounts, List<Payment> payments, Snapshot ledger, long unknownPayments,
                 long oldestUnknownSeconds, long reviewRequiredPayments, Review review) {}
}
