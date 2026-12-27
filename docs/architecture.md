# IdempLedgr architecture

IdempLedgr holds the sender’s funds before asking the simulated bank to credit
the receiver. The same payment ID follows the request through the database,
outbox, bank, resolver, and settlement import.

```mermaid
flowchart LR
    user[Demo browser or API client] --> api[Payment API]
    subgraph app[Spring Boot ledger]
        api
        outbox[Outbox worker]
        resolver[UNKNOWN resolver]
        importer[Settlement CSV importer]
        review[Operator review]
    end
    api --> db[(PostgreSQL ledger schema)]
    outbox <--> db
    resolver <--> db
    importer --> db
    review --> db
    outbox --> proxy[Toxiproxy]
    resolver --> proxy
    proxy --> bank[Bank simulator]
    bank <--> bankdb[(Bank simulator schema)]
    bank -. UTC settlement CSV .-> importer
    prom[Prometheus] -->|Scrapes metrics| app
    grafana[Grafana] -->|Queries| prom
```

The two schemas share one PostgreSQL instance in Compose. Each Spring Boot
application owns its schema and has its own Flyway migration history. Toxiproxy
can interrupt the HTTP link between the ledger and bank. The demo publishes
the web interfaces on localhost and keeps PostgreSQL on the Compose network.

## How a payment moves

1. A secret bearer token identifies the client, and the client must match the
   sender account’s `owner_client_id`. PostgreSQL stores only the token’s
   SHA-256 and expiry. The same check protects account statements. Other
   clients receive `404`. The API scopes an idempotency key to the client. A
   retry with the same body gets the saved payment ID. Reusing the key with a
   different body returns `422`. The browser keeps an unanswered submission's
   key across a reload.
2. PostgreSQL locks the sender account before checking funds. The debit, the
   two ledger entries, the payment row, and the outbox row commit in one
   transaction. Amounts use whole paise stored as `BIGINT`.
3. The outbox worker claims the row for a limited time and sends the credit
   over HTTP. The simulator saves one final answer per payment ID. If a
   worker crashes, an expired claim lets another worker resend the same ID.
4. The resolver checks a due `UNKNOWN` payment. If the bank returns
   `NOT_FOUND`, the resolver resends the original credit using the same ID.
   Silence keeps the money held and schedules another check. An expired
   claim cannot overwrite a newer worker’s result.
5. A settlement CSV gives the ledger another way to apply a final answer. An
   operator submits it with `X-Operator-Token` and the bank’s Ed25519 signature.
   The ledger has only the public key and refuses the whole file unless these
   exact bytes were signed. It then records the named operator and file digest. A `CREDITED` row and its posting commit in one
   transaction. A `DECLINED` row waits for a second operator. The importer
   records contradictory rows as evidence.

The outbox runs 16 virtual workers and the resolver runs eight. When 5,000
payments wait for the outbox, the API answers new ones with `503` until the queue
shrinks. It checks the queue four times a second, so a burst can pass the limit
slightly.
`FOR UPDATE SKIP LOCKED` lets them claim different rows. Claim leases let work
resume after a process stops, and the claim checks protect against stale results.

## The demo app

The app is plain HTML, CSS, and JavaScript served by the ledger in demo mode.
`POST /demo/session` checks a password and sets a signed `HttpOnly` cookie. On every
later call the server adds that user’s API token, so the browser never holds it. The
server enforces the roles, and the pages only hide what a user cannot do. `/demo/wallet` returns
one customer account. `/demo/bank-file` downloads the bank’s signed file directly
from the bank, not through the live link that the demo can break.

## Running several copies

Copies of the ledger share PostgreSQL. Each worker claims a payment with `FOR UPDATE
SKIP LOCKED`, so no second broker is needed and two copies do not send the same claim.
Redis is optional. It shares request limits and a one-second copy of the staff overview.
It never holds a balance, a payment or a lock. While it is down, each copy counts
requests and caches the overview in its own memory.

The comparison below keeps its progress in one copy, so the load balancer keeps each
visitor on the same copy.

## The demo comparison

`POST /demo/comparison` exists only in demo mode. It adds a Toxiproxy fault that
drops bank replies, then sends 20 payments through each ledger with the same
`BankClient`. `TimeoutRefundLedger` is deliberately wrong and keeps its payments
in memory. After the fault is removed, the ledger asks the bank about every
reference. A loss is a refunded payment that the bank also credited. If the run
does not finish, the page shows no result.

## Operator review and conflicts

Each named operator has a token and a set of roles: `REVIEW`, `UPLOAD`,
`APPROVE`, and `CLIENTS`. `GET /review` needs `REVIEW`. It shows overdue `UNKNOWN`
payments, recent bank replies, declines waiting for approval, and open rows from
`settlement_conflicts`. The reviewer’s **Approvals** page shows it.

A signature proves where a file came from, not that the bank made no mistake.
A `DECLINED` file row never refunds by itself. A different operator must approve
it, and PostgreSQL also rejects a row approved by its own uploader. The ledger
asks the bank again first and refunds only on a live `DECLINED`. A live
`CREDITED` settles the payment. Silence and `NOT_FOUND` keep the money held.

If the bank contradicts its own answer later, the ledger records the
disagreement without moving money again. `BankAnswerConflict` counts references with an open
final-answer or stored-line conflict and makes `/invariants` unhealthy. An
operator closes a conflict with a note, which is kept with their name.

## Fast checks and full audits

Database constraints stop a finished payment from changing. The ledger verifies
its postings once, sets `audited_at`, and adds its lines to `audited_balances`.
`/invariants` then reads those totals plus every unsealed payment. A payment
with wrong postings is never sealed, so the live check keeps reporting it.
The hourly full audit rereads everything and also checks the sealed totals.

## What each state means

| State | Where the money is |
| --- | --- |
| `PENDING` | Held in transit while the outbox worker sends the credit. |
| `UNKNOWN` | Still held while the ledger waits for a final bank answer. The 24-hour review timer flags the payment for review and polling continues. |
| `PAID` | Moved to settlement after a final bank credit. |
| `REFUNDED` | Returned to the sender after a final bank decline. |

Posting rules and the live invariant check track money across customer balances,
in-transit funds, and settled funds. The ledger counts a bank credit as settled
when it applies the final answer.

## How the rules are checked

- TLC model-checks four safety invariants and eventual resolution for a bounded
  two-payment model. Eventual resolution assumes the service can eventually
  apply a final answer that the bank has recorded.
- The deliberately broken model refunds on `NOT_FOUND`. Its
  [counterexample](../model/evidence/refund-on-not-found.txt) shows a delayed
  credit arriving after the sender was refunded.
- JUnit tests exercise real PostgreSQL through Testcontainers. They cover
  concurrent retries, lost replies, restarts, recovery, and settlement imports.
- The hard-crash tests force-kill a separate ledger process during a burst and
  after a bank credit. A restarted ledger recovers the acknowledged payments.
- k6 measures payment acceptance and settlement and checks conservation after
  1,000 payments. The evidence page records the hardware and measured results.

See the [evidence page](evidence.md) for the model-to-code comparison and
[README](../README.md#run-the-demo) to start the stack or watch the demo.
