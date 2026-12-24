# Step 7 load test

Run on **24 December 2026 at 23:22 IST** from source commit
`22f6dfb843c45d20b248601cd29a73d0cfc458bc`.

- Apple M4, 10 cores, 16 GiB RAM, macOS 27.2.1.
- Java 25.0.1 ran the ledger and simulator on the Mac. Docker Desktop 29.9.3
  ran PostgreSQL 18.7, Toxiproxy, Prometheus, Grafana, and k6 1.3.0 on the same
  machine. Docker reported 10 CPUs and 7.75 GiB of memory.
- k6 shared 1,000 iterations across 20 virtual users. Requests used distinct
  idempotency keys, ten funded demo accounts, and 25 paise per payment.
  The bank link was online throughout the benchmark.

| Observed metric | Result |
| --- | ---: |
| Payment submissions | 1,000 |
| Accepted payments | 1,000 |
| Accepted payments per second | 636.26 |
| Payment POST p95 latency | 49.08 ms |
| HTTP failures | 0 |
| k6 checks passed | 1,001 of 1,001 |
| k6 run duration | 1.572 s |

The POST measurements cover the payment API up to its commit acknowledgement.
All 1,000 payments later reached `PAID`. The ledger total was
10,000,000 paise both before and after the run, with zero invariant violations.

In a separate recovery check on this stack, a payment became `UNKNOWN` while
Toxiproxy disconnected the bank. It reached `PAID` 2.38 seconds after the
connection was restored. This measurement covers one recovery.
