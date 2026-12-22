package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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

internal const val CONTRACT_TERMINATION_SUBJECT="FINANCE_CONTRACT_TERMINATION"

@Serializable
internal data class TerminationInvoiceDto(val id: String,val number: String,val amount: String,val currency: String)

@Serializable
internal data class TerminationReviewDto(
    val id: String,val organizationId: String,val opportunityId: String,val contractId: String,val contractCode: String?,
    val effectiveOn: String,val treatment: String,val evidenceId: String,val invoice: TerminationInvoiceDto?=null,
    val state: String,val canRecord: Boolean=false,val approvalId: String?=null,
)

@Serializable
internal data class ContractTerminationPageDto(
    val organizationId: String,val opportunityId: String,val contractCode: String,val openWork: Long,
    val unsettledDocuments: Long,val canRequest: Boolean,val terminated: Boolean,
    val settlementInvoices: List<TerminationInvoiceDto>,val proposals: List<TerminationReviewDto>,
)

@Serializable
private data class TerminationRequestDto(val operationId: String,val effectiveOn: String,val evidenceId: String,
                                         val treatment: String,val finalInvoiceId: String?)
@Serializable
private data class TerminationOperationDto(val operationId: String)

internal class FinanceContractTerminationApi(private val api: HiltechApiClient) {
    private val json=Json { ignoreUnknownKeys=true }
    private fun path(org: String,opportunity: String):String {
        require(financeLookupIdIsUuid(org) && financeLookupIdIsUuid(opportunity))
        return "/v1/finance/organizations/$org/awards/$opportunity/termination"
    }

    suspend fun page(org: String,opportunity: String,install: String):ContractTerminationPageDto =
        api.request(HttpMethod.Get,path(org,opportunity),options=HiltechRequestOptions(installationId=install),
            decode={ json.decodeFromString(ContractTerminationPageDto.serializer(),it) }).also {
            check(it.organizationId==org && it.opportunityId==opportunity &&
                it.proposals.all { p->p.organizationId==org && p.opportunityId==opportunity })
        }

    suspend fun request(org: String,opportunity: String,install: String,op: String,date: String,evidence: String,
                        treatment: String,invoice: String?):TerminationReviewDto =
        send(org,opportunity,install,op,"",json.encodeToString(TerminationRequestDto.serializer(),
            TerminationRequestDto(op,date,evidence,treatment,invoice))).also {
            check(it.effectiveOn==date && it.evidenceId==evidence && it.treatment==treatment && it.invoice?.id==invoice)
        }

    suspend fun record(org: String,opportunity: String,install: String,op: String,id: String):TerminationReviewDto {
        require(financeLookupIdIsUuid(id))
        return send(org,opportunity,install,op,"/$id/record",json.encodeToString(TerminationOperationDto.serializer(),
            TerminationOperationDto(op))).also { check(it.id==id && it.state=="RECORDED") }
    }

    private suspend fun send(org: String,opportunity: String,install: String,op: String,suffix: String,
                             body: String):TerminationReviewDto =
        api.request(HttpMethod.Post,path(org,opportunity)+suffix,options=HiltechRequestOptions(installationId=install,idempotencyKey=op),
            requestBody=body,decode={ json.decodeFromString(TerminationReviewDto.serializer(),it) }).also {
            check(it.organizationId==org && it.opportunityId==opportunity && financeLookupIdIsUuid(it.id))
        }
}

private data class TerminationWrite(val operation: String,val proposal: String?=null,val date: String="",
                                    val evidence:String="",val treatment:String="",val invoice:String?=null)

@Composable
internal fun ContractTerminationPanel(
    api: FinanceContractTerminationApi,org: String,opportunity: String,install: String,
    evidenceApi: EvidenceApiClient?,pickDocument: (suspend () -> ServiceSelectedFile?)?,
    newOperation: () -> String,locked: Boolean,onRecorded: () -> Unit,onWriteLocked: (Boolean) -> Unit,
) {
    key(api,org,opportunity,install) {
        ContractTerminationPanelContent(api,org,opportunity,install,evidenceApi,pickDocument,newOperation,locked,onRecorded,onWriteLocked)
    }
}

@Composable
private fun ContractTerminationPanelContent(
    api: FinanceContractTerminationApi,org: String,opportunity: String,install: String,
    evidenceApi: EvidenceApiClient?,pickDocument: (suspend () -> ServiceSelectedFile?)?,
    newOperation: () -> String,locked: Boolean,onRecorded: () -> Unit,onWriteLocked: (Boolean) -> Unit,
) {
    if(!financeLookupIdIsUuid(opportunity)) return
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf<ContractTerminationPageDto?>(null) }
    var effective by remember { mutableStateOf("") }
    var evidence by remember { mutableStateOf("") }
    var treatment by remember { mutableStateOf<String?>(null) }
    var invoice by remember { mutableStateOf<TerminationInvoiceDto?>(null) }
    var pending by remember { mutableStateOf<TerminationWrite?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }

    suspend fun read() { page=api.page(org,opportunity,install) }
    LaunchedEffect(reload) {
        busy=true
        error=false
        try { read() } catch(e:CancellationException) { throw e }
        catch(e:HiltechApiException) { if(e.httpStatus!=404) error=true }
        catch(_:Exception) {error=true}
        finally {busy=false}
    }
    LaunchedEffect(pending) { onWriteLocked(pending!=null) }

    fun submit(command: TerminationWrite) {
        pending=command
        onWriteLocked(true)
        busy=true
        error=false
        scope.launch {
            try {
                if(command.proposal!=null) {
                    api.record(org,opportunity,install,command.operation,command.proposal)
                    onRecorded()
                } else api.request(org,opportunity,install,command.operation,command.date,command.evidence,command.treatment,command.invoice)
                pending=null
                read()
            } catch(e:CancellationException) { throw e }
            catch(e:HiltechApiException) {
                if(e.httpStatus in setOf(400,403,404,409,422)) pending=null
                error=true
            } catch(_:Exception) {error=true}
            finally {busy=false}
        }
    }

    val data=page ?: return
    OutlinedButton(enabled=!busy && !locked && pending==null,onClick={expanded=!expanded}) {
        Text(hiltechText("إنهاء العقد والتسوية","Contract termination and settlement"))
    }
    if(!expanded) return
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(data.contractCode,style=MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("أوامر عمل مفتوحة","Open work orders"),data.openWork.toString())
            HiltechKeyValue(hiltechText("مستندات فوترة غير مسوّاة","Unsettled billing documents"),data.unsettledDocuments.toString())
            data.proposals.take(5).forEach {
                TerminationFacts(it)
                if(it.canRecord && pending==null && !data.terminated) OutlinedButton(enabled=!busy && !locked,
                    onClick={submit(TerminationWrite(newOperation(),proposal=it.id))}) {
                    Text(hiltechText("تسجيل الإنهاء المعتمد","Record approved termination"))
                }
            }
            if(data.canRequest && data.proposals.none { it.state in setOf("PENDING","APPROVED") }) {
                val editable=!busy && !locked && pending==null
                HiltechDateField(hiltechText("تاريخ سريان الإنهاء","Effective termination date"),effective,{effective=it},
                    optional=false,enabled=editable)
                Text(hiltechText("أرفق اتفاق الإنهاء الموقّع","Attach the signed termination agreement"))
                FinanceArPdfUpload(evidenceApi,pickDocument,FinanceArPdfTarget.FINANCE_CONTRACT_TERMINATION,
                    opportunity,install,editable,newOperation) { evidence=it }
                if(evidence.isNotBlank()) Text(hiltechText("اتفاق الإنهاء مرفق","Signed agreement attached"))
                OutlinedButton(enabled=editable && treatment!="NO_FINANCIAL_EFFECT",onClick={
                    treatment="NO_FINANCIAL_EFFECT";invoice=null
                }) { Text(hiltechText("إنهاء بلا أثر مالي إضافي","No additional financial effect")) }
                data.settlementInvoices.forEach { row ->
                    OutlinedButton(enabled=editable && invoice?.id!=row.id,onClick={treatment="SETTLED_BY_INVOICE";invoice=row}) {
                        Text(hiltechText("تسوية مثبتة","Settled invoice")+" · ${row.number} · ${row.amount} ${row.currency}")
                    }
                }
                OutlinedButton(enabled=editable && financeValidCalendarDate(effective) && financeLookupIdIsUuid(evidence) && treatment!=null,
                    onClick={submit(TerminationWrite(newOperation(),date=effective,evidence=evidence,
                        treatment=requireNotNull(treatment),invoice=invoice?.id))}) {
                    Text(hiltechText("إرسال اتفاق الإنهاء للمراجعة","Request independent termination review"))
                }
            }
            val retry=pending
            if(retry!=null) OutlinedButton(enabled=!busy && !locked,onClick={submit(retry)}) {
                Text(hiltechText("إعادة نفس عملية الإنهاء","Retry the same termination operation"))
            } else OutlinedButton(enabled=!busy,onClick={reload++}) { Text(hiltechText("تحديث التسوية والاعتماد","Refresh settlement and approval")) }
            if(error) Text(hiltechText("تعذر تأكيد العملية. راجع الاتفاق والأعمال والتسوية.",
                "The operation could not be confirmed. Review the agreement, work and settlement."),color=MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun ContractTerminationApproval(
    api: ApprovalApiClient,approval: ApprovalRequestDto,install: String,newOperation: () -> String,
    reauthenticate: () -> Unit,recorded: (String) -> Unit,
) = ContractBillingApproval(api,approval,install,newOperation,reauthenticate,recorded,
    hiltechText("اعتماد الإنهاء والتسوية","Approve termination and settlement"),load={
        api.contractTerminationReview(approval.approvalRequestId,install).also {
            check(it.id==approval.subjectId && it.approvalId==approval.approvalRequestId)
        }
    },facts={ TerminationFacts(it) })

@Composable
private fun TerminationFacts(packet: TerminationReviewDto) {
    packet.contractCode?.let { HiltechKeyValue(hiltechText("العقد","Contract"),it) }
    HiltechKeyValue(hiltechText("تاريخ سريان الإنهاء","Effective termination date"),hiltechDateText(packet.effectiveOn))
    val invoice=packet.invoice
    if (invoice!=null) HiltechKeyValue(hiltechText("فاتورة التسوية المحصّلة","Settled invoice"),"${invoice.number} · ${invoice.amount} ${invoice.currency}")
    else Text(hiltechText("بلا أثر مالي إضافي","No additional financial effect"))
    Text(when(packet.state) {
        "RECORDED" -> hiltechText("تم تسجيل الإنهاء وإغلاق الفوترة الجديدة","Termination recorded and future billing closed")
        "APPROVED" -> hiltechText("إنهاء معتمد للتسجيل","Termination approved for recording")
        "STALE","SUPERSEDED" -> hiltechText("تغيّر أساس التسوية","Settlement basis changed")
        "REJECTED","CHANGE_REQUESTED" -> hiltechText("يحتاج معالجة قرار المراجع","Reviewer response requires attention")
        else -> hiltechText("بانتظار المراجعة المستقلة","Awaiting independent review")
    })
}
