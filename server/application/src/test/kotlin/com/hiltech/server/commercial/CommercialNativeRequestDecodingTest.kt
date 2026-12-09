package com.hiltech.server.commercial

import com.hiltech.server.administration.ConfigurePayrollReviewPolicyRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

class CommercialNativeRequestDecodingTest {
    private val mapper = JsonMapper.builder().build()

    @Test
    fun nativeQuoteDraftMayOmitDefaultAmountsOrSupplyExactAmounts() {
        val fields = """"operationId":"op","boqVersionId":"boq","paymentTerms":"Due","deliveryTerms":"Site","exclusions":"","validityDate":"2027-01-01""""
        val omitted = mapper.readValue("{$fields}", CommercialQuoteRequest::class.java)
        assertNull(omitted.discountAmount)
        assertNull(omitted.taxAmount)
        val explicit = mapper.readValue("""{$fields,"discountAmount":1.25,"taxAmount":0.50}""", CommercialQuoteRequest::class.java)
        assertEquals(BigDecimal("1.25"), explicit.discountAmount)
        assertEquals(BigDecimal("0.50"), explicit.taxAmount)
    }

    @Test
    fun nativeInitialReviewerSelectionMayOmitMaintenanceConfirmations() {
        val body = """{"operationId":"op","reviewerEmployeeId":"employee","expectedReviewerIdentityId":"identity","baseEmployeeVersion":2}"""
        val request = mapper.readValue(body, ConfigurePayrollReviewPolicyRequest::class.java)
        assertNull(request.pendingPoliciesToSupersede)
        assertNull(request.affectedWorkflowsToConfirm)
        assertNull(request.legacyAuthorityReplacementConfirmed)
        assertEquals(2L, request.baseEmployeeVersion)
    }
}
