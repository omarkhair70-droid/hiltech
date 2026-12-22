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
import com.hiltech.shared.core.approval.ApprovalDecisionRequestDto
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.HiltechDateField
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechDateText
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val RENEWAL_BILLING_SUBJECT = "FINANCE_RENEWAL_BILLING"

@Serializable
internal data class RenewalBillingMilestoneDto(
    val id: String, val organizationId: String, val opportunityId: String, val certificateId: String,
    val certificateReference: String, val evidenceId: String, val milestoneOn: String,
    val amount: String, val currency: String, val contractCode: String? = null,
    val effectiveOn: String? = null, val endsOn: String? = null, val predecessorEndsOn: String? = null,
    val state: String, val canActivate: Boolean = false, val approvalId: String? = null,
)

@Serializable
internal data class RenewalBillingPageDto(
    val organizationId: String, val opportunityId: String, val state: String, val canRequest: Boolean,
    val milestones: List<RenewalBillingMilestoneDto>,
) {
    fun permits(draft: FinanceInvoiceCandidateDraft): Boolean = state!="TERMINATED" &&
        (state=="NOT_RENEWAL" || draft.retentionReleaseId!=null || (state=="SIGNED_TERM" && draft.variationId!=null) || milestones.any {
        it.state=="ACTIVATED" && it.certificateId==draft.progressCertificateId && it.evidenceId==draft.evidenceId &&
            draft.issueDate>=it.milestoneOn
        })
}

@Serializable
private data class RenewalMilestoneInput(val operationId: String,val certificateId: String,val evidenceId: String,val milestoneOn: String)
@Serializable
private data class RenewalActivationInput(val operationId: String)

internal class FinanceRenewalBillingApi(private val api: HiltechApiClient) {
    private val json = Json { ignoreUnknownKeys=true }
    private fun path(org: String,opportunity: String):String {
        require(financeLookupIdIsUuid(org) && financeLookupIdIsUuid(opportunity))
        return "/v1/finance/organizations/$org/awards/$opportunity/renewal-billing"
    }

    suspend fun page(org: String,opportunity: String,install: String): RenewalBillingPageDto =
        api.request(HttpMethod.Get,path(org,opportunity),options=HiltechRequestOptions(installationId=install),
            decode={ json.decodeFromString(RenewalBillingPageDto.serializer(),it) }).also { response ->
            check(response.organizationId==org && response.opportunityId==opportunity &&
                response.milestones.all { it.organizationId==org && it.opportunityId==opportunity })
        }

    suspend fun request(org: String,opportunity: String,install: String,operation: String,certificate: String,
                        evidence: String,milestone: String): RenewalBillingMilestoneDto = send(org,opportunity,install,operation,
        "",json.encodeToString(RenewalMilestoneInput.serializer(),RenewalMilestoneInput(operation,certificate,evidence,milestone))).also {
            check(it.certificateId==certificate && it.evidenceId==evidence && it.milestoneOn==milestone)
        }

    suspend fun activate(org: String,opportunity: String,install: String,operation: String,id: String): RenewalBillingMilestoneDto {
        require(financeLookupIdIsUuid(id))
        return send(org,opportunity,install,operation,"/$id/activate",
            json.encodeToString(RenewalActivationInput.serializer(),RenewalActivationInput(operation))).also { check(it.id==id) }
    }

    private suspend fun send(org: String,opportunity: String,install: String,operation: String,suffix: String,
                             body: String):RenewalBillingMilestoneDto =
        api.request(HttpMethod.Post,path(org,opportunity)+suffix,requestBody=body,
            options=HiltechRequestOptions(installationId=install,idempotencyKey=operation),
            decode={ json.decodeFromString(RenewalBillingMilestoneDto.serializer(),it) }).also {
                check(it.organizationId==org && it.opportunityId==opportunity && financeLookupIdIsUuid(it.id))
            }
}

private data class PendingRenewalWrite(val operation: String,val id: String?=null,val date: String?=null)

@Composable
internal fun RenewalBillingPanel(
    api: FinanceRenewalBillingApi, org: String,install: String,draft: FinanceInvoiceCandidateDraft,
    locked: Boolean,newOperation: () -> String,onPage: (RenewalBillingPageDto?) -> Unit,onWriteLocked: (Boolean) -> Unit,
) {
    key(api,org,install,draft.opportunityId,draft.progressCertificateId,draft.evidenceId) {
        RenewalBillingPanelContent(api,org,install,draft,locked,newOperation,onPage,onWriteLocked)
    }
}

@Composable
private fun RenewalBillingPanelContent(
    api: FinanceRenewalBillingApi, org: String,install: String,draft: FinanceInvoiceCandidateDraft,
    locked: Boolean,newOperation: () -> String,onPage: (RenewalBillingPageDto?) -> Unit,onWriteLocked: (Boolean) -> Unit,
) {
    if(!financeLookupIdIsUuid(draft.opportunityId)) return
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf<RenewalBillingPageDto?>(null) }
    var date by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<PendingRenewalWrite?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(pending) { onWriteLocked(pending!=null) }
    suspend fun read() {
        val result=api.page(org,draft.opportunityId,install)
        page=result
        onPage(result)
    }
    LaunchedEffect(reload) {
        busy=true
        failed=false
        try { read() } catch(e:CancellationException) { throw e } catch(_:Exception) { failed=true }
        finally { busy=false }
    }
    fun send(input: PendingRenewalWrite) {
        pending=input
        onWriteLocked(true)
        busy=true
        failed=false
        scope.launch {
            try {
                if(input.id!=null) api.activate(org,draft.opportunityId,install,input.operation,input.id)
                else api.request(org,draft.opportunityId,install,input.operation,requireNotNull(draft.progressCertificateId),
                    draft.evidenceId,requireNotNull(input.date))
                pending=null
                read()
            } catch(e:CancellationException) { throw e }
            catch(e:HiltechApiException) {
                if(e.httpStatus in setOf(400,403,404,409,422)) pending=null
                failed=true
            } catch(_:Exception) { failed=true }
            finally { busy=false }
        }
    }

    val data=page
    if(data?.state=="NOT_RENEWAL") return
    if(data?.state=="TERMINATED") {
        Text(hiltechText("توقفت فوترة هذا العقد بعد تسجيل الإنهاء.","Billing is closed after the recorded contract termination."))
        return
    }
    if(data==null && !failed) return
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(hiltechText("تفعيل فوترة التجديد","Activate renewal billing"),style=MaterialTheme.typography.titleMedium)
            when(data?.state) {
                "TERM_REVIEW_REQUIRED" -> Text(hiltechText("راجع العقد الموقّع ومدته ومستنداته قبل اعتماد الاستحقاق.",
                    "Review the signed contract, dates and evidence before authorizing billing."))
                "REVIEW_UNAVAILABLE" -> Text(hiltechText("يلزم تعيين مراجع مستقل في إعدادات الشركة.",
                    "The company must assign an independent renewal billing reviewer."))
            }
            val row=data?.milestones?.firstOrNull { it.certificateId==draft.progressCertificateId && it.evidenceId==draft.evidenceId }
            row?.let {
                RenewalMilestoneFacts(it)
                if(it.canActivate && pending==null) OutlinedButton(enabled=!locked && !busy,
                    onClick={ send(PendingRenewalWrite(newOperation(),id=it.id)) }) {
                    Text(hiltechText("تفعيل الاستحقاق المعتمد","Activate approved milestone"))
                }
            }
            if(data?.canRequest==true && row?.state !in setOf("PENDING","IN_REVIEW","APPROVED","ACTIVATED") &&
                draft.progressCertificateId!=null && financeLookupIdIsUuid(draft.evidenceId)) {
                HiltechDateField(hiltechText("تاريخ تحقق الاستحقاق","Milestone completion date"),date,{date=it},
                    enabled=!busy && !locked && pending==null)
                OutlinedButton(enabled=!busy && !locked && pending==null && financeValidCalendarDate(date),
                    onClick={ send(PendingRenewalWrite(newOperation(),date=date)) }) {
                    Text(hiltechText("إرسال الاستحقاق للمراجعة","Request independent milestone review"))
                }
            }
            val retry=pending
            if(retry!=null) OutlinedButton(enabled=!busy && !locked,onClick={send(retry)}) {
                Text(hiltechText("إعادة نفس الطلب","Retry the same request"))
            } else OutlinedButton(enabled=!busy,onClick={reload++}) { Text(hiltechText("تحديث الاعتماد","Refresh approval")) }
            if(failed) Text(hiltechText("تعذر تأكيد العملية. راجع المستند وحالة الاعتماد.",
                "The operation could not be confirmed. Check the document and approval state."),color=MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun RenewalBillingApproval(
    api: ApprovalApiClient,approval: ApprovalRequestDto,install: String,newOperation: () -> String,
    reauthenticate: () -> Unit,recorded: (String) -> Unit,
) = ContractBillingApproval(api,approval,install,newOperation,reauthenticate,recorded,
    hiltechText("اعتماد الاستحقاق","Approve milestone"),load={
        api.renewalBillingReview(approval.approvalRequestId,install).also {
            check(it.id==approval.subjectId && it.approvalId==approval.approvalRequestId)
        }
    },facts={ RenewalMilestoneFacts(it) })

@Composable
internal fun <T> ContractBillingApproval(
    api: ApprovalApiClient,approval: ApprovalRequestDto,install: String,newOperation: () -> String,
    reauthenticate: () -> Unit,recorded: (String) -> Unit,approveLabel: String,load: suspend () -> T,
    facts: @Composable (T) -> Unit,
) = key(api,approval.approvalRequestId,install) {
    val scope=rememberCoroutineScope()
    var basis by remember { mutableStateOf<T?>(null) }
    var reason by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(reload) {
        busy=true
        failed=false
        basis=null
        try { basis=load() } catch(e:CancellationException) { throw e }
        catch(e:HiltechApiException) {
            if(e.code=="REAUTH_REQUIRED" || e.httpStatus==401) reauthenticate()
            failed=true
        } catch(_:Exception) { failed=true }
        finally { busy=false }
    }
    fun decide(input: ApprovalDecisionRequestDto) {
        busy=true
        pending=input
        failed=false
        scope.launch {
            try {
                val result=api.decide(approval.approvalRequestId,input,install)
                check(result.approvalRequestId==approval.approvalRequestId)
                pending=null
                recorded(result.state)
            } catch(e:CancellationException) { throw e }
            catch(e:HiltechApiException) {
                if(e.code=="REAUTH_REQUIRED" || e.httpStatus==401) reauthenticate()
                if(e.httpStatus in setOf(400,403,404,409,422)) { pending=null; basis=null }
                failed=true
            } catch(_:Exception) { failed=true }
            finally { busy=false }
        }
    }
    basis?.let {
        facts(it)
        OutlinedTextField(reason,{ reason=it.take(500) },enabled=!busy && pending==null,
            label={Text(hiltechText("سبب القرار","Decision reason"))},modifier=Modifier.fillMaxWidth())
        if(pending==null) for((decision,label) in listOf("APPROVE" to approveLabel,
            "REJECT" to hiltechText("رفض","Reject"))) {
            OutlinedButton(enabled=!busy && reason.isNotBlank(),onClick={decide(ApprovalDecisionRequestDto(newOperation(),decision,reason.trim()))}) {
                Text(label)
            }
        }
    }
    val retry=pending
    if(retry!=null) OutlinedButton(enabled=!busy,onClick={decide(retry)}) { Text(hiltechText("إعادة نفس القرار","Retry the same decision")) }
    else if(failed) OutlinedButton(enabled=!busy,onClick={reload++}) { Text(hiltechText("تحديث أساس القرار","Refresh review basis")) }
}

@Composable
private fun RenewalMilestoneFacts(row: RenewalBillingMilestoneDto) {
    row.contractCode?.let { HiltechKeyValue(hiltechText("عقد التجديد","Renewal contract"),it) }
    row.predecessorEndsOn?.let { HiltechKeyValue(hiltechText("نهاية العقد السابق","Prior term ends"),hiltechDateText(it)) }
    row.effectiveOn?.let { HiltechKeyValue(hiltechText("بداية التجديد","Renewal starts"),hiltechDateText(it)) }
    row.endsOn?.let { HiltechKeyValue(hiltechText("نهاية التجديد","Renewal ends"),hiltechDateText(it)) }
    HiltechKeyValue(hiltechText("المستخلص المعتمد","Certified claim"),"${row.certificateReference} · ${row.amount} ${row.currency}")
    HiltechKeyValue(hiltechText("تحقق الاستحقاق","Milestone completed"),hiltechDateText(row.milestoneOn))
    Text(when(row.state) {
        "ACTIVATED" -> hiltechText("جاهز لتجهيز مسودة فاتورة","Eligible for invoice drafting")
        "APPROVED" -> hiltechText("معتمد للتفعيل","Approved for activation")
        "REJECTED","CHANGE_REQUESTED" -> hiltechText("يحتاج معالجة قرار المراجع","Reviewer response requires attention")
        "STALE","SUPERSEDED" -> hiltechText("تغيّر أساس الاستحقاق","Milestone basis changed")
        else -> hiltechText("بانتظار المراجعة المستقلة","Awaiting independent review")
    })
}
