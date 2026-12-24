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

## AI disclosure

See [AI_DISCLOSURE.md](AI_DISCLOSURE.md) for the files authored with AI assistance.
