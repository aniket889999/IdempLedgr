# IdempLedgr

IdempLedgr is a UPI-style payment ledger that never guesses when the bank goes silent.

The bank may have paid even though its reply was lost. Refunding on a timeout can pay twice.
A refund here requires a final `DECLINED` answer from the bank itself. A settlement
file must carry the bank’s signature, and it cannot refund on its own.

<!-- DEMO GIF HERE -->

Each ledger ran 20 payments of ₹35 with every bank reply lost. The simple ledger was written for this demo.

| Ledger | Money lost |
| --- | ---: |
| Simple ledger that refunds on timeout | ₹700 |
| IdempLedgr | ₹0 |

### How I tested it

- Ran 115 tests and model-checked both payment flows in TLA+.
- Ran 1,000 failure simulations. The banks blocked 6,610 duplicate postings with zero rule violations.
- Cut retries from 51,839 to 868 in the same simulated three-day bank outage.
- Rebuilt journals for 100,000 payments in a median of 995.416 ms.

```mermaid
flowchart LR
    Payment[Payment] --> Held[Money held]
    Held --> Answer{Bank answer}
    Answer -->|Credited| Paid[Paid]
    Answer -->|Final decline| Refunded[Refunded]
    Answer -->|No answer or not found| Held
```

**Tech stack** · Java, Spring Boot, PostgreSQL, TLA+, Docker Compose, Toxiproxy, and k6.

### Honest limits

The banks and money are simulated.<br>
IdempLedgr is a prototype.

[Demo steps](#run-the-demo) · [Architecture](docs/architecture.md) · [Evidence](docs/evidence.md) · [AI disclosure](AI_DISCLOSURE.md)

## Run the demo

Start Docker Desktop. From the project root, run the following command. The
first run builds the applications and downloads their dependencies.

```sh
docker compose up --build --wait
```

| Open | What you can see |
| --- | --- |
| [IdempLedgr app](http://127.0.0.1:8080/) | Sign in as a customer, bank operator, or reviewer |
| [Grafana](http://127.0.0.1:3000/d/idempledgr) | Unknown payments, invariant checks, throughput, and latency |
| [Prometheus](http://127.0.0.1:9090/) | Metrics collected from the ledger |

Sign in with one of these demo accounts. The sign-in page can fill them in.

| Username | Password | What this user can do |
| --- | --- | --- |
| `customer` | `customer-demo` | Send money and follow each payment from debit to final answer |
| `operator` | `operator-demo` | Watch the ledger and upload the bank’s signed files |
| `reviewer` | `reviewer-demo` | Approve a decline, which the ledger then checks with the bank |

Open **Guided demo** and follow its six steps. The control at the top of each page
sets the bank connection to **Online**, **Replies lost**, or **Offline**.
Payments to **Closed account** are always declined by the simulated bank.

**Why it matters** sends 20 payments through IdempLedgr and through a simple
ledger that refunds on timeout, while the bank’s replies are lost. The result
comes from the bank’s own records. The simple ledger is a simulation written for
this demo and is not any real company’s system. The simulator leaves its payments
out of IdempLedgr’s settlement file.

A correct password opens a 12-hour session in a signed cookie that page scripts
cannot read. The API tokens stay on the server, which adds the right one to each
request and checks its role. These are shared demo accounts. To change the
passwords outside Compose, set `IDEMPLEDGR_DEMO_CUSTOMER_PASSWORD`,
`IDEMPLEDGR_DEMO_OPERATOR_PASSWORD`, and `IDEMPLEDGR_DEMO_REVIEWER_PASSWORD`.

See the [architecture page](docs/architecture.md), [test and model evidence](docs/evidence.md),
[two-minute demo script](docs/demo-script.md), and [original demo video](docs/idempledgr-demo.mp4).

Run the included k6 load test with the bank online and nobody else sending payments.

```sh
docker compose run --rm --build k6
```

Stop the demo with `docker compose down`. The named PostgreSQL volume preserves
payments between runs. If a local port is busy, set `IDEMPLEDGR_PORT`,
`IDEMPLEDGR_BANK_PORT`, `IDEMPLEDGR_PROMETHEUS_PORT`, or `IDEMPLEDGR_GRAFANA_PORT`
before starting Compose. The demo uses synthetic accounts and its published ports
listen on localhost.

To put the demo online on one small server, follow the [EC2 guide](deploy/ec2/README.md),
or use [Render’s free plan](deploy/render/README.md).

### Speed and scaling

| Part | How it works |
| --- | --- |
| Payment queue | A PostgreSQL table. Workers claim rows with `SKIP LOCKED`, so several copies of the ledger can share it |
| Copies of the ledger | The EC2 setup runs two behind Caddy. If one stops, visitors move to the other |
| Redis | Shares request limits and the staff overview between copies. The overview may be one second old |
| Request limits | Each address gets 20 logins, 60 changes and 1,200 reads a minute. Off by default, on in the EC2 setup |

Balances, payments and approvals always come from PostgreSQL, never from Redis. If
Redis stops, each copy uses its own memory and payments continue. `TwoCopiesTest`
checks this, and `QueryCountTest` checks that longer lists do not need more queries.

Set `IDEMPLEDGR_REDIS_URL` and `IDEMPLEDGR_RATE_LIMIT_ENABLED=true` to use both elsewhere.

### Run the checks

With Java 25 installed and Docker Desktop running, run both commands from the
project root. GitHub Actions runs these checks on pushes and pull requests.

```sh
./check-model.sh
./mvnw test
```

Use `./mvnw -Dtest=HardCrashRecoveryTest test` to run the two cases that kill the
ledger as a separate Java process and restart it against the same database.

## Step 1 · TLA+ model

From the project root, run the following command with Java 25 installed.
The script verifies and runs the [TLA+ 1.7.4 release](https://github.com/tlaplus/tlaplus/releases/tag/v1.7.4).

```sh
./check-model.sh
```

The safe model should report no errors. The deliberately broken model should
report a `NeverPaidAndRefunded` violation. The script saves both logs in
`.tlc/` and exits successfully only when both checks behave as expected.

### Reading the model

- `Init` sets up one sender, one receiver, and two possible payments. Each payment
  is 1 or 2 paise. The sender has 3 paise, so some pairs can both fit and some compete.
- `Next` lists the possible actions. Each action is one step. `Accept` treats the
  debit, ledger posting, payment, and outbox write as one atomic commit.
- A payment has one client retry and at most two bank credit sends. The bank can
  receive those sends late, lose them, or see the same reference twice. The model
  assumes the bank records the first final outcome durably with any receiver credit.
- `Safe.cfg` checks money conservation, one debit per key, nonnegative balances,
  no payment both credited and refunded, and eventual resolution. The last check
  assumes that once the bank has a final answer, the service eventually learns
  and applies it. A payment can stay `UNKNOWN` while the bank has no final answer.
- `Broken.cfg` enables a refund on `NOT_FOUND`. In the
  [recorded TLC counterexample](model/evidence/refund-on-not-found.txt),
  the refund returns 1 paise to the sender before the original credit
  arrives and adds 1 paise to the receiver.

TLC model-checks these two payments. JUnit and Testcontainers exercise the Java
and PostgreSQL behavior in the steps below.

## Step 2 · PostgreSQL ledger

Start Docker Desktop and run this in the project root with Java 25.

```sh
./mvnw test
```

Testcontainers starts a temporary PostgreSQL 18 database. Flyway creates the
tables, and JUnit checks the Java posting code against that database. A passing
run ends with `BUILD SUCCESS` and zero failures and errors.

### How a posting works

| Posting | Debit | Credit |
| --- | --- | --- |
| Hold | Sender | In transit |
| Settle after bank credit | In transit | Settlement |
| Refund after final bank decline | In transit | Sender |

The two lines use opposite signs and the same amount in whole paise. PostgreSQL
updates the customer's balance from the customer line. The in-transit and
settlement balances come from the ledger entries.

At commit, PostgreSQL checks both lines, the payment state, and the presence of
the outbox row. A failed check rolls back the whole transaction. The payment ID
is the stable bank reference. The tests supply simulated bank outcomes. Step 4
covers sending requests to the simulator and reading replies.

## Step 3 · Payment API

Run the HTTP and ledger tests with Docker Desktop running.

```sh
./mvnw test
```

The tests start the web application and PostgreSQL 18. They send 100 concurrent
copies of one payment, then send 1,000 payment requests across ten funded
accounts with up to 100 HTTP requests in flight. The first test expects one debit
and one payment ID. The second checks that every sender's balance stays
nonnegative and the total money is conserved.

Both payment endpoints need `Authorization: Bearer <token>`. The token identifies
the client, which must own the sender account. `GET /payments/{id}` requires the
original submitting client. Compose gives the demo client the synthetic token
`idempledgr-local-client`. Set `IDEMPLEDGR_CLIENT_TOKEN` to change it.

An operator issues a random token for any other client. The response shows it
once with its expiry time, and PostgreSQL keeps only its SHA-256. Tokens expire
after 90 days. Set `idempledgr.client-token-lifetime` to change that. `DELETE` on
the same path revokes all of that client’s tokens.

```sh
curl -fsS -X POST -H 'X-Operator-Token: idempledgr-local-operator' \
  http://127.0.0.1:8080/clients/11111111-1111-1111-1111-111111111111/tokens
```

| Request | Result |
| --- | --- |
| `POST /payments` with a new `Idempotency-Key` and sufficient funds | `201` with a `PENDING` payment and its `Location` |
| Same client, key, and valid body again | `200` with the original payment ID and current state |
| Same client and key with a different valid body | `422` |
| Missing, wrong, expired, or revoked token | `401` |
| New payment from a caller who does not own the sender account | `404` |
| Insufficient funds | `422`; the key is available for a later request |
| `GET /payments/{id}` as the original client | `200` with the payment, deadline, review flag, and posting history |
| `GET /payments/{id}/story` as the original client | `200` with a plain-language headline and the steps so far |
| `GET /payments/{id}` as another client | `404` |
| Database unavailable | `503` with `Retry-After`, after about 2 seconds. Retry with the same key. |
| 5,000 or more payments wait to be sent to the bank | `503` with `Retry-After` for new payments. Retries of accepted ones still work. |

The API checks account ownership before it looks at the idempotency key. Reusing
one of the caller’s existing keys with an unowned sender also returns `404` and
creates no payment or debit.

This example body uses the first funded Compose demo account. Send it with the
demo client’s bearer token, an `Idempotency-Key`, and `Content-Type: application/json`.
`amountPaise` is a positive JSON integer.

```json
{
  "senderAccountId": "00000000-0000-0000-0000-000000000065",
  "recipientReference": "demo-receiver",
  "amountPaise": 3500
}
```

PostgreSQL's unique key lets one request insert the payment. A competing request
reads the winner in a new SQL statement and compares the stored request hash.
The winning request locks the sender's row before checking funds. The payment,
debit, ledger posting, and outbox row commit together. The demo deadline is
24 hours from submission.

## Step 4 · Bank simulator and outbox worker

Run the tests with Docker Desktop running.

```sh
./mvnw test
```

The outbox runs 16 virtual workers and the resolver runs eight. Each worker rests
only when nothing is due, so one slow bank call does not hold up the others.
PostgreSQL uses `SKIP LOCKED` to let workers claim different rows. An outbox
worker claims a row briefly, then sends its credit over HTTP. If it stops before
recording the result, the claim expires and another worker can send the same
payment ID as the bank reference. The simulator stores one final answer per
reference. Its `CREDITED` row also represents the receiver's simulated credit.

The ledger settles a hold on `CREDITED` and refunds on `DECLINED`. A missing,
invalid, or `NOT_FOUND` reply leaves the payment `UNKNOWN` and the funds in
transit. The outbox row's `sent_at` records that the ledger finished its
dispatch attempt. Bank receipt is tracked separately by the payment outcome.
The resolver checks `UNKNOWN` payments after dispatch.

### Run the two applications locally

Build the executable jars with `./mvnw package`. Set
`SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and
`SPRING_DATASOURCE_PASSWORD` to a disposable PostgreSQL 18 database. Both
applications can use the same database. The simulator uses a separate
`bank_simulator` schema and migration history.

Run the simulator in one terminal with those datasource settings.

Create a key pair for the simulated bank in the project root. The simulator signs
settlement files with the private key, and the ledger gets only the public key.
Git ignores `bank-key.pem`.

```sh
openssl genpkey -algorithm ed25519 -out bank-key.pem
export BANK_SIMULATOR_SETTLEMENT_PRIVATE_KEY=$(openssl pkey -in bank-key.pem -outform DER | base64)
java -jar target/idemp-ledgr-0.1.0-SNAPSHOT-bank-simulator.jar
```

In the ledger terminal, set the datasource and two named operator tokens before
starting the jar. Use `IDEMPLEDGR_OPERATORS_<NAME>` for each operator, with a
different token each, and give each one roles with `IDEMPLEDGR_ROLES_<NAME>`. An
operator without the needed role gets `403`. This example uses the same synthetic
tokens and roles as Compose.

| Role | Allows |
| --- | --- |
| `REVIEW` | Read the review queue |
| `UPLOAD` | Upload settlement files |
| `APPROVE` | Approve declines and close conflicts |
| `CLIENTS` | Issue and revoke client tokens |

```sh
export IDEMPLEDGR_OPERATORS_DEMO=idempledgr-local-operator
export IDEMPLEDGR_OPERATORS_REVIEWER=idempledgr-local-reviewer
export IDEMPLEDGR_ROLES_DEMO=REVIEW,UPLOAD,CLIENTS
export IDEMPLEDGR_ROLES_REVIEWER=REVIEW,APPROVE
export IDEMPLEDGR_BANK_SETTLEMENT_PUBLIC_KEY=$(openssl pkey -in bank-key.pem -pubout -outform DER | base64)
java -jar target/idemp-ledgr-0.1.0-SNAPSHOT.jar
```

The bank simulator listens on `127.0.0.1:8081` by default. Its
`GET /credits/{reference}` returns the saved outcome or `NOT_FOUND`. To test a
fault, start the ledger with `--idempledgr.outbox.enabled=false`, submit a
payment, and use its ID in `PUT /faults/{reference}` on the simulator.
For example, send `{"mode":"DROP_REPLY_AFTER_CREDIT","delayMillis":5000}`
as JSON, then restart the ledger with the worker enabled.

The simulator also accepts `DECLINE`, `DELAY_CREDIT`,
`SILENT_BEFORE_CREDIT`, and `CREDIT` as fault modes. A simulator restart
clears fault settings while its recorded bank outcomes stay in PostgreSQL.

## Step 5 · Unknown payment resolver

Run the tests with Docker Desktop running.

```sh
./mvnw test
```

The resolver claims a due `UNKNOWN` payment and checks the bank by payment ID.
The database keeps the next check time, so polling resumes after a restart.

| Bank answer | Resolver action |
| --- | --- |
| `CREDITED` | Settle the hold and mark the payment `PAID`. |
| `DECLINED` | Return the hold to the sender and mark the payment `REFUNDED`. |
| `NOT_FOUND` | Resend the original credit with the same bank reference and apply any final answer. |
| Timeout or unreadable reply | Leave the money held and schedule another check. |

After an inconclusive check, the wait starts at 2 seconds and doubles up to
5 minutes. An overdue `UNKNOWN` payment shows `reviewRequired: true` in
the payment response. Checks continue while the payment is overdue.

The tests cover recovery from a lost reply, a late credit after `NOT_FOUND`,
an explicit final decline, a bank outage, and a ledger restart. They also
check that an older resolver claim cannot apply an answer after a newer
resolver takes over.

## Step 6 · Settlement file import

Run the integration tests with Docker Desktop running.

```sh
./mvnw test
```

The simulator exports its recorded final answers for a UTC day. The default is
today. Add `?date=YYYY-MM-DD` to select another day. Use the simulator's export
as the authoritative file for this demo. Uploads require `X-Operator-Token`.
Missing or invalid tokens return `401`. The following command uses the Compose
default. If you set `IDEMPLEDGR_OPERATOR_TOKEN` in Compose, use that value.

```sh
signature=$(curl -fsS http://127.0.0.1:8081/settlement-file -o settlement.csv -w '%header{x-bank-signature}')
curl --fail-with-body -H 'Content-Type: text/csv' \
  -H 'X-Operator-Token: idempledgr-local-operator' -H "X-Bank-Signature: $signature" \
  --data-binary @settlement.csv \
  http://127.0.0.1:8080/settlement-files
```

The bank signs the exact bytes of the file with Ed25519 and returns the signature
in `X-Bank-Signature`. The ledger checks it before reading any row. The operator
token shows who uploaded the file, and the signature shows that it came from the
bank unchanged.

| Upload | Result |
| --- | --- |
| Signed by the bank and unchanged | `200` with a result for each row |
| Edited, or signed with another key | `422`. No row is applied. |
| No signature | `400`. No row is applied. |
| The ledger has no bank public key | `503`. No row is applied. |

A signature cannot catch a mistake made by the bank itself, and it does not help
if the bank’s private key is stolen. The key pair in `compose.yaml` is public and
exists only for the simulator.

An unquoted UTF-8 CSV of up to 1 MiB uses these columns.

```csv
bank_reference,final_answer,amount_paise
11111111-1111-1111-1111-111111111111,CREDITED,3500
```

The importer validates the entire CSV before moving money. Each matched row
then records its settlement evidence and posting in one transaction.
`CREDITED` settles an `UNKNOWN` payment. `DECLINED` returns `AWAITING_APPROVAL`
and keeps the money held.
Replays are counted as duplicates, and a matching already-final payment can
be reconciled without adding ledger entries.

The response lists a result for each row. A pending payment is reported without
applying its row. Unknown references, mismatched amounts, and conflicting rows
are saved in `settlement_conflicts`. Uploads record the operator who sent them.
A payment missing from the file keeps its current state.

Even a signed file can be wrong. A wrong `DECLINED` row could refund a payment that the bank credited. A second
operator with the `APPROVE` role must therefore approve each one. The operator
who uploaded the file gets `403`, whatever their roles.

```sh
curl --fail-with-body -X POST -H 'X-Operator-Token: idempledgr-local-reviewer' \
  http://127.0.0.1:8080/settlement-declines/<bank_reference>/approval
```

The ledger asks the bank again before it acts on the approval.

| Bank’s live reply | Result |
| --- | --- |
| `DECLINED` | Refund the sender. |
| `CREDITED` | Settle the payment as `PAID`. There is no refund. |
| No reply, `NOT_FOUND`, or an unreadable reply | `409`. The money stays held. Try again when the bank answers. |

Only a bank that answers `DECLINED` and later `CREDITED` can still cause a wrong
refund. `BankAnswerConflict` then marks `/invariants` unhealthy. An operator with
the `APPROVE` role closes a conflict with a note after handling it. Closing never moves money.

```sh
curl --fail-with-body -X POST -H 'X-Operator-Token: idempledgr-local-reviewer' \
  -H 'Content-Type: application/json' -d '{"note":"Recovered from the sender"}' \
  http://127.0.0.1:8080/review/conflicts/<id>/resolution
```

## Step 7 · App, metrics, and load test

`GET /invariants` compares current funds and ledger postings with recorded
opening balances. A finished payment cannot change, so the ledger verifies it
once, seals it, and keeps running totals. The live check reads only unsealed
payments. A full audit rereads every payment one minute after startup and then
hourly, and reports `idempledgr_ledger_full_audit_violations`. The migration derives older opening balances from their
current balances and existing entries. `GET /accounts/{id}/entries` requires
the account owner’s bearer token. It returns the latest 100 statement lines and
the balance. Other clients receive `404`.

`GET /review` uses the same `X-Operator-Token` as the settlement upload. It shows
overdue `UNKNOWN` payments and their latest replies, plus saved conflicts and
the operator who uploaded a conflicting file. It also lists declines that wait
for a second operator. The reviewer’s **Approvals** page shows this evidence.

```sh
curl -fsS -H 'X-Operator-Token: idempledgr-local-operator' http://127.0.0.1:8080/review
```

The demo keeps the same idempotency key across a page reload when the first
submission gets no definite answer. **Try again safely** reuses that request.

Grafana shows the number of unknown payments, the age of the oldest unknown
payment, overdue payments, invariant violations, accepted payments per second,
and p95 latency.

The benchmark sends 1,000 payments across ten synthetic accounts with 20 virtual
users. The script checks that each payment is accepted and becomes `PAID` and
that the ledger remains healthy. Each virtual user polls its own accepted payments
for up to 30 seconds after submitting its batch. The output reports the payment
POST p95 and settlement times. Settlement time comes from the payment and its
`SETTLE` posting timestamps in PostgreSQL.

See [test and model evidence](docs/evidence.md) for measured results and the
[original load run](load/results.md) for its earlier benchmark setup.

## Interbank module

The main app is one ledger talking to one bank. This separate module simulates
the payer’s bank, the payee’s bank, and a switch between them. It uses plain Java
with its own checksummed journals and never touches the PostgreSQL ledger.

```sh
./run.sh demo          # open http://localhost:8090
./run.sh test          # 42 interbank tests
./run.sh chaos 1000    # random crashes, outages, and lost messages
./run.sh model         # TLA+ checks
./run.sh bench         # real time with file-backed journals
```

The switch backs off and paces requests per bank. Five file-backed benchmark
trials measured a median of 37.506 settlements per second and a payment p95
of 29.092 ms on an Apple M4. See the [benchmark setup and results](docs/evidence.md#interbank-retry-and-benchmark-evidence).

In the demo, select **Late success** and see the late credit refused. Then turn on
**Unsafe mode** and try it again. The payee is paid, the payer is refunded, and
₹500 appears from nowhere.

When the payee’s bank is silent, the switch asks it to void the payment. The bank
answers that it already paid, or stores a permanent void and refuses any later
credit. If the bank cannot be reached, the payment stays unknown and is not refunded.

| | Main ledger | Interbank module |
| --- | --- | --- |
| The bank has no record of the payment | Sends the same payment again | Voids it for good |
| What permits a refund | A final `DECLINED` from the bank | A rejection or a confirmed void. Also a debit confirmed too late, before any credit was sent. |
| A timeout | Never refunds | Never refunds |

A late refund adds ₹100 a day after the deadline in RBI’s circular of 20 September
2019: T+1 for transfers and T+5 for merchant payments, by calendar date in IST.

**Limits**

- The banks, network, and money are simulated. The void request is this project’s
  own design and not a documented NPCI API.
- The model covers up to two payments. The Java code is tested against the same
  rules and is not derived from the model.
- “Every payment finishes” assumes that banks and the network come back.
- Chaos runs lose 20% of messages on purpose, so about 60% of payments fail with no
  money taken. That is not a real failure rate.
- A simulated crash clears memory inside one process. Only the main ledger is tested
  by killing a real process.
- The payer’s bank books the compensation. Late credits earn none.

| File | Job |
| --- | --- |
| [`InterbankPayment.tla`](spec/InterbankPayment.tla) | The model |
| [`PaymentSwitch.java`](src/main/java/dev/idempledgr/interbank/PaymentSwitch.java) | Payment states, timeouts, and recovery |
| [`Bank.java`](src/main/java/dev/idempledgr/interbank/Bank.java) | Double-entry books, stored answers, and voids |
| [`Audit.java`](src/main/java/dev/idempledgr/interbank/Audit.java) | Compares all the books |
| [`Chaos.java`](src/main/java/dev/idempledgr/interbank/Chaos.java) | Random failure runs |

### Optional Drunix finality record

The interbank switch can queue each final result for a separate Drunix test
network. The record ID combines a new run UUID with the payment number. The
chain receives only that ID, the result, and an HMAC of the off-chain evidence.
The outbox can replay after a restart. A chain outage leaves the result queued
while the simulated payments continue. The contract accepts the same result
again, preserves its first evidence hash, and rejects a contradictory result.

Use the [official Drunix test-network guide](https://github.com/npci/drunix/blob/main/drunix-network/test-network/README.md)
for the host prerequisites. Clone it outside this project and build its
tools. Run `export IDEMPLEDGR_REPO="$PWD"` from this project before changing
to the sample's `test-network` directory.

If the sample cannot pull `npcioss/fabric-javaenv:2.5`, set
`chaincode.java.runtime` to `hyperledger/fabric-javaenv:2.5` in the clone's
`compose/docker/peercfg/core.yaml` before starting it.

```sh
export IDEMPLEDGR_DRUNIX_NETWORK="$PWD"
./network.sh up createChannel -c mychannel
./network.sh deployCC -c mychannel -ccn idempledgr-finality \
  -ccp "$IDEMPLEDGR_REPO/drunix/chaincode-java" -ccl java \
  -ccep "AND('Org1MSP.peer','Org2MSP.peer')"
```

If Docker reports a missing `dev-peer0...` image after deployment, build the
two images from the installed Java distribution. This uses Fabric's public
Java 2.5 runtime and the names expected by the Drunix sample peers.

```sh
CONTRACT_DIR="$IDEMPLEDGR_REPO/drunix/chaincode-java"
bash "$IDEMPLEDGR_REPO/drunix/build-peer-images.sh" "$CONTRACT_DIR/build/install/idempledgr-finality"
```

Back in this project, use a fresh directory for each simulation and keep its
same HMAC key and journals when restarting. The command to queue the result
works with the chain offline. Run `publish` again after the chain recovers.

```sh
export IDEMPLEDGR_DRUNIX_HMAC_KEY="$(openssl rand -hex 32)"
RUN_DIR=$(mktemp -d)
./run.sh drunix queue "$RUN_DIR"
./run.sh drunix publish "$RUN_DIR"
```

To read the chain record, set `RECORD_ID` to the full ID printed by `queue` and
run `bash drunix/peer.sh get "$RECORD_ID"`. The sample requires both
test-network organisations to endorse. The publisher confirms the saved result
with both peers before marking it delivered. The chain records simulated final
results and never initiates a payment. See the
[local Drunix rehearsal](docs/evidence.md#drunix-finality-evidence).

## AI disclosure

See [AI_DISCLOSURE.md](AI_DISCLOSURE.md) for the project’s AI disclosure.
