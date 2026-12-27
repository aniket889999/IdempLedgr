# IdempLedgr

**A UPI-style payment ledger that never refunds on a guess when the bank goes silent.**

[![Ledger checks](https://github.com/aniket889999/IdempLedgr/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/aniket889999/IdempLedgr/actions/workflows/ci.yml)
![Java 25](https://img.shields.io/badge/Java-25-b45309)
![Spring Boot 4.2](https://img.shields.io/badge/Spring_Boot-4.2-15803d)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-1d4ed8)
![TLA+](https://img.shields.io/badge/TLA%2B-model--checked-6d28d9)

### [Open the live demo →](https://idempledgr.onrender.com)

The free server sleeps when nobody uses it, so the first visit can take about two minutes.
The banks and the money are simulated.

![A customer pays ₹35 while the bank’s replies are lost. The money is held, then the payment finishes once.](docs/images/lost-reply.gif)

[Problem](#the-problem) · [Results](#results) · [Architecture](#architecture) · [Workflows](#workflows) · [Tech stack](#tech-stack) · [Run it](#run-it-yourself) · [Limits](#limits)

## The problem

You pay ₹35. The bank pays the shop, but its reply gets lost on the way back.

An app that treats silence as failure refunds you, and the money is paid twice.
IdempLedgr holds the money and keeps asking the bank. It refunds only when the bank itself
gives a final “declined”.

I sent the same 20 payments through both kinds of ledger while every bank reply was lost.
You can repeat this in the demo under **Why it matters**.

| Ledger | Money lost |
| --- | ---: |
| Simple ledger that refunds on timeout, written for this comparison | **₹700** |
| IdempLedgr | **₹0** |

## Results

| What I checked | Result |
| --- | --- |
| Automated tests, with a real PostgreSQL database | 115 passed |
| 100 copies of one payment sent at the same time | Charged once |
| Random crashes, outages and lost messages between two simulated banks | 1,000 runs, 30,675 payments, 0 rule violations |
| Ledger process killed during a burst of payments | Every accepted payment recovered |
| One of two ledger copies stopped during 60 payments | All 60 paid, each charged once |
| Load test on a laptop | 1,000 of 1,000 payments settled, no failed requests |
| Retries during a simulated three-day bank outage | Cut from 51,839 to 868 |
| Both payment designs, model-checked in TLA+ | No rule broken in the safe models. The unsafe refund was caught |

The [evidence page](docs/evidence.md) has the commands, hardware and failed attempts behind these numbers.

## Try it in two minutes

1. Open the [live demo](https://idempledgr.onrender.com), choose **Customer** and log in. The password is filled in.
2. Set **Bank connection** to **Replies lost** and send ₹35. The money is held, not refunded.
3. Set the connection back to **Online**. The payment finishes, and you are charged once.
4. Open **Why it matters** and run the comparison.

| Login | Password | Can do |
| --- | --- | --- |
| `customer` | `customer-demo` | Send money and follow each payment |
| `operator` | `operator-demo` | Watch the ledger and upload the bank’s signed files |
| `reviewer` | `reviewer-demo` | Approve refunds that a bank file asks for |

Everyone shares these accounts, so don’t enter real details.

## Architecture

```mermaid
flowchart LR
    browser["Web app<br/>customer, operator, reviewer"]
    subgraph ledger["Ledger · Spring Boot"]
        api["Payment API<br/>login, roles, request limits"]
        outbox["Outbox workers<br/>send payments to the bank"]
        resolver["Resolver<br/>asks again after silence"]
        files["Bank file import<br/>checks the bank’s signature"]
    end
    db[("PostgreSQL<br/>payments, ledger entries, outbox")]
    link["Toxiproxy<br/>breaks the connection on purpose"]
    bank["Simulated bank<br/>Spring Boot"]
    redis[("Redis, optional<br/>request limits, cached overview")]
    metrics["Prometheus and Grafana"]

    browser --> api
    api --> db
    outbox <--> db
    resolver <--> db
    files --> db
    outbox --> link
    resolver --> link
    link <--> bank
    bank -. "signed daily file, uploaded by an operator" .-> files
    api -.-> redis
    metrics -.-> ledger
```

The debit, the ledger entries, the payment and the message to the bank are saved in **one
database transaction**. A crash can’t leave a payment half done.

Read [how a payment moves through the system](docs/architecture.md).

## Workflows

### What can happen to a payment

```mermaid
stateDiagram-v2
    [*] --> Held: customer pays
    Held --> Paid: bank says credited
    Held --> Refunded: bank says declined
    Held --> Unknown: bank is silent
    Unknown --> Unknown: ask again, wait longer each time
    Unknown --> Paid: bank says credited
    Unknown --> Refunded: bank says declined
    Paid --> [*]
    Refunded --> [*]
```

Silence alone never causes a refund. Only a “declined” from the bank does.

### When the bank’s reply is lost

```mermaid
sequenceDiagram
    actor C as Customer
    participant L as Ledger
    participant D as PostgreSQL
    participant B as Bank
    C->>L: Pay ₹35, with a unique key
    L->>D: Hold ₹35 and queue the payment, in one transaction
    L-->>C: Accepted
    L->>B: Credit ₹35, payment ID 123
    B->>B: Pays the shop
    B--xL: The reply is lost
    L->>D: Mark as unknown and keep the money held
    C->>L: Presses Pay again, same key
    L-->>C: Same payment, no second charge
    L->>B: What happened to payment 123?
    B-->>L: Credited
    L->>D: Mark as paid
```

If the bank has no record, the ledger sends the **same payment ID** again. The bank keeps one answer per ID, so this can’t pay twice.

### When a bank file asks for a refund

```mermaid
flowchart TB
    file["Operator uploads<br/>the bank’s file"] --> signed{"Signed by<br/>the bank?"}
    signed -->|No| refused["Whole file refused"]
    signed -->|"Yes, credited"| paid["Paid"]
    signed -->|"Yes, declined"| second["A different person<br/>must approve"]
    second --> ask{"Ledger asks<br/>the bank again"}
    ask -->|Declined| refund["Refunded"]
    ask -->|Credited| paid
    ask -->|Silent| held["Money stays held"]
```

### Watch each workflow

These are short recordings with captions and no sound.

| User | Recordings |
| --- | --- |
| Customer | [Normal payment](docs/videos/01-customer-normal-payment.mp4) · [Lost reply](docs/videos/02-customer-lost-reply.mp4) · [Bank offline](docs/videos/03-customer-bank-offline.mp4) · [Declined and refunded](docs/videos/04-customer-declined-refund.mp4) · [Pay pressed twice](docs/videos/05-customer-pay-twice.mp4) · [Not enough money](docs/videos/06-customer-not-enough-money.mp4) |
| Bank operator | [Watch the ledger](docs/videos/07-operator-overview.mp4) · [Upload the real bank file](docs/videos/08-operator-real-bank-file.mp4) · [Fake file refused](docs/videos/09-operator-fake-file-refused.mp4) |
| Reviewer | [Approve a refund](docs/videos/10-reviewer-approve-refund.mp4) · [Close a conflict](docs/videos/13-reviewer-close-conflict.mp4) |
| Everyone | [Guided demo](docs/videos/11-guided-demo.mp4) · [₹700 lost against ₹0](docs/videos/12-why-it-matters-comparison.mp4) |
| Two-bank simulation | [Normal](docs/videos/14-two-banks-normal.mp4) · [Lost reply](docs/videos/15-two-banks-lost-reply.mp4) · [Sent twice](docs/videos/16-two-banks-sent-twice.mp4) · [Bank crash](docs/videos/17-two-banks-bank-crash.mp4) · [Late payment](docs/videos/18-two-banks-late-payment.mp4) · [Three-day outage](docs/videos/19-two-banks-three-day-outage.mp4) · [Unsafe refund](docs/videos/20-two-banks-unsafe-refund.mp4) |

## Screens

| Customer: where is my money? | Everyone: why it matters |
| --- | --- |
| ![A ₹35 payment held safely while the bank is silent](docs/images/held-payment.png) | ![The simple ledger lost ₹700 and IdempLedgr lost ₹0](docs/images/comparison.png) |
| **Operator: a fake bank file is refused** | **Reviewer: a second person approves refunds** |
| ![An edited bank file refused because the signature does not match](docs/images/fake-file-refused.png) | ![Refunds waiting for the reviewer’s approval](docs/images/approval.png) |

<details>
<summary>Operator: ledger overview</summary>

![Totals and recent payments, with all ledger checks passed](docs/images/operator-overview.png)

</details>

## Tech stack

| Tool | What it does here |
| --- | --- |
| Java 25, Spring Boot 4.2 | Payment API, background workers and the simulated bank |
| PostgreSQL 18, Flyway | Balances, double-entry ledger, job queue and database rules |
| HTML, CSS, JavaScript | The web app, with no framework |
| Redis 8 | Shares request limits between ledger copies. It never holds balances or payments |
| TLA+ | Checks the payment design for unsafe steps before trusting the code |
| JUnit, Testcontainers | Tests against real PostgreSQL and Redis |
| Toxiproxy, k6 | Breaks the network on purpose, and measures load |
| Prometheus, Grafana | Metrics and a dashboard |
| Docker, Caddy, GitHub Actions, Render | Packaging, load balancing, automatic checks and the live demo |

## Design choices

| Choice | Why | Cost |
| --- | --- | --- |
| Hold the money when the bank is silent | A wrong refund pays twice | A customer may wait until the bank answers |
| One unique key per payment | Retries and double clicks are charged once | Clients must keep and resend the key |
| PostgreSQL as the job queue | The payment and its job are saved together, with no second system to keep in step | The database limits how fast payments settle |
| Bank files need a signature, and refunds need a second person | A stolen operator login can’t refund money | Refunds from files take longer |
| Finished payments are sealed | Ledger checks read totals instead of all history | A full audit still runs every hour |

## Run it yourself

You need Docker Desktop.

```sh
git clone https://github.com/aniket889999/IdempLedgr.git
cd IdempLedgr
docker compose up --build --wait
```

Open [http://localhost:8080](http://localhost:8080). Grafana is at [http://localhost:3000/d/idempledgr](http://localhost:3000/d/idempledgr).

| Command | What it does | Needs |
| --- | --- | --- |
| `./mvnw test` | Runs all 115 tests | Java 25, Docker |
| `./check-model.sh` | Model-checks the ledger’s design | Java 25 |
| `./run.sh demo` | Opens the two-bank demo on port 8090 | Java 25 |
| `./run.sh chaos 1000` | Runs 1,000 random failure simulations | Java 25 |
| `docker compose run --rm --build k6` | Runs the load test against the running app | Docker |

To put it online, use the [Render setup](deploy/render/README.md) or the [EC2 setup](deploy/ec2/README.md).

## Project structure

```text
src/main/java/dev/idempledgr/
  payment/  ledger/       Payment API and the only code that moves money
  outbox/  resolver/      Sends payments, and asks again after silence
  settlement/  review/    Signed bank files, approvals and conflicts
  demo/  shared/          Demo logins, request limits and cache
  interbank/              Separate two-bank simulation in plain Java
src/main/java/dev/idempledgrbank/   The simulated bank
src/main/resources/static/          Web app
model/  spec/             TLA+ models
load/  monitoring/        Load test and dashboards
deploy/                   Render and EC2 setups
```

## Documentation

| Page | Read it for |
| --- | --- |
| [Guide](docs/guide.md) | Every command, API response and setting |
| [Architecture](docs/architecture.md) | How each part works and fails |
| [Evidence](docs/evidence.md) | Test results, measurements and what went wrong |
| [Project status](STATUS.md) | What is finished |

## Limits

- This is a prototype. It is not connected to UPI, NPCI or any real bank.
- A payment stays held for as long as the bank gives no final answer.
- The ledger trusts a final answer from the bank. If the bank later contradicts itself, the
  ledger flags it but can’t take the money back.
- TLA+ checked small versions of the design, with up to two payments. The Java code is tested separately.
- The live demo runs one ledger copy on a free server and clears its payments at every restart.
  The two-copy EC2 setup was tested on a laptop, not on a real EC2 server.

## Author

**Aniket Panchal** · B.Tech Computer Science student, Pune · [GitHub](https://github.com/aniket889999)

I supplied the design and build plan. AI coding assistants helped with the implementation, tests and documentation. See the [AI disclosure](AI_DISCLOSURE.md).
