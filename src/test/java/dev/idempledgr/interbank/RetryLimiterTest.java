package dev.idempledgr.interbank;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RetryLimiterTest {
    private static final long START = 1_798_700_000_000L;

    @Test void seededDelaysGrowAndKeepRetryingAtTheCap() {
        var first = RetryPolicy.exponential(5_000, 300_000, 42);
        var same = RetryPolicy.exponential(5_000, 300_000, 42);
        List<Long> delays = IntStream.rangeClosed(1, 20).mapToObj(first::delayMs).toList();

        assertThat(delays).isSorted().startsWith(first.delayMs(1));
        assertThat(delays.getFirst()).isBetween(5_000L, 6_250L);
        assertThat(delays.subList(6, 20)).allMatch(delay -> delay == 300_000L);
        assertThat(IntStream.rangeClosed(1, 20).mapToObj(same::delayMs).toList()).isEqualTo(delays);
        assertThat(IntStream.rangeClosed(1, 30).mapToObj(id -> first.delayMs(1, "P" + id)).distinct().count())
                .isGreaterThan(1);
        assertThat(first.delayMs(Integer.MAX_VALUE)).isEqualTo(300_000);
    }

    @Test void aThreeDayOutageTakesFarFewerRetriesAndNeverRefundsEarly() {
        assertThat(retriesInAThreeDayOutage(RetryPolicy.fixed(5_000))).isEqualTo(51_839);
        assertThat(retriesInAThreeDayOutage(PaymentSwitch.Config.standard().retry())).isEqualTo(868);
    }

    private static int retriesInAThreeDayOutage(RetryPolicy retry) {
        World world = world(Journal.inMemory(), new PaymentSwitch.Config(2_000, 5 * 60_000, retry, FinalityListener.NONE));
        world.network.setOffline("BetaBank", true);
        pay(world, "stuck");
        world.sim.runFor(3 * 86_400_000L);
        Payment payment = world.sw.payments().iterator().next();
        int retries = payment.attempt;
        assertThat(payment.state()).isEqualTo(Payment.State.CREDIT_UNKNOWN);

        world.network.setOffline("BetaBank", false);
        world.sim.runFor(60_000);
        assertThat(payment.state()).isEqualTo(Payment.State.REFUNDED);
        assertThat(world.audit().problems()).isEmpty();
        return retries;
    }

    @Test void aThousandStuckPaymentsKeepTheBankLimitAndFinishAfterReconnect() {
        Journal journal = Journal.inMemory();
        World world = world(journal, PaymentSwitch.Config.standard());
        world.network.setOffline("BetaBank", true);
        submitMany(world, 1_000);
        world.sim.runFor(40_000);
        assertThat(world.sw.payments()).allMatch(payment -> payment.state() == Payment.State.CREDIT_UNKNOWN);
        assertThat(world.audit().inTransit()).isEqualTo(1_000);
        assertRollingLimit(journal, 100);

        world.network.setOffline("BetaBank", false);
        world.sim.runFor(30_000);
        assertThat(world.sw.payments()).hasSize(1_000).allMatch(payment -> payment.state() == Payment.State.REFUNDED);
        assertThat(world.audit().problems()).isEmpty();
        assertRollingLimit(journal, 100);
    }

    @Test void aFirstCreditGoesAheadOfAWaitingRetry() {
        Journal journal = Journal.inMemory();
        World world = world(journal, new PaymentSwitch.Config(500, 60_000, RetryPolicy.fixed(5_000), FinalityListener.NONE, 1));
        world.network.delays(50, 50);
        world.network.failNext(Msg.Type.DEBITED, Network.Fault.DELAY, 200);
        world.network.setOffline("BetaBank", true);
        pay(world, "first");
        world.sim.runFor(900);
        pay(world, "second");
        world.sim.runFor(450);

        List<String> payeeSends = journal.readAll().stream()
                .filter(row -> row[0].equals("SEND") && row[2].startsWith("CREDIT"))
                .map(row -> row[1] + " " + row[2]).toList();
        assertThat(payeeSends).containsExactly("P1 CREDIT_PENDING", "P2 CREDIT_PENDING");
    }

    @Test void aSwitchCrashWithQueuedRequestsLosesNoPaymentAndKeepsTheLimit() {
        Journal journal = Journal.inMemory();
        World world = world(journal, PaymentSwitch.Config.standard());
        submitMany(world, 200);
        world.sim.runFor(100);
        assertThat(journal.readAll().stream().filter(row -> row[0].equals("SEND")).count()).isBetween(1L, 199L);
        world.sw.crash();
        world.sw.restart();
        world.sim.runFor(15_000);

        assertThat(world.sw.payments()).hasSize(200).allMatch(payment -> payment.state() == Payment.State.SUCCESS);
        assertThat(world.beta.balance("payee")).isEqualTo(200);
        assertThat(world.audit().problems()).isEmpty();
        assertRollingLimit(journal, 100);
    }

    private static World world(Journal journal, PaymentSwitch.Config config) {
        World world = new World(1, START, false,
                name -> name.equals("switch") ? journal : Journal.inMemory(), config);
        world.alpha.openAccount("payer", 1_000_000);
        world.beta.openAccount("payee", 0);
        return world;
    }

    private static void submitMany(World world, int count) {
        for (int i = 0; i < count; i++) pay(world, "key-" + i);
    }

    private static void pay(World world, String key) {
        world.sw.submit(key, "AlphaBank", "payer", "BetaBank", "payee", 1, PaymentKind.TRANSFER);
    }

    private static void assertRollingLimit(Journal journal, int limit) {
        List<Long> payer = new ArrayList<>(), payee = new ArrayList<>();
        for (String[] row : journal.readAll()) {
            if (row[0].equals("SEND")) (row[2].startsWith("CREDIT") ? payee : payer).add(Long.parseLong(row[4]));
        }
        for (List<Long> times : List.of(payer, payee)) {
            assertThat(times).hasSizeGreaterThan(limit).isSorted();
            for (int i = limit; i < times.size(); i++) {
                assertThat(times.get(i) - times.get(i - limit)).isGreaterThanOrEqualTo(1_000);
            }
        }
    }
}
