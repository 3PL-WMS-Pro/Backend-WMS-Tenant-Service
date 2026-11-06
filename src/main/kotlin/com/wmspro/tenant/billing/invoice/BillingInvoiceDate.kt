package com.wmspro.tenant.billing.invoice

import com.wmspro.common.utils.DocumentTime
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

/**
 * The date a monthly warehouse invoice carries: the last day of the month it bills.
 *
 * Invoices used to be dated the day the billing run happened, so October, billed on 2 November,
 * was dated November, and Infinity had to filter November in FreighAI to find October's work.
 * A run for a month that has not ended yet (a customer billed mid-month) cannot be dated in the
 * future, so it falls back to the day of the run.
 */
object BillingInvoiceDate {

    fun forMonth(billingMonth: String, runDay: LocalDate): LocalDate {
        val monthEnd = YearMonth.parse(billingMonth).atEndOfMonth()
        return if (monthEnd.isAfter(runDay)) runDay else monthEnd
    }

    /**
     * For an invoice frozen at [generatedAt]: the run day is taken from that moment, in the
     * warehouse's time, so a retried submission sends exactly the same date.
     */
    fun forMonth(billingMonth: String, generatedAt: Instant): LocalDate =
        forMonth(billingMonth, generatedAt.atZone(DocumentTime.ZONE).toLocalDate())
}
