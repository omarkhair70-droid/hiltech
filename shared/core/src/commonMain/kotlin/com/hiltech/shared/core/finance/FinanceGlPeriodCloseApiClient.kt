package com.hiltech.shared.core.finance

import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import com.hiltech.shared.core.approval.ApprovalRequestDto
import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
data class FinanceGlPeriodCloseOperationDto(val operationId:String)

@Serializable
data class FinanceGlPeriodCloseReviewSnapshotDto(
    val organizationId: String,
    val periodId: String,
    val journalCount: Long,
    val ledgerSnapshotSha256: String,
    val sourceVersion: Long,
    val policyKey: String,
    val policyVersion: Int,
    val checklistSha256: String? = null,
    val companyCertificationId: String? = null,
    val checks: List<FinancePeriodReadinessCheckDto> = emptyList(),
)

@Serializable
data class FinanceGlPeriodCloseReviewDetailDto(
    val approvalRequestId: String,
    val snapshot: FinanceGlPeriodCloseReviewSnapshotDto,
    val dateStart: String,
    val dateEnd: String,
)

internal const val FINANCE_PERIOD_CLOSE_REVIEW_SUBJECT = "FINANCE_GL_PERIOD_CLOSE"

internal fun FinanceGlPeriodCloseReviewDetailDto.matches(approval: ApprovalRequestDto): Boolean =
    approval.subjectType == FINANCE_PERIOD_CLOSE_REVIEW_SUBJECT && approval.state == "PENDING" &&
        financeLookupIdIsUuid(approvalRequestId) && approvalRequestId == approval.approvalRequestId &&
        financeLookupIdIsUuid(snapshot.organizationId) && financeLookupIdIsUuid(snapshot.periodId) &&
        snapshot.periodId == approval.subjectId && snapshot.sourceVersion == approval.subjectVersion &&
        snapshot.policyKey == approval.policyKey && snapshot.policyVersion == approval.policyVersion &&
        snapshot.journalCount >= 0 && snapshot.ledgerSnapshotSha256.matches(Regex("[0-9a-f]{64}")) &&
        (snapshot.checklistSha256?.let {
            it.matches(Regex("[0-9a-f]{64}")) && financeCloseChecksMatch(snapshot.checks, snapshot.journalCount, true)
        } ?: snapshot.checks.isEmpty()) &&
        financeValidCalendarDate(dateStart) && financeValidCalendarDate(dateEnd) && dateStart <= dateEnd

@Serializable
data class FinanceGlPeriodCloseReceiptDto(
    val organizationId:String,
    val periodId:String,
    val ledgerSnapshotSha256:String,
    val journalCount:Long,
    val sourceVersion:Long,
    val state:String,
    val approvalRequestId:String?=null,
    val periodClosureId:String?=null,
    val replayed:Boolean=false,
    val periodClosed:Boolean=false,
    val moneyTransferred:Boolean=false,
    val bankReconciled:Boolean=false,
    val checklistSha256: String? = null,
    val companyCertificationId: String? = null,
)

/**
 * Native company-Finance period closure review and actual immutable
 * completion status. Never a bank operation or revenue assertion.
 */
class FinanceGlPeriodCloseApiClient(
    private val api:HiltechApiClient,
    private val json:Json=Json { ignoreUnknownKeys=true; explicitNulls=false },
) {
    suspend fun review(approval: ApprovalRequestDto, installation: String): FinanceGlPeriodCloseReviewDetailDto {
        require(approval.subjectType == FINANCE_PERIOD_CLOSE_REVIEW_SUBJECT && approval.state == "PENDING")
        return api.request(
            method = HttpMethod.Get,
            path = "/v1/finance/period-close-reviews/" + uuid(approval.approvalRequestId),
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(FinanceGlPeriodCloseReviewDetailDto.serializer(), it) },
        ).also { check(it.matches(approval)) { "FINANCE_PERIOD_CLOSE_REVIEW_SCOPE_MISMATCH" } }
    }

    suspend fun requestReview(
        organizationId:String,periodId:String,operationId:String,
        installationId:String,
    ):FinanceGlPeriodCloseReceiptDto = command(
        organizationId,periodId,operationId,installationId,"request-close-review",
    )

    suspend fun close(
        organizationId:String,periodId:String,operationId:String,
        installationId:String,
    ):FinanceGlPeriodCloseReceiptDto = command(
        organizationId,periodId,operationId,installationId,"close",
    )

    suspend fun operatorQueue(org:String,installation:String):List<FinanceGlPeriodCloseReceiptDto> =
        api.request(
            method=HttpMethod.Get,
            path="/v1/finance/organizations/"+uuid(org)+"/periods/close/operator-queue",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(ListSerializer(FinanceGlPeriodCloseReceiptDto.serializer()),it)},
        )

    suspend fun status(
        organizationId:String,periodId:String,installationId:String,
    ):FinanceGlPeriodCloseReceiptDto =
        api.request(
            method=HttpMethod.Get,
            path=base(organizationId,periodId)+"/close",
            options=HiltechRequestOptions(installationId=installationId),
            decode={
                json.decodeFromString(
                    FinanceGlPeriodCloseReceiptDto.serializer(),it,
                )
            },
        )

    private suspend fun command(
        organizationId:String,periodId:String,operationId:String,
        installationId:String,action:String,
    ):FinanceGlPeriodCloseReceiptDto {
        require(action=="close" || action=="request-close-review")
        val operation=uuid(operationId)
        return api.request(
            method=HttpMethod.Post,
            path=base(organizationId,periodId)+"/"+action,
            options=HiltechRequestOptions(
                installationId=installationId,idempotencyKey=operation,
            ),
            requestBody=json.encodeToString(
                FinanceGlPeriodCloseOperationDto.serializer(),
                FinanceGlPeriodCloseOperationDto(operation),
            ),
            decode={
                json.decodeFromString(
                    FinanceGlPeriodCloseReceiptDto.serializer(),it,
                )
            },
        )
    }

    private fun base(org:String,period:String) =
        "/v1/finance/organizations/"+uuid(org)+"/periods/"+uuid(period)

    private fun uuid(value:String):String {
        require(Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
        ).matches(value)) { "Valid UUID required." }
        return value
    }
}
