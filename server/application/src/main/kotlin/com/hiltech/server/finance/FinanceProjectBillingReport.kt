package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

data class FinanceProjectBillingContract(
    val contractId: UUID, val contractCode: String, val contractState: String, val currency: String,
    val effectiveDate: String?, val endDate: String?, val priorContractCode: String?, val priorEndDate: String?,
    val renewalDates: String, val awardedAmount: String, val signedVariations: String, val certifiedAmount: String,
    val invoiceCount: Long, val issuedAmount: String, val postedAmount: String, val allocatedAmount: String?,
    val outstandingAmount: String?, val invoiceExceptions: Long,
)
data class FinanceProjectBillingCertificate(
    val id: UUID, val reference: String, val currency: String, val publishedOn: String, val grossValue: String,
    val deduction: String, val tax: String, val billableAmount: String, val billingState: String,
    val invoiceNumber: String?, val issuedAmount: String?, val journalId: UUID?,
    val allocatedAmount: String?, val outstandingAmount: String?,
)
data class FinanceProjectBillingReport(
    val organizationId: UUID, val projectId: UUID, val offset: Int,
    val contracts: List<FinanceProjectBillingContract>, val contractsHaveMore: Boolean,
    val certificates: List<FinanceProjectBillingCertificate>, val certificatesHaveMore: Boolean,
)

internal fun readProjectBilling(jdbc: JdbcTemplate, org: UUID, project: UUID, offset: Int): FinanceProjectBillingReport {
    val pageSize = 25
    val contracts = jdbc.query("""
        SELECT b.*,CASE WHEN t.proposal_id IS NOT NULL THEN 'TERMINATED' ELSE b.contract_state END AS lifecycle_state
        FROM finance_project_billing_contract b LEFT JOIN finance_contract_termination t
            ON t.organization_id=b.organization_id AND t.contract_id=b.contract_id
        WHERE b.organization_id=? AND b.project_id=?
        ORDER BY b.effective_date DESC NULLS LAST,b.contract_id LIMIT 26 OFFSET ?
    """.trimIndent(), { r,_ ->
        FinanceProjectBillingContract(r.getObject("contract_id",UUID::class.java),r.getString("contract_code"),
            r.getString("lifecycle_state"),r.getString("currency").trim(),r.getDate("effective_date")?.toString(),
            r.getDate("end_date")?.toString(),r.getString("prior_contract_code"),r.getDate("prior_end_date")?.toString(),
            r.getString("renewal_dates"),r.getBigDecimal("awarded_amount").toPlainString(),
            r.getBigDecimal("signed_variations").toPlainString(),r.getBigDecimal("certified_amount").toPlainString(),
            r.getLong("invoice_count"),r.getBigDecimal("issued_amount").toPlainString(),r.getBigDecimal("posted_amount").toPlainString(),
            r.getBigDecimal("allocated_amount")?.toPlainString(),r.getBigDecimal("outstanding_amount")?.toPlainString(),
            r.getLong("invoice_exceptions"))
    },org,project,offset)
    val certificates = jdbc.query("""
        SELECT b.*,(b.published_at AT TIME ZONE 'UTC')::date AS published_on FROM finance_project_billing_certificate b
        WHERE b.organization_id=? AND b.project_id=?
        ORDER BY b.published_at DESC,b.certificate_id LIMIT 26 OFFSET ?
    """.trimIndent(), { r,_ ->
        val state = r.getString("billing_state")
        FinanceProjectBillingCertificate(r.getObject("certificate_id",UUID::class.java),r.getString("certificate_reference"),
            r.getString("currency").trim(),r.getDate("published_on").toString(),r.getBigDecimal("gross_value").toPlainString(),
            r.getBigDecimal("deduction").toPlainString(),r.getBigDecimal("tax_amount").toPlainString(),
            r.getBigDecimal("billable_amount").toPlainString(),state,r.getString("invoice_number"),
            r.getBigDecimal("issued_amount")?.toPlainString(),r.getObject("journal_id",UUID::class.java),
            r.getBigDecimal("allocated_amount")?.takeIf { state=="RECEIVABLE_POSTED" }?.toPlainString(),
            r.getBigDecimal("outstanding_amount")?.takeIf { state=="RECEIVABLE_POSTED" }?.toPlainString())
    },org,project,offset)
    return FinanceProjectBillingReport(org,project,offset,contracts.take(pageSize),contracts.size>pageSize,
        certificates.take(pageSize),certificates.size>pageSize)
}
