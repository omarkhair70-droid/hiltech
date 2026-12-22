package com.hiltech.server.documents

import java.util.UUID

/** A valuation document belongs to the existing, approved positive stocktake movement. */
data class FinanceStocktakeValuationTarget(val id:UUID,val organizationId:UUID,val movementId:UUID,val appliedBy:UUID)
interface FinanceStocktakeValuationTargetPort {
    fun loadTarget(id:UUID):FinanceStocktakeValuationTarget?
    fun canReserve(actor:UUID,target:FinanceStocktakeValuationTarget):Boolean
    fun canAccess(actor:UUID,target:FinanceStocktakeValuationTarget):Boolean
}
