# Project status

**The planned build is complete, and the [live demo](https://idempledgr.onrender.com) is online.**

Last updated 27 December 2026. The banks, network, and money are simulated.

## Done

| Work | Where |
| --- | --- |
| Payment ledger with retries, bank files, operator approval, and the web app | [README](README.md) |
| Two simulated banks and a switch, with crash recovery | [`interbank`](src/main/java/dev/idempledgr/interbank) |
| A timeout becomes unknown, and late credits are refused | [`PaymentSwitch.java`](src/main/java/dev/idempledgr/interbank/PaymentSwitch.java), [`Bank.java`](src/main/java/dev/idempledgr/interbank/Bank.java) |
| RBI refund deadlines, then ₹100 a day | [`RefundDeadline.java`](src/main/java/dev/idempledgr/interbank/RefundDeadline.java) |
| Live failure demo in the browser | `./run.sh demo` |
| Two ledger copies with Redis, request limits, and cookie logins | [`shared`](src/main/java/dev/idempledgr/shared), [EC2 setup](deploy/ec2/README.md) |
| Public demo on Render’s free plan | [Render setup](deploy/render/README.md) |
| Recordings of 20 workflows | [`docs/videos`](docs/videos) |
| Maven build, JUnit 5 tests, and GitHub Actions | [`ci.yml`](.github/workflows/ci.yml) |

The [evidence page](docs/evidence.md) records 115 tests, 1,000 chaos runs,
and both TLA+ model checks.

## Task tracking

Tasks 4 to 7 are for the interbank module. The main ledger already has retry backoff,
a limit on waiting payments, and a k6 load test.

| Task | Who | Status |
| --- | --- | --- |
| 4. Exponential retries and a request limit per bank | ChatGPT | Done. A simulated three-day outage took 868 retries, down from 51,839. All 98 tests, 1,000 chaos runs, and both model checks passed. |
| 6. Performance benchmark in real time | ChatGPT | Done. Five trials measured 37.506 settlements/s and a 995.416 ms median rebuild of 100,000 payments. All four checks passed, including the isolated Maven rerun. |
| 7. Drunix record of final results | ChatGPT | Done. Five fake-chain tests passed. Both peers on the local Drunix sample confirmed one simulated payment. The chain accepted a repeat and rejected a conflicting result. |
| 8. Recruiter README and measured evidence | ChatGPT | Done. All 103 tests, 1,000 chaos runs, both model checks, and Compose validation passed locally. |
| Review and merge each branch | Aniket | Done. |
| Record each workflow | Aniket | Done. See [`docs/videos`](docs/videos). |

Tasks 4 and 7 connect through `RetryPolicy` and `FinalityListener`.

## Run everything

You need Java 25. The app and `./mvnw test` also need Docker.

| Command | What it does |
| --- | --- |
| `docker compose up --build --wait` | The main app at http://localhost:8080 |
| `./run.sh demo` | The interbank demo at http://localhost:8090 |
| `./mvnw test` | All 115 tests |
| `./run.sh test` | All 42 interbank tests |
| `./run.sh chaos 1000` | 1,000 random failure runs |
| `./run.sh bench` | Real-time file-backed benchmark |
| `./run.sh drunix queue\|publish <run-directory>` | Optional Drunix outbox |
| `./run.sh model` | The interbank TLA+ checks |
| `./check-model.sh` | The main ledger’s TLA+ checks |

## Rules for every change

1. A timeout never causes a refund.
2. The interbank journal is written before any reply.
3. Only `Bank.java` moves money between the simulated banks, and only
   `LedgerPostings.java` moves money in the main ledger.
4. All tests, chaos runs, and model checks must pass before a merge.
