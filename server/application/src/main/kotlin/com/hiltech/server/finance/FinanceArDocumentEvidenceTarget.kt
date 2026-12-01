package com.hiltech.server.finance

import com.hiltech.server.documents.FinanceArDocumentEvidenceTargetPort
import com.hiltech.server.documents.FinanceArDocumentSource
import com.hiltech.server.documents.FinanceArDocumentTarget
import com.hiltech.server.platform.ProductApiException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.util.UUID

@Component
class FinanceArDocumentEvidenceTarget(
    private val jdbc: JdbcTemplate,
    private val candidate: FinanceArInvoiceCandidateService,
    private val issuance: FinanceArInvoiceIssuanceService,
) : FinanceArDocumentEvidenceTargetPort {
    override fun authorizedSource(actor: UUID, type: FinanceArDocumentTarget, id: UUID): FinanceArDocumentSource? =
        try {
            when (type) {
                FinanceArDocumentTarget.FINANCE_CLIENT_BILLING_MILESTONE -> {
                    val org = jdbc.query(
                        "SELECT organization_id FROM commercial_opportunity WHERE id=?",
                        { row, _ -> row.getObject(1, UUID::class.java) }, id,
                    ).singleOrNull()
                    org?.let { FinanceArDocumentSource(it, candidate.billingDocumentSource(actor, it, id)) }
                }
                FinanceArDocumentTarget.FINANCE_AR_ISSUED_INVOICE -> issuance.invoiceDocumentSource(actor, id)
            }
        } catch (e: ProductApiException) {
            if (e.status == HttpStatus.NOT_FOUND) null else throw e
        }
}
