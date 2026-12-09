package com.hiltech.shared.core.approval

import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import com.hiltech.shared.core.projects.ProjectProgressCertificateDto
import com.hiltech.shared.core.projects.ProjectVariationDto
import com.hiltech.shared.core.service.ContractSlaPolicyDto
import com.hiltech.shared.core.service.PreventiveScheduleDto
import com.hiltech.shared.core.service.ServiceDeliveryEvidencePageDto
import com.hiltech.shared.core.warehouse.AssetRetirementDto
import com.hiltech.shared.core.warehouse.SupplierReturnClaimDto
import com.hiltech.shared.core.finance.ServicePayableRecordDto
import com.hiltech.shared.core.finance.SupplierPaymentDto
import com.hiltech.shared.core.finance.SupplierCreditReviewDto
import com.hiltech.shared.core.finance.SupplierBankReturnDto
import com.hiltech.shared.core.finance.SupplierCreditAdjustmentRowDto
import com.hiltech.shared.core.finance.AssetAccountingRowDto
import com.hiltech.shared.core.finance.AssetCertificationDto
import com.hiltech.shared.core.finance.CompanyPeriodCertificationDto
import com.hiltech.shared.core.finance.RenewalBillingMilestoneDto
import com.hiltech.shared.core.finance.TerminationReviewDto
import com.hiltech.shared.core.finance.RetentionReviewDto
import com.hiltech.shared.core.finance.ProjectCostDistributionDto
import com.hiltech.shared.core.finance.SupplierClaimRowDto
import com.hiltech.shared.core.finance.SupplierCreditProofPageDto
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.Json

class ApprovalApiClient(
    private val api: HiltechApiClient,
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        },
) {
    internal suspend fun finalPayScopeReview(id: String, installation: String): com.hiltech.shared.core.payroll.PayrollFinalPayScopeReviewDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/payroll/final-pay-scope-reviews/$id",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(com.hiltech.shared.core.payroll.PayrollFinalPayScopeReviewDto.serializer(), it) })
    }

    internal suspend fun projectCostDistributionReview(id: String, installation: String): ProjectCostDistributionDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/project-cost-distribution-reviews/$id",
            options=HiltechRequestOptions(installationId=installation),
            decode={ json.decodeFromString(ProjectCostDistributionDto.serializer(),it) })
    }

    internal suspend fun servicePayableReview(id: String, installation: String): ServicePayableRecordDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/service-payable-reviews/$id",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(ServicePayableRecordDto.serializer(), it) })
            .also { check(it.state == "PENDING" && !it.canPost && it.journalId == null) }
    }

    internal suspend fun companyPeriodCertificationReview(id: String,installation: String): CompanyPeriodCertificationDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get,"/v1/finance/company-period-certification-reviews/$id",
            HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(CompanyPeriodCertificationDto.serializer(),it)})
    }

    internal suspend fun projectRetentionReview(id: String, installation: String): RetentionReviewDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/project-retention-reviews/$id",
            options=HiltechRequestOptions(installationId=installation),
            decode={ json.decodeFromString(RetentionReviewDto.serializer(),it) })
    }

    internal suspend fun contractTerminationReview(id: String, installation: String): TerminationReviewDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/contract-termination-reviews/$id",
            options=HiltechRequestOptions(installationId=installation),
            decode={ json.decodeFromString(TerminationReviewDto.serializer(),it) })
    }

    internal suspend fun renewalBillingReview(id: String, installation: String): RenewalBillingMilestoneDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/renewal-billing-reviews/$id",
            options=HiltechRequestOptions(installationId=installation),
            decode={ json.decodeFromString(RenewalBillingMilestoneDto.serializer(),it) })
    }

    internal suspend fun supplierCreditAdjustmentReview(id: String, installation: String): SupplierCreditAdjustmentRowDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/supplier-credit-adjustment-reviews/$id",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(SupplierCreditAdjustmentRowDto.serializer(), it) })
    }

    internal suspend fun supplierClaimReview(id: String, installation: String): SupplierClaimRowDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/supplier-commercial-claim-reviews/$id",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(SupplierClaimRowDto.serializer(), it) })
    }

    internal suspend fun fixedAssetAccountingReview(id: String, installation: String): AssetAccountingRowDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get, "/v1/finance/fixed-asset-accounting-reviews/$id",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(AssetAccountingRowDto.serializer(), it) })
    }

    internal suspend fun assetCertificationReview(id: String, installation: String): AssetCertificationDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get,"/v1/finance/asset-certification-reviews/$id",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(AssetCertificationDto.serializer(),it)})
            .also { check(it.approvalId==id && it.state=="PENDING") }
    }

    internal suspend fun supplierBankReturnReview(id:String,installation:String):SupplierBankReturnDto {
        require(APPROVAL_ID_PATTERN.matches(id))
        return api.request(HttpMethod.Get,"/v1/supplier-bank-return-reviews/$id",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(SupplierBankReturnDto.serializer(),it)})
    }

    internal suspend fun supplierCreditReview(approvalId:String,installation:String):SupplierCreditReviewDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(HttpMethod.Get,"/v1/supplier-credit-note-reviews/$approvalId",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(SupplierCreditReviewDto.serializer(),it)})
    }

    internal suspend fun supplierCreditProof(approvalId:String,index:Int,installation:String):SupplierCreditProofPageDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId) && index in 0..499)
        return api.request(HttpMethod.Get,"/v1/supplier-credit-note-reviews/$approvalId/pages/$index",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(SupplierCreditProofPageDto.serializer(),it)})
    }

    internal suspend fun supplierPaymentReview(approvalId: String, installation: String): SupplierPaymentDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(HttpMethod.Get, "/v1/supplier-payment-reviews/$approvalId",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(SupplierPaymentDto.serializer(), it) })
    }

    internal suspend fun supplierReturnReview(approvalId: String, installation: String): SupplierReturnClaimDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(HttpMethod.Get, "/v1/supplier-return-reviews/$approvalId",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(SupplierReturnClaimDto.serializer(), it) })
    }

    internal suspend fun retirementReview(approvalId: String, installation: String): AssetRetirementDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(HttpMethod.Get, "/v1/asset-retirement-reviews/$approvalId",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(AssetRetirementDto.serializer(), it) })
    }

    internal suspend fun variationReview(approvalId: String, installation: String): ProjectVariationDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(HttpMethod.Get, "/v1/contract-variation-reviews/$approvalId",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(ProjectVariationDto.serializer(), it) })
    }

    internal suspend fun preventiveReview(approvalId: String, installation: String): PreventiveScheduleDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(HttpMethod.Get, "/v1/preventive-schedule-reviews/$approvalId",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(PreventiveScheduleDto.serializer(), it) })
    }

    internal suspend fun preventiveCancellationPage(
        approvalId: String, index: Int, installation: String,
    ): ServiceDeliveryEvidencePageDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId) && index in 0..499)
        return api.request(HttpMethod.Post, "/v1/preventive-schedule-reviews/$approvalId/pages/$index",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString<ServiceDeliveryEvidencePageDto>(it) })
    }

    internal suspend fun slaReview(approvalId:String,installation:String):ContractSlaPolicyDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(HttpMethod.Get,"/v1/contract-sla-reviews/$approvalId",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(ContractSlaPolicyDto.serializer(),it)})
    }
    internal suspend fun progressReview(approvalId: String, installation: String): ProjectProgressCertificateDto {
        require(APPROVAL_ID_PATTERN.matches(approvalId))
        return api.request(
            method=HttpMethod.Get,path="/v1/progress-certificate-reviews/$approvalId",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(ProjectProgressCertificateDto.serializer(),it)},
        )
    }
    suspend fun assigned(
        installationId: String,
        limit: Int = 50,
        cursor: String? = null,
    ): AssignedApprovalPageDto {
        require(limit in 1..100)

        val path =
            buildString {
                append(
                    "/v1/approvals/assigned?limit=",
                )
                append(limit)
                cursor
                    ?.takeIf {
                        it.isNotBlank()
                    }
                    ?.let {
                        require(
                            CURSOR_PATTERN
                                .matches(it),
                        ) {
                            "Approval cursor contains unsupported characters."
                        }
                        append("&cursor=")
                        append(it)
                    }
            }

        return api.request(
            method = HttpMethod.Get,
            path = path,
            options =
                HiltechRequestOptions(
                    installationId =
                        installationId,
                ),
            decode = {
                json.decodeFromString(
                    AssignedApprovalPageDto
                        .serializer(),
                    it,
                )
            },
        )
    }

    suspend fun one(
        approvalRequestId: String,
        installationId: String,
    ): ApprovalRequestDto {
        require(
            APPROVAL_ID_PATTERN.matches(
                approvalRequestId,
            ),
        )

        return api.request(
            method = HttpMethod.Get,
            path =
                "/v1/approvals/" +
                    approvalRequestId,
            options =
                HiltechRequestOptions(
                    installationId =
                        installationId,
                ),
            decode = {
                json.decodeFromString(
                    ApprovalRequestDto
                        .serializer(),
                    it,
                )
            },
        )
    }

    suspend fun decide(
        approvalRequestId: String,
        request:
            ApprovalDecisionRequestDto,
        installationId: String,
    ): ApprovalDecisionResponseDto {
        require(
            APPROVAL_ID_PATTERN.matches(
                approvalRequestId,
            ),
        )
        require(
            APPROVAL_ID_PATTERN.matches(
                request.operationId,
            ),
        )
        require(
            request.decision in
                setOf(
                    "APPROVE",
                    "REJECT",
                    "REQUEST_CHANGE",
                ),
        )

        return api.request(
            method = HttpMethod.Post,
            path =
                "/v1/approvals/" +
                    approvalRequestId +
                    "/decisions",
            options =
                HiltechRequestOptions(
                    installationId =
                        installationId,
                    idempotencyKey =
                        request.operationId,
                ),
            requestBody =
                json.encodeToString(
                    ApprovalDecisionRequestDto
                        .serializer(),
                    request,
                ),
            decode = {
                json.decodeFromString(
                    ApprovalDecisionResponseDto
                        .serializer(),
                    it,
                )
            },
        )
    }

    companion object {
        private val APPROVAL_ID_PATTERN =
            Regex(
                "^[0-9a-fA-F-]{36}$",
            )
        private val CURSOR_PATTERN =
            Regex(
                "^[A-Za-z0-9_.-]{1,4096}$",
            )
    }
}
