package com.wmspro.tenant.billing.invoice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate

class BillingInvoiceDateTest {

    @Test
    @DisplayName("October billed on 2 November is dated 31 October")
    fun pastMonthIsMonthEnd() {
        assertEquals(LocalDate.of(2026, 10, 31), BillingInvoiceDate.forMonth("2026-10", LocalDate.of(2026, 11, 2)))
    }

    @Test
    @DisplayName("A short month ends on its own last day")
    fun februaryEnd() {
        assertEquals(LocalDate.of(2026, 2, 28), BillingInvoiceDate.forMonth("2026-02", LocalDate.of(2026, 3, 1)))
    }

    @Test
    @DisplayName("A month billed on its last day is dated that day")
    fun billedOnLastDay() {
        assertEquals(LocalDate.of(2026, 11, 30), BillingInvoiceDate.forMonth("2026-11", LocalDate.of(2026, 11, 30)))
    }

    @Test
    @DisplayName("A month still running is dated the day of the run, never in the future")
    fun currentMonthIsRunDay() {
        assertEquals(LocalDate.of(2026, 11, 4), BillingInvoiceDate.forMonth("2026-11", LocalDate.of(2026, 11, 4)))
    }

    @Test
    @DisplayName("The run day of a frozen invoice is read in Dubai time: 1 Nov 01:30 Dubai is 31 Oct 21:30 UTC")
    fun frozenRunDayInDubai() {
        // November billed at 01:30 on 1 November in Dubai is still a November run, not October.
        assertEquals(LocalDate.of(2026, 11, 1), BillingInvoiceDate.forMonth("2026-11", Instant.parse("2026-10-31T21:30:00Z")))
        // October billed the same moment is dated 31 October.
        assertEquals(LocalDate.of(2026, 10, 31), BillingInvoiceDate.forMonth("2026-10", Instant.parse("2026-10-31T21:30:00Z")))
    }
}
