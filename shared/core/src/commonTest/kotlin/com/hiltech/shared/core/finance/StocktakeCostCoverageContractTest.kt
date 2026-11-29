package com.hiltech.shared.core.finance

import kotlin.test.*

class StocktakeCostCoverageContractTest {
    private val id="aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val other="11111111-2222-4333-8444-555555555555"
    private val row=FinanceStockCostCoverageRowDto(id,id,"SYNTH","Synthetic item","ADJUSTMENT","0.123456","M","2026-11-23",
        "SHORTAGE_COST_REQUIRED",fromLocationCode="BIN",adjustmentId=id,adjustmentApprovalId=other,
        adjustmentDelta="-0.123456",adjustmentExpectedQuantity="10.123456",adjustmentCountedQuantity="10")
    private fun page(r:FinanceStockCostCoverageRowDto)=FinanceStockCostCoveragePageDto(id,0,false,
        listOf(FinanceStockCostCoverageCountDto(r.costState,1)),listOf(r))
    @Test fun exactSignedCountAndApprovalAreRequired(){
        assertTrue(financeStockCoverageMatches(page(row),id,0))
        assertFalse(financeStockCoverageMatches(page(row.copy(adjustmentCountedQuantity="10.000001")),id,0))
        assertFalse(financeStockCoverageMatches(page(row.copy(adjustmentApprovalId=null)),id,0))
        assertFalse(financeStockCoverageMatches(page(row.copy(carryingAmount="0")),id,0))
        val surplus=row.copy(costState="SURPLUS_VALUATION_REQUIRED",fromLocationCode=null,toLocationCode="BIN",
            adjustmentDelta="0.123456",adjustmentExpectedQuantity="10",adjustmentCountedQuantity="10.123456")
        assertTrue(financeStockCoverageMatches(page(surplus),id,0))
        assertFalse(financeStockCoverageMatches(page(surplus.copy(adjustmentDelta="-0.123456")),id,0))
        assertFalse(financeStockCoverageMatches(page(surplus.copy(carryingAmount="12")),id,0))
        val valued=row.copy(costState="SHORTAGE_COST_ALLOCATED",currency="EGP",carryingAmount="12.5",inventoryAccountId=id,
            journalId=id,sourceReference="SYNTHETIC-VAL",sourceMovementId=other,flowId=other)
        assertTrue(financeStockCoverageMatches(page(valued),id,0))
        assertFalse(financeStockCoverageMatches(page(valued.copy(adjustmentDelta="0.123456")),id,0))
    }
}
