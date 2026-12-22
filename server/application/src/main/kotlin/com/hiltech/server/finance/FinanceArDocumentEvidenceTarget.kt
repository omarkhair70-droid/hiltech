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
    private val supplierPayment: SupplierPaymentApprovalSource,
    private val termination: FinanceContractTerminationSource,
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
                FinanceArDocumentTarget.FINANCE_CONTRACT_TERMINATION -> termination.documentSource(actor,id)
                FinanceArDocumentTarget.FINANCE_AR_ISSUED_INVOICE -> issuance.invoiceDocumentSource(actor, id)
                FinanceArDocumentTarget.FINANCE_SUPPLIER_CREDIT_NOTE_PDF -> jdbc.query("""
                    SELECT n.organization_id,j.ledger_fingerprint_sha256 FROM finance_supplier_credit_note_current n
                    JOIN finance_ap_posted_journal j ON j.organization_id=n.organization_id AND j.id=n.payable_journal_id
                    JOIN finance_supplier_credit_note_source s ON s.organization_id=n.organization_id AND s.response_id=n.response_id
                        AND s.payable_journal_id=n.payable_journal_id
                    WHERE n.id=? AND n.recorded_by=?
                """.trimIndent(), { r, _ -> FinanceArDocumentSource(r.getObject(1, UUID::class.java), r.getString(2)) }, id, actor)
                    .singleOrNull()?.takeIf { supplierPayment.authorized(actor, it.organizationId, "preparer") }
            }
        } catch (e: ProductApiException) {
            if (e.status == HttpStatus.NOT_FOUND) null else throw e
        }
}
