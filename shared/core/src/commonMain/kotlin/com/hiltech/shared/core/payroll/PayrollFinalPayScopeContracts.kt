package com.hiltech.shared.core.payroll

import kotlinx.serialization.Serializable

const val PAYROLL_FINAL_PAY_SCOPE_SUBJECT = "PAYROLL_FINAL_PAY_SCOPE"

@Serializable
data class PayrollFinalPayScopeRequestDto(val operationId: String, val caseId: String, val caseVersion: Long, val documentId: String)

@Serializable
data class PayrollFinalPayScopeDocumentDto(val id: String, val title: String? = null, val issuedOn: String)

@Serializable
data class PayrollFinalPayScopeCaseDto(
    val caseId: String, val caseVersion: Long, val employeeId: String, val employeeName: String,
    val lastWorkingDate: String, val state: String, val sourcesReady: Boolean, val documents: List<PayrollFinalPayScopeDocumentDto>,
)

@Serializable
data class PayrollFinalPayScopesDto(val organizationId: String, val periodId: String, val canPrepare: Boolean, val cases: List<PayrollFinalPayScopeCaseDto>)

@Serializable
data class PayrollFinalPayScopeReviewDto(
    val scopeId: String, val caseId: String, val caseVersion: Long, val employeeName: String,
    val lastWorkingDate: String, val periodStart: String, val periodEnd: String,
    val documentTitle: String? = null, val documentIssuedOn: String, val documentSha256: String,
    val compensationReference: String, val financeReference: String, val statutoryReference: String,
)

private val finalPayIdPattern = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
internal fun finalPayUuid(value: String) = finalPayIdPattern.matches(value)

internal fun PayrollFinalPayScopesDto.matches(organization: String, period: String): Boolean =
    organizationId == organization && periodId == period && cases.distinctBy { it.caseId }.size == cases.size &&
        cases.all { row ->
            finalPayUuid(row.caseId) && finalPayUuid(row.employeeId) && row.caseVersion > 0 && row.employeeName.isNotBlank() &&
                row.documents.distinctBy { it.id }.size == row.documents.size && row.documents.all { finalPayUuid(it.id) } &&
                (row.documents.isEmpty() || (canPrepare && row.sourcesReady))
        }

internal fun PayrollFinalPayReadinessDto.matches(row: PayrollFinalPayScopeCaseDto): Boolean =
    offboardingCaseId == row.caseId && employeeId == row.employeeId && lastWorkingDate == row.lastWorkingDate
