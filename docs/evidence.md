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

## Additional Java tests after the merge

| Behavior | Test | What it checks |
| --- | --- | --- |
| Account ownership | `PaymentApiTest.aClientCannotDebitOrReadAnotherClientsAccount` | The owner can submit a payment and read the statement. Another client gets `404` for both. |
| Operator tokens | `OutboxDeliveryTest.operatorEndpointsRefuseMissingAndWrongTokens` | Settlement upload and review reject unauthorized calls with `401`. Held money stays held. |
| Client tokens | `PaymentApiTest.missingWrongAndRevokedTokensAreRefusedAndMoveNoMoney` | Missing, wrong, expired, and revoked tokens get `401`. Only an operator with the `CLIENTS` role can issue and revoke a token. |
| Signed settlement files | `OutboxDeliveryTest.aFileTheBankDidNotSignMovesNoMoney`, `theBanksOwnSignedExportSettlesAPaymentWhileItsRepliesAreUnavailable`, and `aLedgerWithoutTheBanksKeyRefusesEverySettlementFile` | Edited files, missing signatures, and another key’s signature are refused and the money stays held. The bank’s own export settles the payment once while the bank is unreachable. |
| Demo sign-in and roles | `DemoObservabilityTest.signingInNeedsThePasswordAndEachRoleSeesOnlyItsOwnPages` | Wrong passwords and missing tokens get `401`. The customer sees only one account, and an operator cannot approve a decline. |
| Decline approval | `OutboxDeliveryTest.settlementFileRefundsOnlyTheRecordedFinalDeclineAndOnlyOnce`, `aWrongDeclineFileCannotRefundWhenTheBankSaysCredited`, and `approvalIsRefusedUnlessTheBankConfirmsTheDecline` | The uploader cannot approve. A second operator’s approval refunds only on a live bank `DECLINED`. `NOT_FOUND` and silence keep the money held. |
| Ledger comparison and payment story | `LedgerComparisonTest.onlyTheLedgerThatRefundsOnTimeoutPaysTwiceWhenBankRepliesAreLost` | With bank replies lost through Toxiproxy, the simple ledger refunds 20 payments that the bank credited. IdempLedgr settles all 20 and refunds none. The payment story explains the wait to its owner only. |
| Queue limit | `PaymentApiTest.aFullQueueRefusesNewPaymentsButStillAnswersRetries` | A full queue gives new payments `503` without a debit. A retry of an accepted payment still returns it. |
| Sealed audits | `DemoObservabilityTest.sealedPaymentsLeaveTheLiveCheckButStayInItsTotalsAndTheFullAudit` and `anIncompletePaymentIsNeverSealed` | Sealing changes no totals. Wrong sealed totals and damaged payments are both reported. |
| Database outage | `OutboxDeliveryTest.aDatabaseOutageAnswersQuicklyAndTheSameKeyWorksAfterwards` | A stalled database gives `503` quickly. The same key creates one payment after recovery. |
| Read-only review | `OutboxDeliveryTest.reviewListsOverduePaymentsWithTheirBankReplies` | Review includes the overdue payment, reason, check count, and saved `NOT_FOUND` reply. The payment remains held. |
| Contradictory bank answers | `OutboxDeliveryTest.creditAfterAWrongBankDeclineIsRecordedAndCanBeClosed` | The bank answers `DECLINED`, and a later `CREDITED` reply or CSV exposes the conflict. Closing it needs an operator and a note, and moves no money. |
| Parallel outbox workers | `OutboxDeliveryTest.aSilentBankDoesNotMakePaymentsWaitForEachOther` | Eight payments reach `UNKNOWN` within the same four-second wait even though replies are dropped. Each reference has one bank credit. |

The ownership checks, operator tokens, review queue, and conflict records are
Java and PostgreSQL behavior outside the TLA+ model.

The isolated Compose rehearsal found an ownership edge case. A fresh request
against another client’s account returned `404`, but reusing one of the caller’s
existing idempotency keys returned `422` through the request mismatch check.
Neither request moved money. Ownership is now checked first, so both return
`404`. `PaymentApiTest.reusingAKeyWithAnotherClientsAccountReturns404AndMovesNoMoney`
failed before the fix and passes after it.

## Recorded results

| Date | Source | Hardware | Command | Result | Acceptance rate | Time to settle |
| --- | --- | --- | --- | --- | --- | --- |
| 24 Dec 2026 | `22f6dfb` | Apple M4, 10 cores, 16 GiB, macOS | `docker run --rm -i grafana/k6:1.3.0 run --quiet -e BASE_URL=http://host.docker.internal:8080 - < load/payments.js` | 1,000 accepted, zero HTTP failures, 49.08 ms POST p95. All later reached `PAID`. | 636.26/s | This run did not record a settlement distribution. |
| 26 Dec 2026 | `1560e45` (before merge) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh` | Safe model checked 10,692 distinct states in 1 second. The broken model reached its expected violation in six states. | — | — |
| 26 Dec 2026 | `1560e45` (before merge) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `docker compose run --rm --build k6` | 1,000 accepted and settled, zero HTTP failures, 85.60 ms POST p95. | 526.59/s | 10.814 s median, 13.259 s p95, 13.454 s slowest. |
| 26 Dec 2026 | `1560e45` (before merge) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `docker compose run --rm k6` with the bank link offline | Expected exit `99`. The API accepted 1,000 payments and the run observed zero settlements before its timeout. | — | The 30-second settlement wait expired. |
| 26 Dec 2026 | `1560e45` (before merge) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./mvnw -Dtest=HardCrashRecoveryTest test`, five runs | Both hard-crash cases passed in each run. See the durations below. | — | — |
| 26 Dec 2026 | `1560e45` (before merge) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./mvnw test` | 51 tests, zero failures, errors, or skips. | — | — |
| 26 Dec 2026 | `345b163` (merged) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh` | Safe model checked 10,692 distinct states in 1 second. The broken model reached the expected `NeverPaidAndRefunded` violation in six states. | — | — |
| 26 Dec 2026 | `345b163` (merged) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./mvnw test` | 56 tests, zero failures, errors, or skips. Both hard-crash cases passed. | — | — |
| 26 Dec 2026 | `345b163` (merged) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `docker compose run --rm --build k6` | 1,000 accepted and settled, zero HTTP failures, 69.34 ms POST p95. | 552.79/s | 4.991 s median, 6.419 s p95, 6.458 s slowest. |
| 26 Dec 2026 | `e48f943` (ownership fix) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./mvnw surefire:test -Dtest=…`, run as two parallel halves | 57 tests, zero failures, errors, or skips. Both hard-crash cases passed. | — | — |
| 26 Dec 2026 | Limitation fixes (migration V6) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh` and `./mvnw surefire:test -Dtest=…`, as two parallel halves | Both model checks behaved as expected. 64 tests, zero failures, errors, or skips. | — | — |
| 26 Dec 2026 | Remaining limitations (migration V7) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh` and `./mvnw surefire:test -Dtest=…`, as three parallel parts | Both model checks behaved as expected. 65 tests, zero failures, errors, or skips. | — | — |
| 26 Dec 2026 | Remaining limitations (migration V7) | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | 25 seconds of load with 20 users while bank replies were blocked | 5,221 payments accepted, then new ones got `503`. A retry of an accepted payment still returned `200`. The ledger stayed healthy. | — | All settled within 7 s of the bank’s return. |
| 26 Dec 2026 | Ledger comparison and payment story | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh` and `./mvnw surefire:test -Dtest=…`, as three parallel parts | Both model checks behaved as expected. 66 tests, zero failures, errors, or skips. | — | — |
| 26 Dec 2026 | Signed settlement files | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./mvnw surefire:test -Dtest=…`, in parallel parts | 69 tests passed. `oneThousandConcurrentPaymentsConserveMoneyAndNeverOverdraw` first got `503` while five heavy jobs shared the machine, because the database pool had no free connection within 2 seconds. `PaymentApiTest` then passed three times on its own. | — | — |
| 26 Dec 2026 | App with sign-in and roles | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh` and `./mvnw surefire:test -Dtest=…`, in parallel parts | Both model checks behaved as expected. 70 tests, zero failures, errors, or skips. | — | — |
| 26 Dec 2026 | Interbank module | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./check-model.sh`, `./run.sh test`, and `./mvnw surefire:test -Dtest=…`, in parallel parts | Both ledger model checks behaved as expected. 94 tests, zero failures, errors, or skips: 70 for the ledger and 24 for the module. | — | — |
| 26 Dec 2026 | Interbank module | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./run.sh model` | Two payments: 2,752,665 distinct states, no error. One payment, including that every payment finishes: 1,763 distinct states, no error. Refund on timeout reached the expected `NeverPaidAndRefunded` violation. | — | — |
| 26 Dec 2026 | Interbank module | Apple M4, 10 cores, 16 GiB, macOS 27.2.1 | `./run.sh chaos 1000` | 1,000 runs with 30,675 payments, 3,097 crashes, and 2,903 outages. All runs correct. With refund on timeout, 954 of 1,000 runs broke the rules. | — | — |

The [original load report](../load/results.md) records the setup and a separate
single-payment outage recovery in 2.38 seconds after reconnect. The current k6
script also measures time from the payment row timestamp to the final `SETTLE`
posting timestamp. It waits up to 30 seconds after each virtual user's last POST
for its accepted payments to leave `PENDING` or `UNKNOWN`. A timeout or any final
state other than `PAID` fails the online-bank workload. Acceptance rate uses the
window from the first POST start to the last HTTP `201`. Status polling can
overlap the tail of the POST window. PostgreSQL transaction timestamps provide
the settlement measurement. Each 26 December online run used a fresh, isolated
Compose project with its own host ports. The measured rates apply to each run's
setup.

### Before and after the limitation fixes

These runs compare `fe7f723` with the fixes on the same Mac, on battery power
and with other apps open, so expect the numbers to vary between runs.

| Measurement | Before | After |
| --- | ---: | ---: |
| `/invariants` with 228,826 and 204,004 payments | 1,929 ms | 6 ms |
| Payment request while PostgreSQL is stopped | `500` after 30 s | `503` after 2.0 s |
| Ten-second load, three alternating runs: payments fully settled per second | 215, 410, 466 | 728, 502, 555 |
| Same runs: time to clear the backlog afterwards | 9.7 s, 21.4 s, 16.7 s | 2.4 s, 2.9 s, 2.8 s |
| k6, three alternating runs: settlement p95 | 1.39 s, 1.32 s, 1.35 s | 1.07 s, 1.15 s, 0.57 s |
| k6, same runs: acceptance rate | 1,754/s, 1,916/s, 1,548/s | 608/s, 1,122/s, 702/s |
| k6, same runs: POST p95 | 19 ms, 18 ms, 26 ms | 62 ms, 35 ms, 57 ms |

The fixes trade peak acceptance speed for faster settlement, because settlement
now runs alongside new payments and shares the same database. The health check
reads 6 ms after the planner statistics refresh. It took 120 ms just after
200,000 seeded payments were sealed in 39.7 seconds.

### Hard-crash repetitions before merge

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

### Merged demo rehearsal

With downstream bank replies blocked, the simulator showed `CREDITED` while
the ledger showed `UNKNOWN` with 3,500 paise held. Restoring replies changed
that same payment to `PAID`. Its reference appeared once in the bank’s CSV.

For the last recorded scene, a different payment was `UNKNOWN` in the ledger
and `CREDITED` at the simulator. At that version, uploading a wrong `DECLINED` row returned
`RESOLVED` and refunded it. Uploading the genuine `CREDITED` row then returned
`FINAL_ANSWER_CONFLICT`, recorded one affected reference, and made the ledger
unhealthy. The UI showed the conflict under **Needs review**. A second operator
must now approve such a row, and the file needs the bank’s signature. The current
[demo script](demo-script.md) shows a false `CREDITED` file being refused.

## Interbank retry and benchmark evidence

The same single-payment scenario cuts the payee bank link for three virtual
days. The switch made 51,839 retries at a fixed five-second gap and 868 with
seeded exponential backoff. Both runs stayed `CREDIT_UNKNOWN` during the
outage. The bank confirmed the void after reconnection and permitted a
refund. The default queue paces each bank to at most 100 requests per second
and gives first debits and credits priority. A test held 1,000 payments and
checked the limit before and after reconnection. All 1,000 resolved.

`./run.sh bench` measures elapsed time with `System.nanoTime`. Each of five
trials warms up with 100 payments and measures 500 sequential settlements using
the normal `Journal.file` path. Each append calls `force(false)` before the
record can take effect. The benchmark does not measure the virtual clock or
the Spring Boot/PostgreSQL service.

For replay, the simulator completes 100,000 payments in memory and exports
their actual checksummed journal records to files as an untimed fixture. The
benchmark warms the replay once, then measures five file opens and rebuilds.
It verifies the reconstructed payment count and bank books after each timed
interval. A separate probe times `force(false)` after writing a 128-byte
record, with 100 warm-up calls and 1,000 timed calls in each trial.

Measured on 26 December 2026 with an Apple M4, 10 cores, 16 GiB RAM,
macOS 27.2.1, Oracle JDK 25.0.1+8-LTS-27, and an internal APFS solid-state disk.
Each median and range summarizes five trials on this machine.

| Real-time measurement | Median | Range |
| --- | ---: | ---: |
| Settled payments per second | 37.506 | 34.965–37.631 |
| Payment p50 | 26.996 ms | 26.958–27.963 ms |
| Payment p95 | 29.092 ms | 28.082–35.013 ms |
| Payment p99 | 34.969 ms | 32.813–40.961 ms |
| Open and rebuild journals for 100,000 payments | 995.416 ms | 918.303–2,126.881 ms |
| Mean time for one `force(false)` after an append | 3.770 ms | 3.212–3.824 ms |

`./run.sh chaos 1000` used seeds 1–1,000 and accepted 30,675 simulated payments.
It ran 3,097 crash injections and 2,903 network outage injections. The
network counted 15,574,002 lost packets and injected 2,169,360 duplicate
packets. The banks blocked 6,610 repeated debit, credit, or refund postings.
All runs finished with zero rule violations. The network counts include
packets dropped during simulated outages and node crashes, and are separate
from the count of duplicate money movements the banks blocked.

**Group commit proposal.** Collect a bounded batch of journal records and call
one disk sync for the batch. Keep the new state and replies private until that
sync completes, then publish the effects in journal order. A failed sync must
release no reply. Add process-kill tests before and after the batch sync and
check that replays remain idempotent. This change needs approval before
implementation.

## Drunix finality evidence

Five outbox tests use a fake chain. They cover an outage and catch-up, a lost
acknowledgement and repeated announcement, a conflicting result saved for
review, a restart with a full outbox, and a crash before the outbox has flushed.
The last case rebuilds the missing outbox entry from the switch journal.

The live rehearsal used the local Drunix sample at `8090e0c` with native host
tools and the published Linux AMD64 peers. The bundled Java asset test failed
to compile because its mock `close()` declares an exception the shim no
longer allows. A separate minimal Java contract deployed to both organizations.
The sample could not pull the configured Java image, and Docker reported
`No such image` when it tried to start the generated chaincode image.
The rehearsal used the public Fabric 2.5 Java runtime and built the images
for the two sample peers explicitly.

The first smoke transaction used a plain-text value. Both committing peers
rejected it with `invalid input syntax for type json (SQLSTATE 22P02)`.
The finality contract stores a JSON object with the result and evidence HMAC.
The full payment evidence stays in the local journals.

On a fresh sample channel, both committing peers committed block 9. The block
decoded to the minimal Java contract's write of `{"value":"pong"}`. The lite
peers timed out when the CLI waited for an event. The finality publisher checks
the stored result from both lite peers before acknowledging the outbox record.
A fake peer CLI run checked both read paths and the conflict exit code.

The first deployment stopped at `checkcommitreadiness` with
`dial tcp [::1]:7061: connect: connection refused`. Docker Desktop returned
HTTP 500 and reported a full disk. After disk space recovered, the test resumed
on the same channel. Both organizations approved and committed the finality
contract with `AND('Org1MSP.peer','Org2MSP.peer')`.

On 26 December 2026, both peers confirmed one simulated payment. The repeat
submission preserved the first record. The conflicting `REFUNDED` result
was rejected, and a fresh read still returned the same `SUCCESS` and HMAC.
The outbox reported one published result and zero pending.

```text
Payment 1bab46d9-c505-4ee1-9e00-8e7b70ff7673:P1: SUCCESS. Durable outbox pending: 1
Confirmed on both Drunix peers: {"result": "SUCCESS", "evidenceHash": "e5deeb8ad926bbca168889af4df7063e5eed7e931382906830381d0248393e5d"}
Drain[published=1, pending=0, conflicts=0]
Conflicting result exit: 3
The on-chain record still reads SUCCESS with the original HMAC.
```

A separate run with the peer configuration missing settled locally and kept
one pending outbox record. The `publish` command is manual in this prototype.

## Final local checks

All five commands exited `0` on `task-8-resume` on 26 December 2026.

| Command | Result |
| --- | --- |
| `./mvnw test` | 103 tests, 0 failures, 0 errors, 0 skipped. The interbank module accounts for 33 tests. |
| `./run.sh chaos 1000` | 1,000 runs completed correctly with 0 rule violations. |
| `./run.sh model` | Model-checked 2,752,665 distinct safety states and 1,763 distinct liveness states. The unsafe variant violated `NeverPaidAndRefunded` as expected. |
| `./check-model.sh` | Model-checked 10,692 distinct safe states. The broken variant violated `NeverPaidAndRefunded` as expected. |
| `docker compose config --quiet` | Compose configuration validated. |

Nine tests were added after that run, for 112 in total. They cover the three-day
retry count and every scenario in the live demo. They found that skipping a day
during an outage froze the demo page, because it still retried every four
seconds. The demo now uses the growing delay.

Three more tests bring the total to 115. All 115 passed on 27 December 2026.

| Claim | Test | What it shows |
| --- | --- | --- |
| Two copies can share the work | `TwoCopiesTest` | 240 payments through two copies were each sent to the bank once. Logins and request limits worked across both, and payments continued after Redis was stopped |
| Longer lists do not need more queries | `QueryCountTest` | The wallet, overview and statement used the same number of queries for 1 and 15 payments |
| API tokens stay on the server | `DemoObservabilityTest.theBrowserNeverReceivesAnApiTokenAndCannotForgeALogin` | The browser gets only a signed `HttpOnly` cookie, and changed cookies get `401` |

The EC2 setup was also run on one laptop over HTTPS, with two copies of the ledger:

- One copy was killed while 60 payments were being sent. After retries with the same
  keys, all 60 were paid and the sender was charged once for each.
- The staff overview served about 2,300 to 3,100 reads a second with the one-second
  cache and 1,100 to 1,500 without it, for 20 readers at once.
- The k6 load test settled 1,000 of 1,000 payments with no failed requests.

The existing GitHub Actions workflow runs Maven `verify`, both model checks,
the 1,000-run chaos command, and Compose validation.

## Live demo checks

On 27 December 2026 the [live demo](https://idempledgr.onrender.com) ran on Render's
free plan, built from `7f14940`. A script used it as a visitor, and all 15 checks passed:

- A payment was paid, and a payment with a lost bank reply stayed held until the
  bank's signed file finished it. An edited file was refused.
- The comparison lost ₹700 in the simple ledger and ₹0 in IdempLedgr.
- The login cookie was `HttpOnly`, `Secure` and `SameSite=Strict`, and logging out ended
  the session. The browser received no API token.
- Metrics, client tokens and the public default key were not reachable.
- The 21st login attempt within a minute got `429`. A forged address did not avoid the
  limit. This was not checked from two different networks.

## What this prototype does not do

- It uses synthetic accounts and a simulated bank. It has no connection to a
  real bank, UPI, or NPCI.
- Client and operator tokens are shared secrets. There are no personal user
  accounts or sign-in through an identity provider. Operator tokens change only
  when the configuration changes. The demo
  sign-in uses three shared accounts with published passwords. The public setups
  limit each address to 20 logins a minute, but there is no account lockout.
- The ledger trusts a live final answer from the bank. If the bank contradicts
  itself later, the ledger flags the conflict but cannot take the money back.
- One bank key is configured at a time. A signed file is trusted for `CREDITED`
  rows, so a stolen bank key or a mistake by the bank could still mark a payment
  `PAID`. The key pair in `compose.yaml` is public and only for the simulator.
- A payment stays held for as long as the bank gives no final answer.
- The queue limit protects the service under heavy load. It does not raise the
  settlement rate of a single PostgreSQL server.
- The 24-hour review timer flags a payment for review. RBI's T+1 obligations
  are outside the scope of this timer and prototype.
