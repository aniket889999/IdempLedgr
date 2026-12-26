--------------------------- MODULE PaymentLedger ---------------------------
EXTENDS Integers

CONSTANT RefundOnNotFound

VARIABLES senderBalance, receiverBalance, payments

Keys == {"p1", "p2"}
OpeningBalance == 3
FinalBankAnswers == {"CREDITED", "DECLINED"}
vars == <<senderBalance, receiverBalance, payments>>

Init ==
    /\ senderBalance = OpeningBalance
    /\ receiverBalance = 0
    /\ \E amounts \in [Keys -> {1, 2}] :
        payments = [p \in Keys |->
            [amount |-> amounts[p],
             status |-> "NEW",
             debits |-> 0,
             clientRetried |-> FALSE,
             sent |-> 0,
             inFlight |-> 0,
             retryReady |-> FALSE,
             bank |-> "NO_RECORD"]]

Unresolved(p) == payments[p].status \in {"PENDING", "UNKNOWN"}
Resolved(p) == payments[p].status \in {"PAID", "REFUNDED"}
BankFinal(p) == payments[p].bank \in FinalBankAnswers

\* This one action represents the debit, ledger posting, payment, and outbox
\* commit. A PENDING payment with zero sends represents an unsent outbox row.
Accept(p) ==
    /\ payments[p].status = "NEW"
    /\ senderBalance >= payments[p].amount
    /\ senderBalance' = senderBalance - payments[p].amount
    /\ payments' = [payments EXCEPT
        ![p].status = "PENDING",
        ![p].debits = @ + 1]
    /\ UNCHANGED receiverBalance

\* The payment key and amount stay fixed on a client retry.
RetryClient(p) ==
    /\ payments[p].status # "NEW"
    /\ ~payments[p].clientRetried
    /\ payments' = [payments EXCEPT ![p].clientRetried = TRUE]
    /\ UNCHANGED <<senderBalance, receiverBalance>>

\* Both sends use p as the bank reference. The first can still be in flight
\* when a NOT_FOUND lookup makes the second send eligible.
SendCredit(p) ==
    /\ \/ /\ payments[p].status = "PENDING"
          /\ payments[p].sent = 0
       \/ /\ payments[p].status = "UNKNOWN"
          /\ payments[p].sent = 1
          /\ payments[p].retryReady
    /\ payments' = [payments EXCEPT
        ![p].sent = @ + 1,
        ![p].inFlight = @ + 1,
        ![p].retryReady = FALSE]
    /\ UNCHANGED <<senderBalance, receiverBalance>>

DropCredit(p) ==
    /\ payments[p].inFlight > 0
    /\ payments' = [payments EXCEPT ![p].inFlight = @ - 1]
    /\ UNCHANGED <<senderBalance, receiverBalance>>

\* The first delivery records a durable final result with the bank credit.
\* Later deliveries consume a message while preserving that result.
BankReceivesCredit(p, answer) ==
    /\ payments[p].inFlight > 0
    /\ payments' = [payments EXCEPT
        ![p].inFlight = @ - 1,
        ![p].bank = IF BankFinal(p) THEN @ ELSE answer]
    /\ receiverBalance' =
        IF ~BankFinal(p) /\ answer = "CREDITED"
        THEN receiverBalance + payments[p].amount
        ELSE receiverBalance
    /\ UNCHANGED senderBalance

TimeOut(p) ==
    /\ payments[p].status = "PENDING"
    /\ payments[p].sent > 0
    /\ payments' = [payments EXCEPT ![p].status = "UNKNOWN"]
    /\ UNCHANGED <<senderBalance, receiverBalance>>

\* A lookup can return NOT_FOUND while a credit is still travelling.
\* Only the deliberate bug lets this observation release funds.
ObserveNotFound(p) ==
    /\ payments[p].status = "UNKNOWN"
    /\ payments[p].bank = "NO_RECORD"
    /\ payments[p].sent = 1
    /\ ~payments[p].retryReady
    /\ IF RefundOnNotFound
       THEN /\ payments' = [payments EXCEPT ![p].status = "REFUNDED"]
            /\ senderBalance' = senderBalance + payments[p].amount
       ELSE /\ payments' = [payments EXCEPT ![p].retryReady = TRUE]
            /\ UNCHANGED senderBalance
    /\ UNCHANGED receiverBalance

\* This models the service receiving and applying a final reply from either
\* the credit request or a status lookup. It can happen after a timeout.
ApplyFinalReply(p) ==
    /\ Unresolved(p)
    /\ BankFinal(p)
    /\ IF payments[p].bank = "CREDITED"
       THEN /\ payments' = [payments EXCEPT ![p].status = "PAID"]
            /\ UNCHANGED senderBalance
       ELSE /\ payments' = [payments EXCEPT ![p].status = "REFUNDED"]
            /\ senderBalance' = senderBalance + payments[p].amount
    /\ UNCHANGED receiverBalance

Next ==
    \E p \in Keys :
        \/ Accept(p)
        \/ RetryClient(p)
        \/ SendCredit(p)
        \/ DropCredit(p)
        \/ \E answer \in FinalBankAnswers : BankReceivesCredit(p, answer)
        \/ TimeOut(p)
        \/ ObserveNotFound(p)
        \/ ApplyFinalReply(p)

\* If a bank has a final result and the payment is still unresolved,
\* assume the service eventually receives and applies the result.
Spec ==
    /\ Init
    /\ [][Next]_vars
    /\ \A p \in Keys : WF_vars(ApplyFinalReply(p))

LedgerHeld(p) == IF Unresolved(p) THEN payments[p].amount ELSE 0
LedgerSettled(p) == IF payments[p].status = "PAID" THEN payments[p].amount ELSE 0

\* A receiver credit counts as money received even before the sender learns
\* about it. Exclude that amount from the funds still in transit.
StillInTransit(p) ==
    IF payments[p].bank = "CREDITED" THEN 0 ELSE LedgerHeld(p)

MoneyConserved ==
    /\ senderBalance + LedgerHeld("p1") + LedgerHeld("p2")
          + LedgerSettled("p1") + LedgerSettled("p2") = OpeningBalance
    /\ senderBalance + StillInTransit("p1") + StillInTransit("p2")
          + receiverBalance = OpeningBalance

NoDoubleDebit == \A p \in Keys : payments[p].debits <= 1

NoNegativeBalance == senderBalance >= 0 /\ receiverBalance >= 0

NeverPaidAndRefunded ==
    \A p \in Keys :
        ~(payments[p].bank = "CREDITED" /\ payments[p].status = "REFUNDED")

EventuallyResolved ==
    \A p \in Keys : (Unresolved(p) /\ BankFinal(p)) ~> Resolved(p)

\* This model allows at most two credit sends and one client retry per payment.
\* Java workers can reclaim expired jobs and may send the same credit more times.
\* The model has no claim leases, multiple workers, CSV settlement imports, or
\* contradictory bank records. See docs/evidence.md for mappings and test scope.

=============================================================================
