# IdempLedgr evidence

## TLA+ actions and Java tests

The table maps each action in `Next` to the closest Java path. The model uses a
single sender, a single receiver, two payment keys, one client retry per key, and
at most two credit sends per payment. Java can retry more times with the same
bank reference. The tests exercise specific Java and PostgreSQL cases.

| TLA+ action | Java behavior | Test that covers it | Model scope |
| --- | --- | --- | --- |
| `Accept` | `PaymentService.submit` locks the balance and commits the hold, payment, and outbox record together using `LedgerPostings.hold`. | `PaymentApiTest.oneThousandConcurrentPaymentsConserveMoneyAndNeverOverdraw` and `HardCrashRecoveryTest.killsLedgerDuringPaymentBurstAndRecoversEveryAcknowledgedPayment` | Models the whole commit as one action. SQL row locks and transaction rollback are outside the model. |
| `RetryClient` | `PaymentService.replay` returns the saved payment for the same idempotency key and request body. | `PaymentApiTest.oneHundredConcurrentRetriesDebitOnceAndReturnOnePaymentId` | Models one retry with the same amount. Request hashes, changed bodies, and multiple concurrent client retries are outside the model. |
| `SendCredit` | `OutboxWorker.dispatchNext` calls `BankClient.sendCredit`. `UnknownPaymentResolver.resolveNext` can resend with the same reference. | `OutboxDeliveryTest.expiredClaimResendsTheSameReferenceAfterAnInterruptedDispatch` and `resolverResendsSameCreditAfterNotFound` | Limits each payment to two sends. Worker leases, claim tokens, parallel workers, and repeated resends are outside the model. |
| `DropCredit` | `BankClient.send` handles a transport failure or missing reply. In the simulator, `BankSimulatorController.credit` with `SILENT_BEFORE_CREDIT` leaves no bank record. | `OutboxDeliveryTest.silenceBeforeCreditDoesNotRefundEvenWhenStatusHasNoRecord` | Models a request disappearing in transit. It abstracts away transport errors and time spent waiting. |
| `BankReceivesCredit` | `BankCreditStore.record` saves the first final answer for the reference. A credit is represented by that saved row. | `OutboxDeliveryTest.bankCreditSettlesTheHoldAndKeepsTheRawReply` and `HardCrashRecoveryTest.killsLedgerAfterBankCreditBeforeReplyAndRecoversWithoutSecondCredit` | Assumes the final answer and credit are durable together. There is no separate bank ledger, payout rail, or contradictory bank outcome. |
| `TimeOut` | `BankClient.send` returns without a final answer. `PaymentOutcomes.apply` leaves funds held and records `UNKNOWN`. | `OutboxDeliveryTest.lostReplyAfterCreditLeavesTheMoneyHeld` and `aLateCreditCanArriveAfterTheSenderTimesOut` | Models the state change directly. Elapsed time, backoff, and the review timer are outside the model. |
| `ObserveNotFound` | `BankCreditStore.status` returns `NOT_FOUND` when it has no record. `UnknownPaymentResolver.resolveNext` resends the same credit and preserves the hold if the resend remains inconclusive. | `OutboxDeliveryTest.lateCreditAfterNotFoundNeverRefunds` and `resolverResendsSameCreditAfterNotFound` | Splits the lookup and resend into separate actions. Poll schedules and repeated inconclusive lookups are outside the model. |
| `ApplyFinalReply` | `OutboxStore.complete` and `ResolutionStore.complete` call `PaymentOutcomes.apply` to settle a credit or refund a final decline. | `OutboxDeliveryTest.resolverConfirmsCreditAfterTheReplyWasLost` and `resolverRefundsOnceAfterAnExplicitFinalDecline` | Assumes a single stable final answer. Settlement CSV imports, duplicate files, and conflicts are outside the model. |

`Init` sets up the bounded example. The model permits stuttering, which means the
state can stay the same during a step. There is no corresponding Java method for
either abstraction. `SettlementImporter.importLine` is exercised by settlement
tests such as `OutboxDeliveryTest.settlementFileConfirmsAnUnknownCreditAndReplayMovesNoMoney`
and `absentMalformedOrContradictoryFileAnswersLeaveFundsHeld`.

`EventuallyResolved` starts to apply once the bank has a final answer for an
unresolved payment. It assumes the ledger eventually applies that answer. A
payment may remain `UNKNOWN` while the bank has no final answer.

The two [hard-crash tests](../src/test/java/dev/idempledgr/recovery/HardCrashRecoveryTest.java)
run the ledger in a child process. The burst case holds an account lock so some
requests remain in flight while others return `201`. The other case waits for
bank credit while the simulator delays and drops its reply. Both cases kill the
ledger process and restart on the same database. They check one hold, one bank
credit, no refund, and money conservation for the recovered payments.

## Recorded results

| Date | Source | Hardware | Command | Result | Acceptance rate | Time to settle |
| --- | --- | --- | --- | --- | --- | --- |
| 24 Dec 2026 | `22f6dfb` | Apple M4, 10 cores, 16 GiB, macOS | `docker run --rm -i grafana/k6:1.3.0 run --quiet -e BASE_URL=http://host.docker.internal:8080 - < load/payments.js` | 1,000 accepted, zero HTTP failures, 49.08 ms POST p95. All later reached `PAID`. | 636.26/s | This run did not record a settlement distribution. |
| 26 Dec 2026 | `1560e45` | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh` | Safe model checked 10,692 distinct states in 1 second. The broken model reached its expected violation in six states. | — | — |
| 26 Dec 2026 | `1560e45` | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `docker compose run --rm --build k6` | 1,000 accepted and settled, zero HTTP failures, 85.60 ms POST p95. | 526.59/s | 10.814 s median, 13.259 s p95, 13.454 s slowest. |
| 26 Dec 2026 | `1560e45` | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `docker compose run --rm k6` with the bank link offline | Expected exit `99`. The API accepted 1,000 payments and the run observed zero settlements before its timeout. | — | The 30-second settlement wait expired. |
| 26 Dec 2026 | `1560e45` | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./mvnw -Dtest=HardCrashRecoveryTest test`, five runs | Both hard-crash cases passed in each run. See the durations below. | — | — |
| 26 Dec 2026 | `1560e45` | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./mvnw test` | 51 tests, zero failures, errors, or skips. | — | — |

The [original load report](../load/results.md) records the setup and a separate
single-payment outage recovery in 2.38 seconds after reconnect. The current k6
script also measures time from the payment row timestamp to the final `SETTLE`
posting timestamp. It waits up to 30 seconds after each virtual user's last POST
for its accepted payments to leave `PENDING` or `UNKNOWN`. A timeout or any final
state other than `PAID` fails the online-bank workload. Acceptance rate uses the
window from the first POST start to the last HTTP `201`. Status polling can
overlap the tail of the POST window. PostgreSQL transaction timestamps provide
the settlement measurement. The 26 December run used a fresh, isolated Compose
project with its own host ports. The measured rates apply to each run's setup.

### Hard-crash repetitions

All five runs exited `0`. The time column is Surefire's duration for the two-test
class. Each burst recovered all 12 acknowledged payments to `PAID` and showed
six interrupted requests. Each lost-reply case preserved the original bank
credit and recovered to `PAID` without a second credit.

| Run | Tests | Failures | Errors | Skips | Time |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1 | 2 | 0 | 0 | 0 | 36.80 s |
| 2 | 2 | 0 | 0 | 0 | 34.22 s |
| 3 | 2 | 0 | 0 | 0 | 32.74 s |
| 4 | 2 | 0 | 0 | 0 | 31.09 s |
| 5 | 2 | 0 | 0 | 0 | 28.92 s |

## What this prototype does not do

- It uses synthetic accounts and a simulated bank. It has no connection to a
  real bank, UPI, or NPCI.
- `X-Client-Id` is a caller identifier for this demo. It provides no login or
  verified identity.
- The 24-hour review timer flags a payment for review. RBI's T+1 obligations
  are outside the scope of this timer and prototype.
