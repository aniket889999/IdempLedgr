# IdempLedgr

IdempLedgr is a UPI-style payment ledger. A payment can be refunded only after a
final bank decline. A timeout or `NOT_FOUND` keeps the money in transit.

## Step 1 · TLA+ model

From the project root, run the following command with Java 25 installed.
The script uses the [TLC 1.8.0 release](https://github.com/tlaplus/tlaplus/releases/tag/v1.8.0).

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

TLC model-checks these two payments. The Java and database behavior will be
tested in later build steps.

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
is the stable bank reference. The tests supply simulated bank outcomes. Sending
requests to the simulator and reading replies are later build steps.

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

Both endpoints take an `X-Client-Id` header containing a UUID for the simulated
caller. The demo uses this ID to scope payment reads and idempotency keys.

| Request | Result |
| --- | --- |
| `POST /payments` with a new `Idempotency-Key` and sufficient funds | `201` with a `PENDING` payment and its `Location` |
| Same client, key, and valid body again | `200` with the original payment ID and current state |
| Same client and key with a different valid body | `422` |
| Insufficient funds | `422`; the key is available for a later request |
| `GET /payments/{id}` as the original client | `200` with the payment, deadline, review flag, and posting history |

An example JSON body for `POST /payments` uses a funded test account ID.
Send `amountPaise` as a positive JSON integer and use `Content-Type: application/json`.

```json
{
  "senderAccountId": "11111111-1111-1111-1111-111111111111",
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

The worker briefly claims an outbox row in PostgreSQL, then sends its credit over
HTTP. If the worker stops before recording the result, the claim expires and
another worker sends the same payment ID as the bank reference. The simulator
stores one final answer per reference. Its `CREDITED` row also represents the
receiver's simulated credit.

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

Run each command in its own terminal with those settings.

```sh
java -jar target/idemp-ledgr-0.1.0-SNAPSHOT-bank-simulator.jar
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
as the authoritative file for this demo.

```sh
curl -fsS http://127.0.0.1:8081/settlement-file -o settlement.csv
curl --fail-with-body -H 'Content-Type: text/csv' --data-binary @settlement.csv \
  http://127.0.0.1:8080/settlement-files
```

An unquoted UTF-8 CSV of up to 1 MiB uses these columns.

```csv
bank_reference,final_answer,amount_paise
11111111-1111-1111-1111-111111111111,CREDITED,3500
```

The importer validates the entire CSV before moving money. Each matched row
then records its settlement evidence and posting in one transaction.
`CREDITED` settles an `UNKNOWN` payment. A final `DECLINED` refunds it.
Replays are counted as duplicates, and a matching already-final payment can
be reconciled without adding ledger entries.

The response lists a result for each row. Unknown references, mismatched
amounts, pending payments, and conflicting answers are reported without
applying that row. A payment missing from the file keeps its current state.

## Step 7 · Demo screen, metrics, and load test

Build and test both applications with Docker Desktop running.

```sh
./mvnw package
```

Use the disposable PostgreSQL database and datasource settings from Step 4.
Start the bank simulator in its own terminal with
`java -jar target/idemp-ledgr-0.1.0-SNAPSHOT-bank-simulator.jar --server.address=0.0.0.0`
so Docker Desktop can reach it. From the project root, start Toxiproxy and the
ledger.

```sh
docker create --rm --name idempledgr-proxy \
  -p 127.0.0.1:8474:8474 -p 127.0.0.1:8666:8666 \
  ghcr.io/shopify/toxiproxy:2.12.0 -host 0.0.0.0 -config /toxiproxy.json
docker cp monitoring/toxiproxy.json idempledgr-proxy:/toxiproxy.json
docker start idempledgr-proxy

java -jar target/idemp-ledgr-0.1.0-SNAPSHOT.jar \
  --idempledgr.demo.enabled=true --idempledgr.bank.base-url=http://127.0.0.1:8666
```

Open the [payment demo](http://127.0.0.1:8080/). **Pay** accepts a payment.
**Retry same key** sends the same request and displays the same payment ID.
**Disconnect bank** cuts the simulator link. A new payment becomes `UNKNOWN`
with its countdown visible. **Reconnect bank** lets the resolver check or
resend it. **Run 1,000 payments** exercises the demo accounts through the API.

`GET /invariants` compares current funds and ledger postings with recorded
opening balances. The migration derives older opening balances from their
current balances and existing entries. `GET /accounts/{id}/entries` returns the
latest 100 statement lines and the account balance.

### Prometheus and Grafana

```sh
docker network create idempledgr-monitoring

docker create --rm --name idempledgr-prometheus --network idempledgr-monitoring \
  --network-alias prometheus -p 127.0.0.1:9090:9090 \
  prom/prometheus:v3.5.2
docker cp monitoring/prometheus.yml idempledgr-prometheus:/etc/prometheus/prometheus.yml
docker start idempledgr-prometheus

docker create --rm --name idempledgr-grafana --network idempledgr-monitoring \
  -p 127.0.0.1:3000:3000 -e GF_AUTH_ANONYMOUS_ENABLED=true \
  -e GF_AUTH_ANONYMOUS_ORG_ROLE=Viewer \
  grafana/grafana:12.4.0
docker cp monitoring/grafana/provisioning/. idempledgr-grafana:/etc/grafana/provisioning/
docker cp monitoring/grafana/dashboards idempledgr-grafana:/var/lib/grafana/dashboards
docker start idempledgr-grafana
```

Open the [IdempLedgr Grafana dashboard](http://127.0.0.1:3000/d/idempledgr).
It shows unknown payments, the age of the oldest unknown payment, overdue
payments, invariant violations, accepted payments per second, and p95 latency.

### Load test

With the bank link online and demo mode enabled, run k6 from the project root.

```sh
docker run --rm -i grafana/k6:1.3.0 \
  run --quiet -e BASE_URL=http://host.docker.internal:8080 - < load/payments.js
```

The benchmark sends 1,000 payments across ten synthetic accounts with 20 virtual
users. The script checks that every payment is accepted and that the total funds
and ledger invariants hold after the run. The p95 is the duration of the payment
POST, which acknowledges the ledger commit.

See the [recorded run](load/results.md) for the measured results and hardware.

To stop the monitoring and network-fault containers, run
`docker stop idempledgr-grafana idempledgr-prometheus idempledgr-proxy`.

## AI disclosure

See [AI_DISCLOSURE.md](AI_DISCLOSURE.md) for the files authored with AI assistance.
