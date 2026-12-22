package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.HiltechDateField
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechDateText
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.network.HiltechRequestOptions
import com.hiltech.shared.core.procurement.ServiceSelectedFile
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val PROJECT_RETENTION_SUBJECT="FINANCE_PROJECT_RETENTION"

@Serializable
internal data class RetentionCertificateDto(val id: String,val reference: String,val deduction: String,val heldAmount: String?,
    val releasedAmount: String,val currency: String)
@Serializable
internal data class RetentionReviewDto(val id: String,val organizationId: String,val opportunityId: String,val certificateId: String,
    val certificateReference: String,val evidenceId: String,val heldAmount: String,val amount: String,val currency: String,
    val releaseOn: String,val reference: String,val state: String,val canRelease: Boolean=false,val candidateId: String?=null,
    val approvalId: String?=null)
@Serializable
internal data class RetentionPageDto(val organizationId: String,val opportunityId: String,val canRequest: Boolean,
    val sources: List<RetentionCertificateDto>,val proposals: List<RetentionReviewDto>)
@Serializable
private data class RetentionOperationDto(val operationId: String)
@Serializable
internal data class RetentionWriteDto(val operationId: String,val certificateId: String,val evidenceId: String,
    val heldAmount: String,val amount: String,val releaseOn: String,val reference: String)

internal class FinanceProjectRetentionApi(private val api: HiltechApiClient) {
    private val json=Json { ignoreUnknownKeys=true }
    private fun path(org: String,opportunity: String):String {
        require(financeLookupIdIsUuid(org) && financeLookupIdIsUuid(opportunity))
        return "/v1/finance/organizations/$org/awards/$opportunity/retention"
    }
    suspend fun page(org: String,opportunity: String,install: String):RetentionPageDto =
        api.request(HttpMethod.Get,path(org,opportunity),options=HiltechRequestOptions(installationId=install),
            decode={ json.decodeFromString(RetentionPageDto.serializer(),it) }).also {
            check(it.organizationId==org && it.opportunityId==opportunity &&
                it.proposals.all { p->p.organizationId==org && p.opportunityId==opportunity })
        }
    suspend fun request(org: String,opportunity: String,install: String,input: RetentionWriteDto):RetentionReviewDto =
        send(org,opportunity,install,input.operationId,"",json.encodeToString(RetentionWriteDto.serializer(),input)).also {
            check(it.certificateId==input.certificateId && it.evidenceId==input.evidenceId && it.releaseOn==input.releaseOn)
        }
    suspend fun release(org: String,opportunity: String,install: String,id: String,op: String):RetentionReviewDto {
        require(financeLookupIdIsUuid(id))
        return send(org,opportunity,install,op,"/$id/release",json.encodeToString(RetentionOperationDto.serializer(),RetentionOperationDto(op)))
            .also { check(it.id==id && it.state=="RELEASED") }
    }
    private suspend fun send(org: String,opportunity: String,install: String,op: String,suffix: String,body: String):RetentionReviewDto =
        api.request(HttpMethod.Post,path(org,opportunity)+suffix,options=HiltechRequestOptions(installationId=install,idempotencyKey=op),
            requestBody=body,decode={ json.decodeFromString(RetentionReviewDto.serializer(),it) }).also {
            check(it.organizationId==org && it.opportunityId==opportunity && financeLookupIdIsUuid(it.id))
        }
}

private data class RetentionReleaseRetry(val proposal: String,val operation: String)

@Composable
internal fun ProjectRetentionPanel(
    api: FinanceProjectRetentionApi,org: String,opportunity: String,install: String,
    evidenceApi: EvidenceApiClient?,pickDocument: (suspend () -> ServiceSelectedFile?)?,
    newOperation: () -> String,locked: Boolean,onUseRelease: (RetentionReviewDto) -> Unit,onWriteLocked: (Boolean) -> Unit,
) {
    key(api,org,opportunity,install) {
        ProjectRetentionPanelContent(api,org,opportunity,install,evidenceApi,pickDocument,newOperation,locked,onUseRelease,onWriteLocked)
    }
}

@Composable
private fun ProjectRetentionPanelContent(
    api: FinanceProjectRetentionApi,org: String,opportunity: String,install: String,
    evidenceApi: EvidenceApiClient?,pickDocument: (suspend () -> ServiceSelectedFile?)?,
    newOperation: () -> String,locked: Boolean,onUseRelease: (RetentionReviewDto) -> Unit,onWriteLocked: (Boolean) -> Unit,
) {
    if(!financeLookupIdIsUuid(opportunity)) return
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf<RetentionPageDto?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<RetentionWriteDto?>(null) }
    var release by remember { mutableStateOf<RetentionReleaseRetry?>(null) }
    var selected by remember { mutableStateOf<RetentionCertificateDto?>(null) }
    var held by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var effective by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var evidence by remember { mutableStateOf("") }

    suspend fun read(){page=api.page(org,opportunity,install)}
    LaunchedEffect(reload) {
        busy=true
        error=false
        try {read()} catch(e:CancellationException) {throw e} catch(_:Exception) {error=true} finally {busy=false}
    }
    LaunchedEffect(pending,release){onWriteLocked(pending!=null || release!=null)}
    fun send(request: RetentionWriteDto?,operation: RetentionReleaseRetry?) {
        pending=request
        release=operation
        onWriteLocked(true)
        busy=true
        error=false
        scope.launch {
            try {
                if(operation!=null) api.release(org,opportunity,install,operation.proposal,operation.operation)
                else api.request(org,opportunity,install,requireNotNull(request))
                pending=null; release=null; read()
            } catch(e:CancellationException) {throw e}
            catch(e:HiltechApiException) {
                if(e.httpStatus in setOf(400,403,404,409,422)) {pending=null;release=null}
                error=true
            } catch(_:Exception) {error=true}
            finally {busy=false}
        }
    }
    val data=page ?: return
    if(data.sources.isEmpty() && data.proposals.isEmpty()) return
    OutlinedButton(enabled=!busy && !locked && pending==null && release==null,onClick={expanded=!expanded}) {
        Text(hiltechText("محتجزات المستخلصات","Project retention"))
    }
    if(!expanded) return
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            val editable=!busy && !locked && pending==null && release==null
            data.proposals.take(8).forEach { row ->
                RetentionFacts(row)
                if(row.canRelease) OutlinedButton(enabled=editable,
                    onClick={send(null,RetentionReleaseRetry(row.id,newOperation()))}) {
                    Text(hiltechText("تسجيل الإفراج المعتمد","Record approved release"))
                }
                if(row.state=="RELEASED" && row.candidateId==null) OutlinedButton(enabled=editable,onClick={onUseRelease(row)}) {
                    Text(hiltechText("استخدام الإفراج في مسودة فاتورة","Use release in invoice draft"))
                }
            }
            if(data.canRequest) {
                Text(hiltechText("اختر المستخلص الذي خُصم منه المحتجز","Select the certificate carrying the deduction"),
                    style=MaterialTheme.typography.titleSmall)
                data.sources.forEach { row ->
                    OutlinedButton(enabled=editable && row.id!=selected?.id,onClick={
                        selected=row;held=row.heldAmount.orEmpty();amount="";effective="";reference="";evidence=""
                    }) { Text("${row.reference} · ${row.deduction} ${row.currency}") }
                }
                selected?.let { row ->
                    HiltechKeyValue(hiltechText("قيمة الخصم المعتمدة","Certified deduction"),"${row.deduction} ${row.currency}")
                    HiltechKeyValue(hiltechText("إفراجات مسجلة","Recorded releases"),"${row.releasedAmount} ${row.currency}")
                    OutlinedTextField(held,{held=it.take(21)},enabled=editable && row.heldAmount==null,modifier=Modifier.fillMaxWidth(),
                        label={Text(hiltechText("المحتجز المثبت بالاتفاق","Retention held under the agreement"))})
                    OutlinedTextField(amount,{amount=it.take(21)},enabled=editable,modifier=Modifier.fillMaxWidth(),
                        label={Text(hiltechText("قيمة الإفراج الحالي","Current release amount"))})
                    HiltechDateField(hiltechText("تاريخ السماح بالفوترة","Release eligibility date"),effective,{effective=it},
                        optional=false,enabled=editable)
                    OutlinedTextField(reference,{reference=it.take(140)},enabled=editable,modifier=Modifier.fillMaxWidth(),
                        label={Text(hiltechText("مرجع الإفراج","Release reference"))})
                    Text(hiltechText("أرفق اتفاق المحتجز وإثبات تحقق شرط الإفراج.","Attach the retention agreement and signed release evidence."))
                    FinanceArPdfUpload(evidenceApi,pickDocument,FinanceArPdfTarget.FINANCE_CLIENT_BILLING_MILESTONE,
                        opportunity,install,editable,newOperation) { evidence=it }
                    if(evidence.isNotBlank()) Text(hiltechText("إثبات الإفراج مرفق","Release evidence attached"))
                    OutlinedButton(enabled=editable && financeReviewIsAmount(held,false) && financeReviewIsAmount(amount,false) &&
                        financeValidCalendarDate(effective) && reference.trim().length>=8 && financeLookupIdIsUuid(evidence),
                        onClick={send(RetentionWriteDto(newOperation(),row.id,evidence,held,amount,effective,reference.trim()),null)}) {
                        Text(hiltechText("إرسال الإفراج للمراجعة","Request independent release review"))
                    }
                }
            }
            val requestRetry=pending
            val releaseRetry=release
            if(requestRetry!=null || releaseRetry!=null) OutlinedButton(enabled=!busy && !locked,onClick={send(requestRetry,releaseRetry)}) {
                Text(hiltechText("إعادة نفس العملية","Retry the same operation"))
            } else OutlinedButton(enabled=!busy,onClick={reload++}) {Text(hiltechText("تحديث الإفراجات","Refresh releases"))}
            if(error) Text(hiltechText("تعذر تأكيد الإفراج. راجع الاتفاق والأرصدة.",
                "The release could not be confirmed. Review the agreement and balances."),color=MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun ProjectRetentionApproval(api: ApprovalApiClient,approval: ApprovalRequestDto,install: String,newOperation: () -> String,
    reauthenticate: () -> Unit,recorded: (String) -> Unit) =
    ContractBillingApproval(api,approval,install,newOperation,reauthenticate,recorded,
        hiltechText("اعتماد الإفراج","Approve retention release"),load={
            api.projectRetentionReview(approval.approvalRequestId,install).also {
                check(it.id==approval.subjectId && it.approvalId==approval.approvalRequestId)
            }
        },facts={ RetentionFacts(it) })

@Composable
private fun RetentionFacts(row: RetentionReviewDto) {
    HiltechKeyValue(hiltechText("مستخلص المصدر","Source certificate"),row.certificateReference)
    HiltechKeyValue(hiltechText("المحتجز المعتمد","Documented retention"),"${row.heldAmount} ${row.currency}")
    HiltechKeyValue(hiltechText("الإفراج المطلوب","Requested release"),"${row.amount} ${row.currency}")
    HiltechKeyValue(hiltechText("تاريخ الإفراج","Release date"),hiltechDateText(row.releaseOn))
    HiltechKeyValue(hiltechText("المرجع","Reference"),row.reference)
    Text(when(row.state) {
        "RELEASED" -> hiltechText("إفراج مسجل","Release recorded")
        "APPROVED" -> hiltechText("معتمد للتسجيل","Approved for recording")
        "REJECTED","CHANGE_REQUESTED" -> hiltechText("يحتاج معالجة قرار المراجع","Reviewer response requires attention")
        "STALE","SUPERSEDED" -> hiltechText("تغيّر أساس الإفراج","Release basis changed")
        else -> hiltechText("بانتظار المراجعة المستقلة","Awaiting independent review")
    })
}
