# IdempLedgr demo script

**Target length** · 2 minutes, 5 seconds. Use the six scenes below as the edit
order. The ledger stays healthy throughout, so you can record them in order.

## Set up the recording

Start Docker Desktop. In the project root, run the following commands in a
terminal with `curl`, `jq`, and Java 25 available. Use a fresh project name for
each take. The `idempledgr-gpt-film` name gives this take its own database.

```sh
DEMO_PROJECT=idempledgr-gpt-film
export IDEMPLEDGR_PORT=18086 IDEMPLEDGR_BANK_PORT=18087
export IDEMPLEDGR_PROMETHEUS_PORT=19096 IDEMPLEDGR_GRAFANA_PORT=13006
export IDEMPLEDGR_OPERATOR_TOKEN=idempledgr-local-operator
LEDGER=http://127.0.0.1:18086
BANK=http://127.0.0.1:18087
CLIENT_TOKEN=idempledgr-local-client
REVIEWER_TOKEN=idempledgr-local-reviewer
SENDER=00000000-0000-0000-0000-000000000065

dc() { docker compose -p "$DEMO_PROJECT" "$@"; }
latest_id() { curl -fsS "$LEDGER/demo/state" | jq -er '.payments[0].id'; }
payment() { curl -fsS -H "Authorization: Bearer $CLIENT_TOKEN" "$LEDGER/payments/$1"; }
show_payment() {
  payment "$1" | jq -c '.payment | {id, state, amountPaise}'
  curl -fsS "$BANK/credits/$1" | jq -c '{bankReference, outcome}'
  curl -fsS "$LEDGER/invariants" | jq -c '{inTransitPaise, healthy}'
}
statement() {
  curl -fsS -H "Authorization: Bearer $CLIENT_TOKEN" "$LEDGER/accounts/$SENDER/entries" |
    jq -c --arg id "$1" '{balancePaise, holds: [.entries[] | select(.paymentId == $id and .postingType == "HOLD")] | length}'
}
upload() {
  curl -fsS -H 'Content-Type: text/csv' -H "X-Operator-Token: $IDEMPLEDGR_OPERATOR_TOKEN" \
    --data-binary "@$1" "$LEDGER/settlement-files"
}
approve() {
  curl -sS -X POST -H "X-Operator-Token: $2" "$LEDGER/settlement-declines/$1/approval" |
    jq -c '{result, status, detail} | with_entries(select(.value != null))'
}

dc up --build --wait
./check-model.sh
```

Open [the payment demo](http://127.0.0.1:18086/). Keep the terminal beside the
browser. Wait for **Ledger checks passed**. Leave **Sender 1** and `3500` paise
selected throughout.

## 1. The danger · 0:00–0:20

**On screen** · Two states from the deliberately broken model. The sender gets
the money back in state 5, and the receiver gets the late credit in state 6.

```sh
awk '/^State 5:/{show=1} show && (/^State [56]:/ || /status \|-> "REFUNDED"/ || /bank \|-> "CREDITED"/ || /senderBalance =/ || /receiverBalance =/)' .tlc/refund-on-not-found.log
```

**Say** · “The bank goes quiet, so the ledger refunds after a lookup finds no
record. Then the late credit arrives, and the sender and receiver both have the
money.”

## 2. Pay and retry · 0:20–0:37

**On screen** · **Same payment** in the browser and `holds: 1` in the terminal.

Click **Pay** once and wait for `PAID`. Click **Retry same key**. Point to the
same payment ID and the unchanged sender balance. Use the statement to show
the one debit.

```sh
first_id=$(latest_id)
statement "$first_id"
```

**Say** · “The first request debits ₹35. The retry returns the same payment ID,
and there is still one debit.”

## 3. The bank paid and its reply was lost · 0:37–0:59

**On screen** · `UNKNOWN`, ₹35 in transit, the 24-hour review timer, and
`CREDITED` for the same reference at the simulator.

```sh
dc exec -T proxy /toxiproxy-cli toxic add -t timeout -a timeout=0 bank
```

Click **Pay** once. The command blocks replies, and the credit can still reach
the simulator. Wait for the new top row to say `UNKNOWN`, then show both
results in the terminal.

```sh
lost_id=$(latest_id)
show_payment "$lost_id"
```

**Say** · “The simulator credited this payment. The ledger hasn’t received the
reply, so it holds the ₹35 and shows the 24-hour review timer.”

## 4. Replies return · 0:59–1:13

**On screen** · The same ID becomes `PAID`, transit drops to ₹0, and the bank
export shows one credit for that reference.

```sh
dc exec -T proxy /toxiproxy-cli toxic remove -n timeout_downstream bank
```

Wait for the same browser row to say `PAID`. Show the payment and export row.

```sh
show_payment "$lost_id"
curl -fsS "$BANK/settlement-file" | awk -F, -v id="$lost_id" 'NR == 1 || $1 == id'
```

**Say** · “Replies are back, and the resolver settles the same payment. The bank
export still shows one credit for that reference.”

## 5. A wrong settlement file · 1:13–1:47

**On screen** · A new `UNKNOWN` payment that the simulator already credited,
the wrong file waiting under **Needs review**, and then the same payment `PAID`.

```sh
dc exec -T proxy /toxiproxy-cli toxic add -t timeout -a timeout=0 bank
```

Click **Pay** and wait for `UNKNOWN`. Upload a deliberately wrong `DECLINED` row
for that payment, then try to approve it as the same operator.

```sh
wrong_id=$(latest_id)
show_payment "$wrong_id"
scene_files=$(mktemp -d)
printf 'bank_reference,final_answer,amount_paise\n%s,DECLINED,3500\n' "$wrong_id" > "$scene_files/wrong.csv"
upload "$scene_files/wrong.csv" | jq -c '.results[0]'
approve "$wrong_id" "$IDEMPLEDGR_OPERATOR_TOKEN"
```

Show `AWAITING_APPROVAL`, the `403`, and the **Needs review** row. Restore the
replies and approve at once as the second operator.

```sh
dc exec -T proxy /toxiproxy-cli toxic remove -n timeout_downstream bank
approve "$wrong_id" "$REVIEWER_TOKEN"
show_payment "$wrong_id"
```

Show `PAID` and **Ledger checks passed**. The decision says `BANK_SAYS_CREDITED`.
If the resolver reached the bank first, it says `The payment is already PAID`.

**Say** · “This settlement file wrongly says the payment was declined. The person
who uploaded it can’t approve the refund. When a second person approves, the
ledger asks the bank again, learns it was credited, and doesn’t refund.”

## 6. The counterexample and the limits · 1:47–2:05

**On screen** · The successful safe-model check and the expected
`NeverPaidAndRefunded` violation in the deliberately broken model.

```sh
./check-model.sh
```

**Say** · “I model-checked the core rules in a two-payment model. This is a
prototype with a simulated bank and synthetic money.”

After recording, run `dc down` in the recording terminal. For a clean take,
choose a new `DEMO_PROJECT` name before starting again.
