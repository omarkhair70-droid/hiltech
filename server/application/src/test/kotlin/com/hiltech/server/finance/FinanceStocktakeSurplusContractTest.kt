package com.hiltech.server.finance

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class FinanceStocktakeSurplusContractTest {
    private val org=UUID.randomUUID()
    private val actor=UUID.randomUUID()
    private val b=StocktakeSurplusBasis(org,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),
        UUID.randomUUID(),UUID.randomUUID(),"SYNTH","Synthetic cable","10","12","2","M","2026-11-29")
    private val input=StocktakeSurplusPrepare(UUID.randomUUID(),b,UUID.randomUUID(),"40.25","EGP",
        UUID.randomUUID(),UUID.randomUUID(),"VALUATION-001","TREATMENT-001",UUID.randomUUID(),"a".repeat(64))
    private val binding=StocktakeShortageBinding("SYNTH_REVIEW",1,UUID.randomUUID(),1L)
    @Test fun explicitValuationOnly(){
        assertTrue(stocktakeSurplusInputValid(input))
        assertFalse(stocktakeSurplusInputValid(input.copy(amount="0")))
        assertFalse(stocktakeSurplusInputValid(input.copy(amount="-40")))
        assertFalse(stocktakeSurplusInputValid(input.copy(amount="40.1234567")))
        assertFalse(stocktakeSurplusInputValid(input.copy(currency="egp")))
        assertFalse(stocktakeSurplusInputValid(input.copy(valuationReference="")))
        assertFalse(stocktakeSurplusInputValid(input.copy(treatmentReference="short")))
        assertFalse(stocktakeSurplusInputValid(input.copy(evidenceSha256="A".repeat(64))))
        assertFalse(stocktakeSurplusInputValid(input.copy(incomeAccountId=input.inventoryAccountId)))
    }
    @Test fun exactValueEvidenceAndReviewVersionAreBound(){
        val proposal=UUID.randomUUID()
        fun version(i:StocktakeSurplusPrepare=input,p:StocktakeShortageBinding=binding)=stocktakeSurplusVersion(
            i.basis,proposal,i.periodId,i.amount,i.currency,i.inventoryAccountId,i.incomeAccountId,
            i.valuationReference,i.treatmentReference,i.evidenceId,i.evidenceSha256,actor,p)
        val original=version()
        assertTrue(original>0)
        assertEquals(original,version())
        listOf(version(input.copy(amount="41")),version(input.copy(evidenceSha256="b".repeat(64))),
            version(input.copy(evidenceId=UUID.randomUUID())),version(input.copy(currency="USD")),
            version(input.copy(incomeAccountId=UUID.randomUUID())),version(input.copy(inventoryAccountId=UUID.randomUUID())),
            version(input.copy(basis=b.copy(physicalApprovalId=UUID.randomUUID()))),
            version(input.copy(basis=b.copy(deltaQuantity="3",countedQuantity="13"))),
            version(input.copy(treatmentReference="OTHER-TREATMENT")),version(p=binding.copy(reviewerVersion=2L)))
            .forEach{assertNotEquals(original,it)}
    }
}
