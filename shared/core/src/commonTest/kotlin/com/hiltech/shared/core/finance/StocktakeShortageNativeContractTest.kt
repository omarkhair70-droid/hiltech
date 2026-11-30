package com.hiltech.shared.core.finance

import kotlin.test.*

class StocktakeShortageNativeContractTest {
    private val org="aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val other="11111111-2222-4333-8444-555555555555"
    private val movement="22222222-3333-4444-8555-666666666666"
    private val adjustment="33333333-4444-4555-8666-777777777777"
    private val b=StocktakeShortageBasisDto(org,adjustment,movement,org,other,org,org,other,org,
        "SYNTH","Synthetic cable","12","10","-2","M","20","EGP",org,
        "Synthetic inventory","2026-11-23","SYNTHETIC-COST-REFERENCE")
    private val period=FinanceDeskPeriodDto(org,"2026-11-01","2026-11-30","OPEN")
    private val choice=FinanceSettlementAccountChoiceDto(other,"SYNTH-EXP","Synthetic shortage expense","EXPENSE")
    private val row=FinanceStockCostCoverageRowDto(movement,org,"SYNTH","Synthetic cable","ADJUSTMENT","2.000000","M",
        "2026-11-23","SHORTAGE_COST_ALLOCATED",fromLocationCode="SYNTH-STORE",currency="EGP",carryingAmount="20.00",
        inventoryAccountId=org,journalId=org,sourceReference=b.sourceReference,sourceMovementId=other,flowId=org,
        adjustmentId=adjustment,adjustmentApprovalId=other,adjustmentDelta="-2.0",adjustmentExpectedQuantity="12.000",
        adjustmentCountedQuantity="10.000")
    @Test fun exactSourceAndVarianceAreRequired(){
        assertTrue(stocktakeShortageRowMatches(b,org,row))
        assertFalse(stocktakeShortageRowMatches(b,other,row))
        assertFalse(stocktakeShortageRowMatches(b.copy(physicalApprovalId=org),org,row))
        assertFalse(stocktakeShortageRowMatches(b.copy(amount="21"),org,row))
        assertFalse(stocktakeShortageRowMatches(b.copy(countedQuantity="9"),org,row))
        assertFalse(stocktakeShortageRowMatches(b.copy(deltaQuantity="2"),org,row))
        assertFalse(stocktakeShortageRowMatches(b.copy(rootJournalId=other),org,row))
        assertFalse(stocktakeShortageRowMatches(b,row.stockItemId,row.copy(sourceReference="OTHER-COST-REFERENCE")))
        assertFalse(stocktakeShortageRowMatches(b,org,row.copy(costState="SHORTAGE_COST_POSTED")))
        assertTrue(stocktakeShortageBasisValid(b.copy(expectedQuantity="2",countedQuantity="0")))
    }
    @Test fun choicesAndPreparationStatesFailClosed(){
        val w=StocktakeShortageWorkDto(b,period,listOf(choice),false,state="AVAILABLE")
        assertTrue(stocktakeShortageWorkMatches(w,org,adjustment))
        assertFalse(stocktakeShortageWorkMatches(w,other,adjustment))
        assertFalse(stocktakeShortageWorkMatches(w,org,movement))
        assertFalse(stocktakeShortageWorkMatches(w.copy(expenseChoices=listOf(choice.copy(accountKind="OTHER_INCOME"))),org,adjustment))
        assertFalse(stocktakeShortageWorkMatches(w.copy(period=period.copy(state="CLOSED")),org,adjustment))
        assertFalse(stocktakeShortageWorkMatches(w.copy(state="APPROVED"),org,adjustment))
        assertFalse(stocktakeShortageWorkMatches(w.copy(basis=b.copy(amount="0")),org,adjustment))
        val p=StocktakeShortageProposalDto(org,b,org,other,"Synthetic expense","APPROVED-TREATMENT",other,1L,"SYNTH_REVIEW",1)
        assertFalse(stocktakeShortageProposalValid(p))
        assertTrue(stocktakeShortageProposalValid(p.copy(preparedBy=org)))
    }
}
