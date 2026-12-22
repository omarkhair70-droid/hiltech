package com.hiltech.server.documents

import java.util.UUID

enum class FinanceArDocumentTarget {
    FINANCE_CLIENT_BILLING_MILESTONE,
    FINANCE_AR_ISSUED_INVOICE,
    FINANCE_CONTRACT_TERMINATION,
    FINANCE_SUPPLIER_CREDIT_NOTE_PDF;

    companion object {
        fun from(value: String): FinanceArDocumentTarget? = entries.firstOrNull { it.name == value }
    }
}

data class FinanceArDocumentSource(val organizationId: UUID, val sourceVersion: String)

interface FinanceArDocumentEvidenceTargetPort {
    fun authorizedSource(
        actor: UUID, type: FinanceArDocumentTarget, id: UUID,
    ): FinanceArDocumentSource?
}
