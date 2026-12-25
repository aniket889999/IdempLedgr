# AI disclosure

## Step 1 · TLA+ model

The project design and build plan were supplied by the project owner. Codex
authored the following files from that design.

- `model/PaymentLedger.tla`
- `model/Safe.cfg`
- `model/Broken.cfg`
- `check-model.sh`
- `.gitignore`
- `README.md`
- `AI_DISCLOSURE.md`

Codex ran TLC and saved the tool-generated counterexample in
`model/evidence/refund-on-not-found.txt`. The trace records an actual TLC run.

## Step 2 · PostgreSQL ledger

Codex authored or updated these files.

- `pom.xml`
- `src/main/java/dev/idempledgr/IdempLedgrApplication.java`
- `src/main/java/dev/idempledgr/ledger/LedgerPostings.java`
- `src/main/resources/db/migration/V1__create_ledger.sql`
- `src/test/java/dev/idempledgr/ledger/LedgerPostingsTest.java`
- `.gitattributes`
- `.gitignore`
- `README.md`
- `AI_DISCLOSURE.md`

The Apache Maven Wrapper plugin generated `mvnw`, `mvnw.cmd`, and
`.mvn/wrapper/maven-wrapper.properties`.

## Step 3 · Payment API

Codex authored or updated these files.

- `pom.xml`
- `src/main/java/dev/idempledgr/payment/PaymentController.java`
- `src/main/java/dev/idempledgr/payment/PaymentService.java`
- `src/main/resources/application.properties`
- `src/test/java/dev/idempledgr/payment/PaymentApiTest.java`
- `README.md`
- `AI_DISCLOSURE.md`

## Step 4 · Bank simulator and outbox worker

Codex authored or updated these files.

- `pom.xml`
- `src/main/java/dev/idempledgr/IdempLedgrApplication.java`
- `src/main/java/dev/idempledgr/bank/BankClient.java`
- `src/main/java/dev/idempledgr/bank/BankProtocol.java`
- `src/main/java/dev/idempledgr/outbox/OutboxPoller.java`
- `src/main/java/dev/idempledgr/outbox/OutboxStore.java`
- `src/main/java/dev/idempledgr/outbox/OutboxWorker.java`
- `src/main/java/dev/idempledgr/outbox/PaymentOutcomes.java`
- `src/main/java/dev/idempledgrbank/BankCreditStore.java`
- `src/main/java/dev/idempledgrbank/BankSimulatorApplication.java`
- `src/main/java/dev/idempledgrbank/BankSimulatorController.java`
- `src/main/resources/bank-simulator.properties`
- `src/main/resources/db/bank-simulator/V1__create_credit_results.sql`
- `src/main/resources/db/migration/V2__claim_outbox_deliveries.sql`
- `src/test/java/dev/idempledgr/ledger/LedgerPostingsTest.java`
- `src/test/java/dev/idempledgr/outbox/OutboxDeliveryTest.java`
- `src/test/java/dev/idempledgr/payment/PaymentApiTest.java`
- `README.md`
- `AI_DISCLOSURE.md`

## Step 5 · Unknown payment resolver

Codex authored or updated these files.

- `src/main/java/dev/idempledgr/bank/BankClient.java`
- `src/main/java/dev/idempledgr/payment/PaymentService.java`
- `src/main/java/dev/idempledgr/resolver/ResolutionPoller.java`
- `src/main/java/dev/idempledgr/resolver/ResolutionStore.java`
- `src/main/java/dev/idempledgr/resolver/UnknownPaymentResolver.java`
- `src/main/resources/db/migration/V3__schedule_unknown_resolution.sql`
- `src/test/java/dev/idempledgr/ledger/LedgerPostingsTest.java`
- `src/test/java/dev/idempledgr/outbox/OutboxDeliveryTest.java`
- `src/test/java/dev/idempledgr/payment/PaymentApiTest.java`
- `README.md`
- `AI_DISCLOSURE.md`

## Step 6 · Settlement file import

Codex authored or updated these files.

- `src/main/java/dev/idempledgr/bank/BankProtocol.java`
- `src/main/java/dev/idempledgr/settlement/SettlementFileController.java`
- `src/main/java/dev/idempledgr/settlement/SettlementImporter.java`
- `src/main/java/dev/idempledgrbank/BankCreditStore.java`
- `src/main/java/dev/idempledgrbank/BankSimulatorController.java`
- `src/test/java/dev/idempledgr/outbox/OutboxDeliveryTest.java`
- `README.md`
- `AI_DISCLOSURE.md`

## Step 7 · Demo, metrics, and load test

Codex authored or updated these files.

- `pom.xml`
- `src/main/java/dev/idempledgr/demo/DemoController.java`
- `src/main/java/dev/idempledgr/demo/DemoData.java`
- `src/main/java/dev/idempledgr/ledger/LedgerDiagnostics.java`
- `src/main/java/dev/idempledgr/ledger/LedgerMetrics.java`
- `src/main/java/dev/idempledgr/ledger/LedgerReadController.java`
- `src/main/java/dev/idempledgr/outbox/OutboxPoller.java`
- `src/main/java/dev/idempledgr/outbox/OutboxWorker.java`
- `src/main/java/dev/idempledgr/outbox/PaymentOutcomes.java`
- `src/main/resources/application.properties`
- `src/main/resources/db/migration/V4__record_ledger_observability_baselines.sql`
- `src/main/resources/static/index.html`
- `src/test/java/dev/idempledgr/demo/DemoObservabilityTest.java`
- `monitoring/prometheus.yml`
- `monitoring/toxiproxy.json`
- `monitoring/grafana/provisioning/datasources/prometheus.yml`
- `monitoring/grafana/provisioning/dashboards/idempledgr.yml`
- `monitoring/grafana/dashboards/idempledgr.json`
- `load/payments.js`
- `load/results.md`
- `README.md`
- `AI_DISCLOSURE.md`

## Step 8 · Packaging and demo video

Codex authored or updated these files.

- `.dockerignore`
- `.github/workflows/ci.yml`
- `Dockerfile`
- `compose.yaml`
- `check-model.sh`
- `docker/healthcheck.sh`
- `docker/prometheus.yml`
- `docker/toxiproxy.json`
- `docs/architecture.md`
- `docs/idempledgr-demo.mp4`
- `README.md`
- `AI_DISCLOSURE.md`

Codex edited and captioned the video using captures from the running Compose
demo and the TLC counterexample.
