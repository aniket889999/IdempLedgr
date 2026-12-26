package dev.idempledgr.interbank;

/** One message between the switch and a bank. Amounts are in paise. */
public record Msg(Type type, String paymentId, String from, String to,
                  String account, long amount, PaymentKind kind, long paidAtMs,
                  long compensation) {
    public enum Type {
        // switch -> bank
        DEBIT, VOID_DEBIT, REVERSE, CREDIT, VOID_CREDIT,
        // bank -> switch: the stored, final answer
        DEBITED, DECLINED, DEBIT_VOIDED, REVERSED,
        CREDITED, REJECTED, CREDIT_VOIDED,
        /** The payment id was reused with different details. */
        CONFLICT
    }

    Msg reply(Type type, long compensation) {
        return new Msg(type, paymentId, to, from, account, amount, kind, paidAtMs, compensation);
    }
}
