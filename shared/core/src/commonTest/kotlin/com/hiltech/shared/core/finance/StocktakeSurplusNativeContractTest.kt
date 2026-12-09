package com.hiltech.shared.core.finance

import kotlin.test.*

class StocktakeSurplusNativeContractTest {
    private val org="aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val other="11111111-2222-4333-8444-555555555555"
    private val movement="22222222-3333-4444-8555-666666666666"
    private val adjustment="33333333-4444-4555-8666-777777777777"
    private val b=StocktakeSurplusBasisDto(org,adjustment,movement,other,org,other,other,"SYNTH","Synthetic cable","10","12","2","M","2026-11-29")
    private val row=FinanceStockCostCoverageRowDto(movement,org,"SYNTH","Synthetic cable","ADJUSTMENT","2.000","M","2026-11-29",
        "SURPLUS_VALUATION_REQUIRED",toLocationCode="SYNTH-STORE",adjustmentId=adjustment,adjustmentApprovalId=other,
        adjustmentDelta="2.00",adjustmentExpectedQuantity="10.00",adjustmentCountedQuantity="12.000")
    private val period=FinanceDeskPeriodDto(org,"2026-11-01","2026-11-30","OPEN")
    private val inv=FinanceSettlementAccountChoiceDto(org,"INV","Inventory","INVENTORY_ASSET")
    private val income=FinanceSettlementAccountChoiceDto(other,"GAIN","Other income","OTHER_INCOME")
    private val input=StocktakeSurplusPrepareDto(other,b,org,"20.00","EGP",org,other,"VALUATION-001","TREATMENT-001",movement,"a".repeat(64))
    private val p=StocktakeSurplusProposalDto(adjustment,b,org,"20","EGP",org,"Inventory",other,"Other income",
        input.valuationReference,input.treatmentReference,input.evidenceId,input.evidenceSha256,org,1L,"SYNTH_REVIEW",1)
    @Test fun exactPositiveVarianceAndAccounts(){
        assertTrue(stocktakeSurplusRowMatches(b,org,row))
        assertFalse(stocktakeSurplusRowMatches(b.copy(countedQuantity="11"),org,row))
        assertFalse(stocktakeSurplusRowMatches(b.copy(deltaQuantity="-2"),org,row))
        assertFalse(stocktakeSurplusRowMatches(b.copy(physicalApprovalId=org),org,row))
        assertFalse(stocktakeSurplusRowMatches(b,other,row))
        val w=StocktakeSurplusWorkDto(b,"EGP",period,listOf(inv),listOf(income),false,false,state="AVAILABLE")
        assertTrue(stocktakeSurplusWorkMatches(w,org,adjustment))
        assertFalse(stocktakeSurplusWorkMatches(w.copy(incomeChoices=listOf(income.copy(accountKind="REVENUE"))),org,adjustment))
        assertFalse(stocktakeSurplusWorkMatches(w.copy(state="POSTED"),org,adjustment))
    }
    @Test fun evidenceAndValueMustMatchSavedProposal(){
        assertTrue(stocktakeSurplusPreparedMatches(p,input))
        assertFalse(stocktakeSurplusPreparedMatches(p,input.copy(amount="21")))
        assertFalse(stocktakeSurplusPreparedMatches(p,input.copy(evidenceSha256="b".repeat(64))))
        assertFalse(stocktakeSurplusPreparedMatches(p.copy(preparedBy=other),input))
        val d=StocktakeSurplusReviewDetailDto(adjustment,p,"application/pdf",3L)
        val f=StocktakeSurplusReviewDocumentDto(adjustment,p.subjectVersion,p.evidenceId,p.evidenceSha256,"application/pdf",3L,"YWJj")
        assertTrue(stocktakeSurplusDocumentMatches(d,f))
        assertFalse(stocktakeSurplusDocumentMatches(d,f.copy(sha256="b".repeat(64))))
        assertFalse(stocktakeSurplusDocumentMatches(d,f.copy(subjectVersion=2L)))
    }
}
