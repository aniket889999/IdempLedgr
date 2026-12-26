# IdempLedgr demo script

**Target length** · 2 minutes, 10 seconds. Record the scenes in order. Scenes 1 to
5 use only the app.

## Set up the recording

Start Docker Desktop. From the project root, start the app with an empty database.
The `idempledgr-film` name keeps this take separate from your other data.

```sh
docker compose -p idempledgr-film up --build --wait
```

Open [the app](http://127.0.0.1:8080/) in a browser window about 1280 pixels wide.
Select **Customer** to fill in the demo password, then **Log in**.

## 1. The danger · 0:00–0:22

**On screen** · **Why it matters** with ₹700.00 lost on the left and ₹0.00 on the right.

Open **Why it matters** and select **Run comparison**. It takes about 6 seconds.
Each tile is one payment: amber is held, red is refunded, and green is paid.

**Say** · “The bank paid, but its replies were lost. A simple ledger treats silence
as failure, refunds, and pays twice. Mine never guesses. It holds the money until
the bank answers.”

## 2. A payment when the bank is silent · 0:22–0:50

**On screen** · The four-step payment tracker, stopped at **Bank is silent**.

At the top, set the bank connection to **Replies lost**. Open **Send money**,
choose **Asha Kirana Store**, enter `35`, select **Continue**, then **Pay ₹35.00**.

**Say** · “I pay ₹35 while the bank’s replies are lost. The customer can see exactly
where the money is. It left the account once, it is held safely, and we keep asking
the bank.”

## 3. Pressing Pay twice · 0:50–1:02

**On screen** · “Same payment returned. You were not charged again.”

On the same page, select **Send it again**.

**Say** · “If the app sends the same request twice, the customer is still charged only once.”

## 4. A fake bank file · 1:02–1:28

**On screen** · The added row and the red “File refused” message.

Log out. Choose **Bank operator** and log in. Open **Bank files**, select **Get
today’s bank file**, **Make a fake file**, then **Upload to the ledger**.

**Say** · “An operator can upload the bank’s settlement file. I change it by hand.
The login is valid, but the bank’s signature no longer matches, so the ledger
refuses the whole file.”

## 5. The real file finishes the payment · 1:28–1:50

**On screen** · “1 held payment completed”, then **Paid** in **Overview**.

Select **Get today’s bank file** again, then **Upload to the ledger**. Open
**Overview**. The bank connection still says **Replies lost**.

**Say** · “The real signed file settles the payment, even though the live connection
is still broken. Every rupee is accounted for.”

Set the bank connection back to **Online**.

## 6. The model check and the limits · 1:50–2:10

**On screen** · The successful safe-model check and the expected
`NeverPaidAndRefunded` violation in the deliberately broken model.

```sh
./check-model.sh
```

**Say** · “I model-checked the core rules in a two-payment model, and tested crashes
of the ledger, database and bank. This is a prototype with a simulated bank and
synthetic money.”

## If someone asks about refunds

Set the bank to **Replies lost** and pay **Closed account** as the customer. As the
operator, upload the bank’s file. As the reviewer, select **Approve and ask the
bank**. The ledger refuses while the bank is silent. Set the bank to **Online** and
approve again at once. The bank confirms the decline and the money goes back. If
the ledger’s own check reaches the bank first, the refund happens without approval.

After recording, run `docker compose -p idempledgr-film down`. For a clean take,
use a new project name.
