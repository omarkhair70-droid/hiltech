package com.hiltech.shared.core.payroll

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PayrollFinalPayScopeContractTest {
    @Test
    fun documentsAndSettlementOnlyAppearOnTheirSelectedCaseAndAuthority() {
        val org = "11111111-1111-4111-8111-111111111111"
        val period = "22222222-2222-4222-8222-222222222222"
        val case = "33333333-3333-4333-8333-333333333333"
        val employee = "44444444-4444-4444-8444-444444444444"
        val document = PayrollFinalPayScopeDocumentDto("55555555-5555-4555-8555-555555555555", "Approved scope", "2026-11-10")
        val row = PayrollFinalPayScopeCaseDto(case, 3, employee, "Verified employee", "2026-11-15", "APPROVED", true, listOf(document))
        val page = PayrollFinalPayScopesDto(org, period, true, listOf(row))
        assertTrue(page.matches(org, period))
        assertFalse(page.matches(org, employee))
        assertFalse(page.copy(canPrepare = false).matches(org, period))
        assertFalse(page.copy(cases = listOf(row, row)).matches(org, period))
        assertFalse(page.copy(cases = listOf(row.copy(sourcesReady = false))).matches(org, period))
        val report = PayrollFinalPayReadinessDto(case, employee, "OFFBOARDING", "OPEN", row.lastWorkingDate,
            "PENDING", "CLEAR", "CLEAR", "REQUIRES_REVIEW", emptyList(), null, null, null, null)
        assertTrue(report.matches(row))
        assertFalse(report.copy(offboardingCaseId = period).matches(row))
        assertFalse(report.copy(employeeId = period).matches(row))
        assertFalse(report.copy(lastWorkingDate = "2026-11-16").matches(row))
    }
}
