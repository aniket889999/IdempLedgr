package dev.idempledgr.interbank;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static dev.idempledgr.interbank.FinalityOutbox.Submission.*;

class FinalityOutboxTest {
    @TempDir Path directory;
    private final byte[] fixtureKey = new byte[32];

    @Test void aPaymentFinishesWhileTheChainIsDownAndTheOutboxCatchesUp() {
        var outbox = new FinalityOutbox(Journal.inMemory(), fixtureKey);
        World world = world(outbox, inMemoryJournals());
        var chain = new FakeChain();
        chain.up = false;
        pay(world, "a");

        assertThat(outbox.drain(chain)).isEqualTo(new FinalityOutbox.Drain(0, 1, 0));
        assertThat(world.beta.balance("payee")).isEqualTo(25);
        assertThat(world.audit().problems()).isEmpty();

        chain.up = true;
        assertThat(outbox.drain(chain)).isEqualTo(new FinalityOutbox.Drain(1, 0, 0));
        assertThat(chain.records.values()).singleElement().satisfies(record -> {
            assertThat(record.id()).isEqualTo(outbox.run() + ":P1");
            assertThat(record.result()).isEqualTo("SUCCESS");
            assertThat(record.evidenceHash()).matches("[0-9a-f]{64}");
        });
    }

    @Test void aLostChainAcknowledgementAndRepeatedFinalAnnouncementDoNotCreateASecondRecord() {
        var outbox = new FinalityOutbox(Journal.inMemory(), fixtureKey);
        World world = world(outbox, inMemoryJournals());
        var chain = new FakeChain();
        pay(world, "a");
        var first = outbox.drain(record -> {
            assertThat(chain.recordFinal(record)).isEqualTo(RECORDED);
            return UNAVAILABLE;
        });
        assertThat(first.pending()).isEqualTo(1);

        world.sw.crash();
        world.sw.restart();
        assertThat(outbox.drain(chain)).isEqualTo(new FinalityOutbox.Drain(1, 0, 0));
        assertThat(chain.records).hasSize(1);
        assertThat(world.beta.balance("payee")).isEqualTo(25);
    }

    @Test void aConflictingChainResultIsRetainedForReviewAndMovesNoMoney() {
        Path path = directory.resolve("finality");
        try (Journal journal = Journal.file(path)) {
            var outbox = new FinalityOutbox(journal, fixtureKey);
            var chain = new FakeChain();
            chain.recordFinal(new FinalityOutbox.Record(outbox.run() + ":P1", "FAILED", "0".repeat(64)));
            World world = world(outbox, inMemoryJournals());
            pay(world, "a");

            assertThat(outbox.drain(chain)).isEqualTo(new FinalityOutbox.Drain(0, 0, 1));
            assertThat(chain.records.get(outbox.run() + ":P1").result()).isEqualTo("FAILED");
            assertThat(world.beta.balance("payee")).isEqualTo(25);
            assertThat(world.audit().problems()).isEmpty();
        }
        try (Journal journal = Journal.file(path)) {
            assertThat(new FinalityOutbox(journal, fixtureKey).drain(new FakeChain()))
                    .isEqualTo(new FinalityOutbox.Drain(0, 0, 1));
        }
    }

    @Test void aRestartRestoresTheFullOutboxAndUsesTheSameRecordIds() {
        Path path = directory.resolve("finality");
        String run;
        var journals = inMemoryJournals();
        try (Journal journal = Journal.file(path)) {
            var outbox = new FinalityOutbox(journal, fixtureKey);
            run = outbox.run();
            World world = world(outbox, journals);
            pay(world, "a");
            pay(world, "b");
            outbox.flush();
            assertThat(outbox.pending()).isEqualTo(2);
        }
        try (Journal journal = Journal.file(path)) {
            var outbox = new FinalityOutbox(journal, fixtureKey);
            World world = world(outbox, journals);
            assertThat(outbox.run()).isEqualTo(run);
            assertThat(world.sw.allFinal()).isTrue();
            var chain = new FakeChain();
            assertThat(outbox.drain(chain)).isEqualTo(new FinalityOutbox.Drain(2, 0, 0));
            assertThat(chain.records).containsOnlyKeys(run + ":P1", run + ":P2");
        }
    }

    @Test void theSwitchReannouncesAnUnflushedResultAndIndependentRunsUseDifferentIds() {
        var journals = inMemoryJournals();
        Journal outboxJournal = Journal.inMemory();
        var first = new FinalityOutbox(outboxJournal, fixtureKey);
        pay(world(first, journals), "a");
        assertThat(outboxJournal.readAll()).hasSize(1);

        var recovered = new FinalityOutbox(outboxJournal, fixtureKey);
        world(recovered, journals);
        var separate = new FinalityOutbox(Journal.inMemory(), fixtureKey);
        pay(world(separate, inMemoryJournals()), "a");
        var chain = new FakeChain();
        assertThat(recovered.drain(chain).published()).isEqualTo(1);
        assertThat(separate.drain(chain).published()).isEqualTo(1);
        assertThat(chain.records).containsOnlyKeys(first.run() + ":P1", separate.run() + ":P1").hasSize(2);
    }

    private static Map<String, Journal> inMemoryJournals() {
        return Map.of("alpha", Journal.inMemory(), "beta", Journal.inMemory(), "switch", Journal.inMemory());
    }

    private static World world(FinalityOutbox outbox, Map<String, Journal> journals) {
        World world = new World(1, 1_798_700_000_000L, false, journals::get,
                new PaymentSwitch.Config(2_000, 60_000, RetryPolicy.fixed(5_000), outbox));
        world.alpha.openAccount("payer", 1_000);
        world.beta.openAccount("payee", 0);
        return world;
    }

    private static void pay(World world, String key) {
        Payment p = world.sw.submit(key, "AlphaBank", "payer", "BetaBank", "payee", 25, PaymentKind.TRANSFER);
        world.sim.runFor(10_000);
        assertThat(p.state()).isEqualTo(Payment.State.SUCCESS);
    }

    private static final class FakeChain implements FinalityOutbox.Chain {
        final Map<String, FinalityOutbox.Record> records = new HashMap<>();
        boolean up = true;

        @Override public FinalityOutbox.Submission recordFinal(FinalityOutbox.Record record) {
            if (!up) return UNAVAILABLE;
            var previous = records.putIfAbsent(record.id(), record);
            return previous == null || previous.result().equals(record.result()) ? RECORDED : CONFLICT;
        }
    }
}
