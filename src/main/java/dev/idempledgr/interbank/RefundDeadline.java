package dev.idempledgr.interbank;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * UPI rows of RBI's circular on turnaround time for failed transactions
 * (20 September 2019): T+1 for transfers, T+5 for merchant payments, then
 * Rs 100 for each day of delay. T is the calendar date of the transaction.
 */
public final class RefundDeadline {
    public static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    public static final long PAISE_PER_DAY_LATE = 100_00;

    private RefundDeadline() {}

    public static int daysAllowed(PaymentKind kind) {
        return kind == PaymentKind.TRANSFER ? 1 : 5;
    }

    public static LocalDate lastDay(long paidAtMs, PaymentKind kind) {
        return date(paidAtMs).plusDays(daysAllowed(kind));
    }

    /** First instant at which a refund counts as late. */
    public static long lateFromMs(long paidAtMs, PaymentKind kind) {
        return lastDay(paidAtMs, kind).plusDays(1).atStartOfDay(IST).toInstant().toEpochMilli();
    }

    /** Compensation in paise if the refund reaches the payer at refundedAtMs. */
    public static long compensation(long paidAtMs, long refundedAtMs, PaymentKind kind) {
        long late = ChronoUnit.DAYS.between(lastDay(paidAtMs, kind), date(refundedAtMs));
        return Math.max(0, late) * PAISE_PER_DAY_LATE;
    }

    private static LocalDate date(long ms) {
        return Instant.ofEpochMilli(ms).atZone(IST).toLocalDate();
    }
}
