package com.hiltech.shared.core.finance

import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable data class FinancingReviewDetailDto(val approvalRequestId:String,val subjectVersion:Long,val policyVersion:Int,
    val draft:FinancingReceiptDraftDto,val evidenceId:String,val evidenceSha256:String,val contentType:String,val sizeBytes:Long,
    val authorizedAmount:String,val bankAmount:String)
@Serializable data class FinancingReviewDocumentDto(val approvalRequestId:String,val subjectVersion:Long,val evidenceId:String,
    val sha256:String,val contentType:String,val sizeBytes:Long,val base64:String)
@Serializable data class FinancingReviewCompletedDto(val approvalRequestId:String,val subjectId:String,val subjectVersion:Long,
    val state:String,val completedAt:String)

internal fun financingReviewMatches(d:FinancingReviewDetailDto,a:ApprovalRequestDto):Boolean=
    a.subjectType=="FINANCE_FINANCING_RECEIPT"&&a.state=="PENDING"&&d.approvalRequestId==a.approvalRequestId&&
    d.draft.id==a.subjectId&&d.subjectVersion==a.subjectVersion&&d.policyVersion==a.policyVersion&&
    d.subjectVersion>0&&d.policyVersion>0&&financeLookupIdIsUuid(d.approvalRequestId)&&
    financingReceiptDraftMatches(d.draft,d.draft.organizationId)&&financeLookupIdIsUuid(d.draft.organizationId)&&
    financeLookupIdIsUuid(d.evidenceId)&&d.evidenceSha256.matches(Regex("[a-f0-9]{64}"))&&
    d.contentType in setOf("application/pdf","image/png","image/jpeg")&&d.sizeBytes in 1..10L*1024*1024&&
    settlementCanonicalAmount(d.authorizedAmount)!=null&&settlementCanonicalAmount(d.bankAmount)!=null

internal fun financingReviewDocumentMatches(d:FinancingReviewDetailDto,f:FinancingReviewDocumentDto):Boolean=
    f.approvalRequestId==d.approvalRequestId&&f.subjectVersion==d.subjectVersion&&f.evidenceId==d.evidenceId&&
    f.sha256==d.evidenceSha256&&f.contentType==d.contentType&&f.sizeBytes==d.sizeBytes&&
    f.base64.length.toLong()==((f.sizeBytes+2)/3)*4

class FinanceFinancingReviewApiClient(private val api:HiltechApiClient,
    private val json:Json=Json{ignoreUnknownKeys=true;explicitNulls=false}){
    private fun path(id:String):String{
        require(financeLookupIdIsUuid(id));return "/v1/finance/financing-receipt-reviews/"+id
    }
    suspend fun detail(a:ApprovalRequestDto,installation:String):FinancingReviewDetailDto=
        api.request(HttpMethod.Get,path(a.approvalRequestId),HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString<FinancingReviewDetailDto>(it)}).also{check(financingReviewMatches(it,a))}
    suspend fun document(d:FinancingReviewDetailDto,installation:String):FinancingReviewDocumentDto=
        api.request(HttpMethod.Get,path(d.approvalRequestId)+"/document",HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString<FinancingReviewDocumentDto>(it)}).also{check(financingReviewDocumentMatches(d,it))}
    suspend fun completed(id:String,installation:String):FinancingReviewCompletedDto=
        api.request(HttpMethod.Get,path(id)+"/completed",HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString<FinancingReviewCompletedDto>(it)}).also{
                check(it.approvalRequestId==id&&financeLookupIdIsUuid(it.subjectId)&&it.subjectVersion>0&&
                    it.state in setOf("APPROVED","REJECTED","CHANGE_REQUESTED")&&it.completedAt.isNotBlank())}
}
