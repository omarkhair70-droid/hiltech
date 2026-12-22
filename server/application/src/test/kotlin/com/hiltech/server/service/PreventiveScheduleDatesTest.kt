package com.hiltech.server.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate

class PreventiveScheduleDatesTest {
    @Test
    fun monthEndRemainsAnchoredToContractDateAcrossLeapFebruary() {
        assertEquals(listOf("2028-01-31", "2028-02-29", "2028-03-31", "2028-04-30"),
            preventiveDates(day("2028-01-31"), day("2028-05-01"), "MONTH", 1).map { it.toString() })
    }

    @Test
    fun weeklyCadenceIncludesExactEndOfTerm() {
        assertEquals(listOf("2026-11-17", "2026-12-01", "2026-12-15"),
            preventiveDates(day("2026-11-17"), day("2026-12-15"), "WEEK", 2).map { it.toString() })
    }

    @Test
    fun invalidCadenceAndUnboundedTermsAreRejected() {
        assertThrows<IllegalArgumentException> { preventiveDates(day("2026-12-01"), day("2027-01-01"), "WEEK", 0) }
        assertThrows<IllegalArgumentException> { preventiveDates(day("2026-12-01"), day("2031-12-02"), "MONTH", 1) }
    }

    private fun day(value: String) = LocalDate.parse(value)
}
