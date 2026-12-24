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
