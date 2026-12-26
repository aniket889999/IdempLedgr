------------------------- MODULE InterbankPayment -------------------------
(* Two banks and a switch moving money over an unreliable network.

   Messages can be lost, delayed for any time, reordered and delivered more
   than once. A crash that keeps the journal looks the same as a lost
   message, so crashes are covered by message loss.

   The rule under test: a timeout is NOT a result. The switch may refund only
   after the payee bank has durably answered "voided" or "rejected". A void
   leaves a tombstone, so a credit that turns up later is refused.

   Setting Unsafe = TRUE refunds on timeout instead. TLC then finds a run in
   which the payee is paid and the payer is refunded.                       *)
EXTENDS Integers, FiniteSets

CONSTANTS Payments, Opening, Unsafe

VARIABLES sw,       \* switch state of each payment
          debit,    \* payer bank's durable entry
          credit,   \* payee bank's durable entry
          payerBal, payeeBal,
          msgs      \* messages in flight; delivery does not remove them

vars == <<sw, debit, credit, payerBal, payeeBal, msgs>>

Terminal    == {"SUCCESS", "REFUNDED", "FAILED"}
SwitchState == {"NEW", "DEBIT_PENDING", "DEBIT_UNKNOWN", "CREDIT_PENDING",
                "CREDIT_UNKNOWN", "REFUND_PENDING"} \cup Terminal
Requests    == {"DEBIT", "VOID_DEBIT", "CREDIT", "VOID_CREDIT", "REVERSE"}
Replies     == {"DEBITED", "DECLINED", "DEBIT_VOIDED", "REVERSED",
                "CREDITED", "REJECTED", "CREDIT_VOIDED"}
Message     == [t : Requests \cup Replies, p : Payments]
M(t, p)     == [t |-> t, p |-> p]

RequestFor(s) == CASE s = "DEBIT_PENDING"  -> "DEBIT"
                   [] s = "DEBIT_UNKNOWN"  -> "VOID_DEBIT"
                   [] s = "CREDIT_PENDING" -> "CREDIT"
                   [] s = "CREDIT_UNKNOWN" -> "VOID_CREDIT"
                   [] s = "REFUND_PENDING" -> "REVERSE"

Init == /\ sw     = [p \in Payments |-> "NEW"]
        /\ debit  = [p \in Payments |-> "NONE"]
        /\ credit = [p \in Payments |-> "NONE"]
        /\ payerBal = Opening
        /\ payeeBal = 0
        /\ msgs = {}

---------------------------------------------------------------------------
(* Switch *)
Submit(p) == /\ sw[p] = "NEW"
             /\ sw' = [sw EXCEPT ![p] = "DEBIT_PENDING"]
             /\ UNCHANGED <<debit, credit, payerBal, payeeBal, msgs>>

\* First send and every retry.
Send(p) == /\ sw[p] \notin Terminal \cup {"NEW"}
           /\ M(RequestFor(sw[p]), p) \notin msgs
           /\ msgs' = msgs \cup {M(RequestFor(sw[p]), p)}
           /\ UNCHANGED <<sw, debit, credit, payerBal, payeeBal>>

Timeout(p) ==
  /\ \/ /\ sw[p] = "DEBIT_PENDING"
        /\ sw' = [sw EXCEPT ![p] = "DEBIT_UNKNOWN"]
     \/ /\ sw[p] = "CREDIT_PENDING"
        /\ sw' = [sw EXCEPT ![p] = IF Unsafe THEN "REFUND_PENDING"
                                             ELSE "CREDIT_UNKNOWN"]
  /\ UNCHANGED <<debit, credit, payerBal, payeeBal, msgs>>

OnReply(p) ==
  /\ \/ /\ M("DEBITED", p) \in msgs
        /\ sw[p] \in {"DEBIT_PENDING", "DEBIT_UNKNOWN"}
        \* Too old to continue: refund. Safe, as no credit was ever sent.
        /\ \E next \in {"CREDIT_PENDING", "REFUND_PENDING"} :
              sw' = [sw EXCEPT ![p] = next]
     \/ /\ \E t \in {"DECLINED", "DEBIT_VOIDED"} : M(t, p) \in msgs
        /\ sw[p] \in {"DEBIT_PENDING", "DEBIT_UNKNOWN"}
        /\ sw' = [sw EXCEPT ![p] = "FAILED"]
     \/ /\ M("CREDITED", p) \in msgs
        /\ sw[p] \in {"CREDIT_PENDING", "CREDIT_UNKNOWN"}
        /\ sw' = [sw EXCEPT ![p] = "SUCCESS"]
     \/ /\ \E t \in {"REJECTED", "CREDIT_VOIDED"} : M(t, p) \in msgs
        /\ sw[p] \in {"CREDIT_PENDING", "CREDIT_UNKNOWN"}
        /\ sw' = [sw EXCEPT ![p] = "REFUND_PENDING"]
     \/ /\ M("REVERSED", p) \in msgs
        /\ sw[p] = "REFUND_PENDING"
        /\ sw' = [sw EXCEPT ![p] = "REFUNDED"]
  /\ UNCHANGED <<debit, credit, payerBal, payeeBal, msgs>>

---------------------------------------------------------------------------
(* Payer bank: first request decides, repeats get the stored answer *)
OnDebit(p) ==
     /\ M("DEBIT", p) \in msgs
     /\ IF debit[p] = "NONE"
        THEN IF payerBal >= 1
             THEN /\ debit' = [debit EXCEPT ![p] = "DEBITED"]
                  /\ payerBal' = payerBal - 1
             ELSE /\ debit' = [debit EXCEPT ![p] = "DECLINED"]
                  /\ UNCHANGED payerBal
        ELSE UNCHANGED <<debit, payerBal>>
     /\ msgs' = msgs \cup {M(debit'[p], p)}
     /\ UNCHANGED <<sw, credit, payeeBal>>

OnVoidDebit(p) ==
     /\ M("VOID_DEBIT", p) \in msgs
     /\ debit' = [debit EXCEPT ![p] = IF @ = "NONE" THEN "DEBIT_VOIDED" ELSE @]
     /\ msgs' = msgs \cup {M(debit'[p], p)}
     /\ UNCHANGED <<sw, credit, payerBal, payeeBal>>

OnReverse(p) ==
     /\ M("REVERSE", p) \in msgs
     /\ debit[p] \in {"DEBITED", "REVERSED"}
     /\ debit' = [debit EXCEPT ![p] = "REVERSED"]
     /\ payerBal' = IF debit[p] = "DEBITED" THEN payerBal + 1 ELSE payerBal
     /\ msgs' = msgs \cup {M("REVERSED", p)}
     /\ UNCHANGED <<sw, credit, payeeBal>>

(* Payee bank *)
OnCredit(p) ==
     /\ M("CREDIT", p) \in msgs
     /\ IF credit[p] = "NONE"
        THEN \/ /\ credit' = [credit EXCEPT ![p] = "CREDITED"]
                /\ payeeBal' = payeeBal + 1
             \/ /\ credit' = [credit EXCEPT ![p] = "REJECTED"]
                /\ UNCHANGED payeeBal
        ELSE UNCHANGED <<credit, payeeBal>>
     /\ msgs' = msgs \cup {M(credit'[p], p)}
     /\ UNCHANGED <<sw, debit, payerBal>>

OnVoidCredit(p) ==
     /\ M("VOID_CREDIT", p) \in msgs
     /\ credit' = [credit EXCEPT ![p] = IF @ = "NONE" THEN "CREDIT_VOIDED" ELSE @]
     /\ msgs' = msgs \cup {M(credit'[p], p)}
     /\ UNCHANGED <<sw, debit, payerBal, payeeBal>>

Lose(m) == /\ m \in msgs
           /\ msgs' = msgs \ {m}
           /\ UNCHANGED <<sw, debit, credit, payerBal, payeeBal>>

Next == \/ \E p \in Payments : \/ Submit(p) \/ Send(p) \/ Timeout(p)
                               \/ OnReply(p) \/ OnDebit(p) \/ OnVoidDebit(p)
                               \/ OnReverse(p) \/ OnCredit(p) \/ OnVoidCredit(p)
        \/ \E m \in msgs : Lose(m)

(* The network may lose any number of messages, but not every one forever.
   Each kind of request needs its own fairness: without that, a network that
   delivers old DEBITs for ever while losing every VOID_DEBIT counts as fair. *)
Fairness == \A p \in Payments : /\ WF_vars(Send(p))
                                /\ SF_vars(OnReply(p))
                                /\ SF_vars(OnDebit(p))
                                /\ SF_vars(OnVoidDebit(p))
                                /\ SF_vars(OnReverse(p))
                                /\ SF_vars(OnCredit(p))
                                /\ SF_vars(OnVoidCredit(p))

Spec == Init /\ [][Next]_vars /\ Fairness

---------------------------------------------------------------------------
(* Safety *)
TypeOK == /\ sw \in [Payments -> SwitchState]
          /\ debit \in [Payments -> {"NONE", "DEBITED", "DECLINED", "DEBIT_VOIDED", "REVERSED"}]
          /\ credit \in [Payments -> {"NONE", "CREDITED", "REJECTED", "CREDIT_VOIDED"}]
          /\ msgs \subseteq Message
          /\ payerBal >= 0

NeverPaidAndRefunded == \A p \in Payments : ~(credit[p] = "CREDITED" /\ debit[p] = "REVERSED")

NeverPaidWithoutDebit == \A p \in Payments : credit[p] = "CREDITED" => debit[p] \in {"DEBITED", "REVERSED"}

InTransit == Cardinality({p \in Payments : debit[p] = "DEBITED" /\ credit[p] # "CREDITED"})
MoneyConserved == payerBal + payeeBal + InTransit = Opening

FinalStateIsTrue == \A p \in Payments :
  /\ sw[p] = "SUCCESS"  => debit[p] = "DEBITED" /\ credit[p] = "CREDITED"
  /\ sw[p] = "REFUNDED" => debit[p] = "REVERSED" /\ credit[p] # "CREDITED"
  /\ sw[p] = "FAILED"   => debit[p] \in {"DECLINED", "DEBIT_VOIDED"} /\ credit[p] = "NONE"

(* Liveness: every submitted payment finishes *)
EveryPaymentFinishes == \A p \in Payments : (sw[p] = "DEBIT_PENDING") ~> (sw[p] \in Terminal)
===========================================================================
