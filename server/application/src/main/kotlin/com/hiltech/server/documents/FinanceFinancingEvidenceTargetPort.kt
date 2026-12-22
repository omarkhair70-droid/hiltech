package com.hiltech.server.documents

import java.util.UUID

/** Private Evidence belongs to a pre-upload immutable financing receipt draft. */
data class FinanceFinancingEvidenceTarget(val id:UUID,val organizationId:UUID,val preparedBy:UUID)
interface FinanceFinancingEvidenceTargetPort {
    fun loadTarget(id:UUID):FinanceFinancingEvidenceTarget?
    fun canReserve(actor:UUID,target:FinanceFinancingEvidenceTarget):Boolean
    fun canAccess(actor:UUID,target:FinanceFinancingEvidenceTarget):Boolean
}
