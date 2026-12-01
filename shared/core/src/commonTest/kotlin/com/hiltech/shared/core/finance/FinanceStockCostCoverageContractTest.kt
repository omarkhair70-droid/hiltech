package com.hiltech.shared.core.finance

import kotlin.test.*

class FinanceStockCostCoverageContractTest {
    private val org="aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val id="11111111-2222-4333-8444-555555555555"
    private val unknown=FinanceStockCostCoverageRowDto(id,id,"SYNTH-PC","Synthetic stock","INITIALIZE_OPENING","3","PC","2026-11-23","OPENING_COST_REQUIRED")
    private fun page(row:FinanceStockCostCoverageRowDto)=FinanceStockCostCoveragePageDto(org,0,false,
        listOf(FinanceStockCostCoverageCountDto(row.costState,1)),listOf(row))
    @Test fun missingCostIsNotZeroOrAClosingValue(){
        assertTrue(financeStockCoverageMatches(page(unknown),org,0))
        assertFalse(financeStockCoverageMatches(page(unknown.copy(carryingAmount="0")),org,0))
        assertFalse(financeStockCoverageMatches(page(unknown).copy(isClosingValuation=true),org,0))
        assertFalse(financeStockCoverageMatches(page(unknown),id,0))
    }
    @Test fun verifiedCostNeedsExactJournalAndMovementType(){
        val known=unknown.copy(costState="OPENING_VALUED",currency="EGP",carryingAmount="100.25",
            inventoryAccountId=id,journalId=id,sourceReference="SYNTH-OPENING")
        assertTrue(financeStockCoverageMatches(page(known),org,0))
        assertFalse(financeStockCoverageMatches(page(known.copy(journalId=null)),org,0))
        assertFalse(financeStockCoverageMatches(page(known.copy(movementType="CONSUME")),org,0))
        assertFalse(financeStockCoverageMatches(page(known.copy(costState="PURCHASE_VALUED")),org,0))
        assertTrue(financeStockCoverageMatches(page(known.copy(costState="PURCHASE_VALUED",movementType="RECEIVE",purchaseOrderId=id)),org,0))
    }
    @Test fun replacementCostNeedsOriginalLayerWithoutInventingAPurchaseOrder() {
        val pending = unknown.copy(costState="SUPPLIER_REPLACEMENT_COST_REQUIRED", movementType="RECEIVE")
        assertTrue(financeStockCoverageMatches(page(pending),org,0))
        assertFalse(financeStockCoverageMatches(page(pending.copy(purchaseOrderId=id)),org,0))
        val transferred = pending.copy(costState="SUPPLIER_REPLACEMENT_COST_TRANSFERRED",currency="EGP",
            carryingAmount="100.25",inventoryAccountId=id,journalId=id,sourceReference="SYNTH-REPLACEMENT",
            flowId=id,sourceMovementId=org)
        assertTrue(financeStockCoverageMatches(page(transferred),org,0))
        assertFalse(financeStockCoverageMatches(page(transferred.copy(sourceMovementId=id)),org,0))
        assertFalse(financeStockCoverageMatches(page(transferred.copy(journalId=null)),org,0))
    }
}
