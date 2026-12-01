package com.hiltech.server.work

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

class ProjectProgressCertificateAmountsTest {
    @Test
    fun valuesOnlyNewMeasuredQuantitiesThenAppliesExplicitValuationTerms() {
        val lines = listOf(line("5","2.5","100"),line("8","1","20"))
        assertEquals(BigDecimal("270.0000") to BigDecimal("225.0000"),
            progressCertificateAmounts(lines, BigDecimal("80"), BigDecimal("6.0000"), BigDecimal("15.0000")))
    }

    @Test
    fun deductionCannotBecomeNegativeTaxableWork() {
        val lines = listOf(line("5","2","100"))
        assertNull(progressCertificateAmounts(lines,BigDecimal(50),BigDecimal("100.0001"),BigDecimal(30)))
        assertNull(progressCertificateAmounts(lines,BigDecimal("100.0001"),BigDecimal.ZERO,BigDecimal.ZERO))
        assertNull(progressCertificateAmounts(emptyList(),BigDecimal(100),BigDecimal.ZERO,BigDecimal.TEN))
    }

    private fun line(previous: String, current: String, rate: String) =
        ProjectProgressLine(UUID.randomUUID(),"LINE","Supply","m",rate.toBigDecimal(),
            previous.toBigDecimal(),current.toBigDecimal(),previous.toBigDecimal()+current.toBigDecimal())
}
