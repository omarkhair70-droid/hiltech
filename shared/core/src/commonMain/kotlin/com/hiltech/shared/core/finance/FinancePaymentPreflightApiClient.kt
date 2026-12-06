package com.hiltech.shared.core.finance

import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLQueryComponent
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
data class FinancePaymentPreflightRowDto(
    val sourcePayableCandidateId: String,
    val supplierOrganizationId: String,
    val supplierInvoiceId: String,
    val invoiceNumber: String,
    val amount: String,
    val currency: String,
    val sourceSha256: String,
    val accountingSourceState: String,
    val sourceCurrent: Boolean,
    val blockingReasons: List<String>,
    val actionablePaymentInstruction: Boolean = false,
    val paymentExecutionAvailable: Boolean = false,
    val postedBalance: FinancePostedSupplierBalanceDto? = null,
)

@Serializable
data class FinancePostedSupplierBalanceDto(
    val payableCandidateId: String,
    val journalId: String,
    val currency: String,
    val grossAmount: String,
    val allocatedAmount: String,
    val outstandingAmount: String? = null,
    val accountingState: String,
)

@Serializable
data class FinancePaymentPreflightReportDto(
    val organizationId: String,
    val observedAt: String,
    val sourceType: String,
    val rows: List<FinancePaymentPreflightRowDto>,
    val paymentInstructionEnabled: Boolean = false,
    val approvalEnabled: Boolean = false,
    val bankExecutionEnabled: Boolean = false,
    val matchedBankStatements: Int? = null,
    val paymentResultsObserved: Int? = null,
    val paymentResultEvidenceSource: String,
    val possibleUnreturnedSources: Boolean = false,
)

@Serializable
data class FinanceCandidatePulseGroupDto(
    val currency: String,
    val reviewCandidateCount: Int,
    val reviewCandidateTotal: String,
    val sourceChangedCount: Int,
    val postedPayables: Int? = null,
    val approvedPayments: Int? = null,
    val executedPayments: Int? = null,
)

@Serializable
data class FinanceCandidatePulseDto(
    val organizationId: String,
    val observedAt: String,
    val dataSemantics: String,
    val sourceItems: Int,
    val groupsByCurrency: List<FinanceCandidatePulseGroupDto>,
    val actualBankBalanceKnown: Boolean = false,
    val reconciliationAvailable: Boolean = false,
)

/**
 * Finance diagnostic views and manually signed payment instructions.
 * No bank transfer execution route is exposed by this client.
 */
class FinancePaymentPreflightApiClient(
    private val api: HiltechApiClient,
    private val json: Json = Json { ignoreUnknownKeys = true; explicitNulls = false },
) {
    internal suspend fun servicePayables(org: String, device: String, offset: Int): ServicePayablePageDto {
        require(offset in 0..100_000)
        return api.request(HttpMethod.Get, "/v1/finance/organizations/${uuid(org)}/service-payables?offset=$offset",
            options = HiltechRequestOptions(installationId = device),
            decode = { json.decodeFromString(ServicePayablePageDto.serializer(), it) })
            .also { check(it.organizationId == org && it.records.size <= 25 && it.records.all { row -> row.organizationId == org }) }
    }

    internal suspend fun requestServicePayable(org: String, input: ServicePayableRequestDto, device: String): ServicePayableRecordDto =
        servicePayableCommand(org, "", input.operationId, json.encodeToString(ServicePayableRequestDto.serializer(), input), device)
            .also { check(it.originalId == input.originalId && it.action == (if (input.originalId == null) "RECOGNIZE" else "REVERSE")) }

    internal suspend fun postServicePayable(org: String, id: String, operation: String, device: String): ServicePayableRecordDto =
        servicePayableCommand(org, "/${uuid(id)}/post", operation, json.encodeToString(PostSupplierClaimDto.serializer(), PostSupplierClaimDto(operation)), device)
            .also { check(it.id == id && it.state == "POSTED" && it.journalId != null) }

    internal suspend fun postedServicePayable(org: String, journal: String, device: String): ServicePayableRecordDto =
        api.request(HttpMethod.Get, "/v1/finance/organizations/${uuid(org)}/service-payables/journals/${uuid(journal)}",
            options = HiltechRequestOptions(installationId = device),
            decode = { json.decodeFromString(ServicePayableRecordDto.serializer(), it) })
            .also { check(it.organizationId == org && it.state == "POSTED" && it.journalId == journal && !it.canPost) }

    private suspend fun servicePayableCommand(org: String, path: String, operation: String, body: String, device: String): ServicePayableRecordDto =
        api.request(HttpMethod.Post, "/v1/finance/organizations/${uuid(org)}/service-payables$path",
            options = HiltechRequestOptions(installationId = device, idempotencyKey = uuid(operation)), requestBody = body,
            decode = { json.decodeFromString(ServicePayableRecordDto.serializer(), it) })
            .also { check(it.organizationId == org) }

    internal suspend fun instructions(org: String, device: String): SupplierPaymentPageDto =
        api.request(HttpMethod.Get, "/v1/finance/organizations/${uuid(org)}/supplier-payment-instructions",
            options = HiltechRequestOptions(installationId = device),
            decode = { json.decodeFromString(SupplierPaymentPageDto.serializer(), it) })

    internal suspend fun preparePayment(org: String, input: PrepareSupplierPaymentDto, device: String): SupplierPaymentDto =
        paymentCommand(org, "", input.operationId, json.encodeToString(PrepareSupplierPaymentDto.serializer(), input), device)

    internal suspend fun recordPayment(org: String, id: String, input: RecordSupplierPaymentDto, device: String): SupplierPaymentDto =
        paymentCommand(org, "/${uuid(id)}/events", input.operationId, json.encodeToString(RecordSupplierPaymentDto.serializer(), input), device)

    private suspend fun paymentCommand(org: String, suffix: String, operation: String, body: String, device: String): SupplierPaymentDto =
        api.request(HttpMethod.Post, "/v1/finance/organizations/${uuid(org)}/supplier-payment-instructions$suffix",
            options = HiltechRequestOptions(installationId = device, idempotencyKey = uuid(operation)), requestBody = body,
            decode = { json.decodeFromString(SupplierPaymentDto.serializer(), it) })

    internal suspend fun supplierCreditNotes(org:String,device:String):SupplierCreditNotePageDto =
        api.request(HttpMethod.Get,"/v1/finance/organizations/${uuid(org)}/supplier-credit-notes",
            options=HiltechRequestOptions(installationId=device),
            decode={json.decodeFromString(SupplierCreditNotePageDto.serializer(),it)})

    internal suspend fun recordSupplierCreditNote(org:String,input:RecordSupplierCreditNoteDto,device:String):SupplierCreditNotePageDto =
        api.request(HttpMethod.Post,"/v1/finance/organizations/${uuid(org)}/supplier-credit-notes",
            options=HiltechRequestOptions(installationId=device,idempotencyKey=uuid(input.operationId)),
            requestBody=json.encodeToString(RecordSupplierCreditNoteDto.serializer(),input),
            decode={json.decodeFromString(SupplierCreditNotePageDto.serializer(),it)})

    internal suspend fun requestSupplierCreditReview(org:String,note:String,input:RequestSupplierCreditReviewDto,device:String):SupplierCreditReviewDto =
        api.request(HttpMethod.Post,"/v1/finance/organizations/${uuid(org)}/supplier-credit-notes/${uuid(note)}/review",
            options=HiltechRequestOptions(installationId=device,idempotencyKey=uuid(input.operationId)),
            requestBody=json.encodeToString(RequestSupplierCreditReviewDto.serializer(),input),
            decode={json.decodeFromString(SupplierCreditReviewDto.serializer(),it)})

    internal suspend fun postSupplierCredit(org:String,note:String,input:PostSupplierCreditDto,device:String):SupplierCreditPostingDto =
        api.request(HttpMethod.Post,"/v1/finance/organizations/${uuid(org)}/supplier-credit-notes/${uuid(note)}/post",
            options=HiltechRequestOptions(installationId=device,idempotencyKey=uuid(input.operationId)),
            requestBody=json.encodeToString(PostSupplierCreditDto.serializer(),input),
            decode={json.decodeFromString(SupplierCreditPostingDto.serializer(),it)})

    internal suspend fun supplierCreditAdjustments(org: String, device: String): SupplierCreditAdjustmentPageDto =
        api.request(HttpMethod.Get, "/v1/finance/organizations/${uuid(org)}/supplier-credit-adjustments",
            options = HiltechRequestOptions(installationId = device),
            decode = { json.decodeFromString(SupplierCreditAdjustmentPageDto.serializer(), it) })
            .also { check(it.organizationId == org) }

    internal suspend fun prepareSupplierCreditAdjustment(org: String, input: SupplierCreditAdjustmentDraftDto, device: String): SupplierCreditAdjustmentRowDto =
        adjustmentCommand(org, "", input.operationId, json.encodeToString(SupplierCreditAdjustmentDraftDto.serializer(), input), device)
            .also { check(it.creditId == input.creditId && it.action == input.action) }

    internal suspend fun postSupplierCreditAdjustment(org: String, id: String, operation: String, device: String): SupplierCreditAdjustmentRowDto =
        adjustmentCommand(org, "/${uuid(id)}/post", operation,
            json.encodeToString(PostSupplierCreditAdjustmentDto.serializer(), PostSupplierCreditAdjustmentDto(operation)), device)
            .also { check(it.id == id && it.state == "POSTED" && it.journalId != null) }

    private suspend fun adjustmentCommand(org: String, suffix: String, operation: String, body: String, device: String): SupplierCreditAdjustmentRowDto =
        api.request(HttpMethod.Post, "/v1/finance/organizations/${uuid(org)}/supplier-credit-adjustments$suffix",
            options = HiltechRequestOptions(installationId = device, idempotencyKey = uuid(operation)), requestBody = body,
            decode = { json.decodeFromString(SupplierCreditAdjustmentRowDto.serializer(), it) })

    internal suspend fun supplierClaims(org: String, device: String): SupplierClaimPageDto =
        api.request(HttpMethod.Get, "/v1/finance/organizations/${uuid(org)}/supplier-commercial-claims",
            options = HiltechRequestOptions(installationId = device),
            decode = { json.decodeFromString(SupplierClaimPageDto.serializer(), it) })
            .also { check(it.organizationId == org) }

    internal suspend fun postedSupplierClaim(org: String, proposal: String, device: String): SupplierClaimRowDto =
        api.request(HttpMethod.Get, "/v1/finance/organizations/${uuid(org)}/supplier-commercial-claims/${uuid(proposal)}",
            options = HiltechRequestOptions(installationId = device),
            decode = { json.decodeFromString(SupplierClaimRowDto.serializer(), it) })
            .also { check(it.id == proposal && it.state == "POSTED" && it.journalId != null) }

    internal suspend fun prepareSupplierClaim(org: String, input: SupplierClaimDraftDto, device: String): SupplierClaimRowDto =
        claimCommand(org, "", input.operationId, json.encodeToString(SupplierClaimDraftDto.serializer(), input), device)
            .also { check(it.reversalId == input.reversalId && it.action == input.action) }

    internal suspend fun postSupplierClaim(org: String, id: String, operation: String, device: String): SupplierClaimRowDto =
        claimCommand(org, "/${uuid(id)}/post", operation,
            json.encodeToString(PostSupplierClaimDto.serializer(), PostSupplierClaimDto(operation)), device)
            .also { check(it.id == id && it.state == "POSTED" && it.journalId != null) }

    internal suspend fun correctSupplierRefund(org: String, journal: String, input: SupplierClaimCorrectionDto, device: String): SupplierClaimRowDto =
        claimCommand(org, "/refunds/${uuid(journal)}/correct", input.operationId,
            json.encodeToString(SupplierClaimCorrectionDto.serializer(), input), device)
            .also { check(it.action == "VOID_REFUND") }

    internal suspend fun reverseSupplierDispatchLoss(org: String, journal: String, input: SupplierClaimCorrectionDto, device: String): SupplierClaimRowDto =
        claimCommand(org,"/dispatch-losses/${uuid(journal)}/reverse",input.operationId,
            json.encodeToString(SupplierClaimCorrectionDto.serializer(),input),device)
            .also { check(it.action=="VOID_LOSS" && it.originalLossId==journal) }

    internal suspend fun prepareSupplierDispatchLoss(org: String, input: SupplierDispatchLossDraftDto, device: String): SupplierClaimRowDto =
        claimCommand(org,"/dispatch-losses",input.operationId,json.encodeToString(SupplierDispatchLossDraftDto.serializer(),input),device)
            .also { check(it.action=="DISPATCH_LOSS" && it.dispatchResponseId==input.responseId) }

    private suspend fun claimCommand(org: String, suffix: String, operation: String, body: String, device: String): SupplierClaimRowDto =
        api.request(HttpMethod.Post, "/v1/finance/organizations/${uuid(org)}/supplier-commercial-claims$suffix",
            options = HiltechRequestOptions(installationId = device, idempotencyKey = uuid(operation)), requestBody = body,
            decode = { json.decodeFromString(SupplierClaimRowDto.serializer(), it) })

    internal suspend fun supplierBankReturns(org:String,device:String):SupplierBankReturnPageDto =
        api.request(HttpMethod.Get,"/v1/finance/organizations/${uuid(org)}/supplier-bank-returns",
            options=HiltechRequestOptions(installationId=device),
            decode={json.decodeFromString(SupplierBankReturnPageDto.serializer(),it)})

    internal suspend fun prepareSupplierBankReturn(org:String,input:SupplierBankReturnDraftDto,device:String):SupplierBankReturnDto =
        bankReturnCommand(org,"",input.operationId,json.encodeToString(SupplierBankReturnDraftDto.serializer(),input),device)

    internal suspend fun prepareSupplierBankReturnCorrection(org:String,input:SupplierBankReturnCorrectionDto,device:String):SupplierBankReturnDto {
        uuid(input.originalReturnId)
        return bankReturnCommand(org,"/corrections",input.operationId,json.encodeToString(SupplierBankReturnCorrectionDto.serializer(),input),device)
            .also { check(it.correctionOf == input.originalReturnId) }
    }

    internal suspend fun postSupplierBankReturn(org:String,id:String,input:PostSupplierCreditDto,device:String):SupplierBankReturnDto =
        bankReturnCommand(org,"/${uuid(id)}/post",input.operationId,json.encodeToString(PostSupplierCreditDto.serializer(),input),device)

    private suspend fun bankReturnCommand(org:String,suffix:String,operation:String,body:String,device:String):SupplierBankReturnDto =
        api.request(HttpMethod.Post,"/v1/finance/organizations/${uuid(org)}/supplier-bank-returns$suffix",
            options=HiltechRequestOptions(installationId=device,idempotencyKey=uuid(operation)),requestBody=body,
            decode={json.decodeFromString(SupplierBankReturnDto.serializer(),it)})

    internal suspend fun fixedAssets(org: String, assetSearch: String, sourceSearch: String, device: String): AssetAccountingPageDto =
        api.request(HttpMethod.Get, "/v1/finance/organizations/${uuid(org)}/fixed-asset-accounting" +
            "?q=${assetSearch.encodeURLQueryComponent()}&source=${sourceSearch.encodeURLQueryComponent()}",
            options=HiltechRequestOptions(installationId=device),
            decode={json.decodeFromString(AssetAccountingPageDto.serializer(),it)})

    internal suspend fun assetCertification(org: String, period: String, device: String,
        request: AssetCertificationRequestDto? = null): AssetCertificationDto =
        api.request(if(request==null) HttpMethod.Get else HttpMethod.Post,
            "/v1/finance/organizations/${uuid(org)}/asset-certification/${uuid(period)}",
            options=HiltechRequestOptions(installationId=device,idempotencyKey=request?.operationId?.let(::uuid)),
            requestBody=request?.let { json.encodeToString(AssetCertificationRequestDto.serializer(),it) },
            decode={json.decodeFromString(AssetCertificationDto.serializer(),it)})
            .also { check(it.organizationId==org && it.periodId==period) }

    internal suspend fun prepareFixedAsset(org: String, input: AssetAccountingDraftDto, device: String): AssetAccountingRowDto =
        fixedAssetCommand(org,"",input.operationId,json.encodeToString(AssetAccountingDraftDto.serializer(),input),device)

    internal suspend fun postFixedAsset(org: String, id: String, operation: String, device: String): AssetAccountingRowDto =
        fixedAssetCommand(org,"/${uuid(id)}/post",operation,json.encodeToString(PostFixedAssetDto.serializer(),PostFixedAssetDto(operation)),device)

    internal suspend fun postedFixedAsset(org: String, proposal: String, device: String): AssetAccountingRowDto =
        api.request(HttpMethod.Get,"/v1/finance/organizations/${uuid(org)}/fixed-asset-accounting/${uuid(proposal)}",
            options=HiltechRequestOptions(installationId=device),
            decode={json.decodeFromString(AssetAccountingRowDto.serializer(),it)})

    private suspend fun fixedAssetCommand(org: String, suffix: String, operation: String, body: String, device: String): AssetAccountingRowDto =
        api.request(HttpMethod.Post,"/v1/finance/organizations/${uuid(org)}/fixed-asset-accounting$suffix",
            options=HiltechRequestOptions(installationId=device,idempotencyKey=uuid(operation)),requestBody=body,
            decode={json.decodeFromString(AssetAccountingRowDto.serializer(),it)})

    suspend fun readiness(orgId: String, installationId: String):
        FinancePaymentPreflightReportDto = api.request(
        method = HttpMethod.Get,
        path = "/v1/finance/organizations/" + uuid(orgId) + "/payment-preflight",
        options = HiltechRequestOptions(installationId = installationId),
        decode = { json.decodeFromString(FinancePaymentPreflightReportDto.serializer(), it) },
    )

    suspend fun candidatePulse(orgId: String, installationId: String):
        FinanceCandidatePulseDto = api.request(
        method = HttpMethod.Get,
        path = "/v1/finance/organizations/" + uuid(orgId) + "/review-candidate-pulse",
        options = HiltechRequestOptions(installationId = installationId),
        decode = { json.decodeFromString(FinanceCandidatePulseDto.serializer(), it) },
    )

    private fun uuid(value: String): String {
        require(Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
            .matches(value)) { "Valid UUID required" }
        return value
    }
}
