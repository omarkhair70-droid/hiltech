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
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechDateText
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val COMPANY_PERIOD_CERTIFICATION_SUBJECT = "FINANCE_COMPANY_PERIOD_CERTIFICATION"

@Serializable
internal data class CompanyPeriodCertificationDto(
    val organizationId: String,val periodId: String,val dateStart: String,val dateEnd: String,
    val checks: List<FinancePeriodReadinessCheckDto>,val snapshot: String?,val state: String,
    val canRequest: Boolean=false,val canRecord: Boolean=false,val proposalId: String?=null,
    val recordedId: String?=null,val reviewReference: String?=null,
)
@Serializable
private data class CompanyCertificationRequestDto(val operationId: String,val snapshot: String,val reviewReference: String)
@Serializable
private data class CompanyCertificationOperationDto(val operationId: String)
private data class CompanyCertificationCommand(val operation: String,val request: CompanyCertificationRequestDto?=null,val proposal: String?=null)

@Composable
internal fun CompanyPeriodCertificationPanel(
    client: FinanceAccountingDeskApiClient,org: String,period: String,device: String,newOperation: ()->String,
    reauthenticate: ()->Unit,onWriteLocked: (Boolean)->Unit,
) {
    key(client,org,period,device) {
        CompanyPeriodCertificationContent(client,org,period,device,newOperation,reauthenticate,onWriteLocked)
    }
}

@Composable
private fun CompanyPeriodCertificationContent(
    client: FinanceAccountingDeskApiClient,org: String,period: String,device: String,newOperation: ()->String,
    reauthenticate: ()->Unit,onWriteLocked: (Boolean)->Unit,
) {
    val scope=rememberCoroutineScope()
    val json=remember {Json {ignoreUnknownKeys=true}}
    val path="/v1/finance/organizations/$org/periods/$period/company-certification"
    var page by remember {mutableStateOf<CompanyPeriodCertificationDto?>(null)}
    var reference by remember {mutableStateOf("")}
    var pending by remember {mutableStateOf<CompanyCertificationCommand?>(null)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf(false)}
    var readError by remember {mutableStateOf(false)}
    var revision by remember {mutableIntStateOf(0)}
    LaunchedEffect(pending) {onWriteLocked(pending!=null)}
    LaunchedEffect(revision) {
        readError=false
        try {
            page=client.api.request(HttpMethod.Get,path,HiltechRequestOptions(installationId=device)) {
                json.decodeFromString(CompanyPeriodCertificationDto.serializer(),it).also {row->
                    check(row.organizationId==org && row.periodId==period)
                }
            }
        } catch(e:CancellationException) {throw e}
        catch(e:HiltechApiException) {
            if(e.httpStatus in setOf(403,404)) page=null
            else if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
            else readError=true
        } catch(_:Exception) {readError=true}
    }
    fun send(command: CompanyCertificationCommand) {
        pending=command
        onWriteLocked(true)
        busy=true
        error=false
        scope.launch {
            try {
                val proposal=command.proposal
                val request=command.request
                if(proposal!=null) require(financeLookupIdIsUuid(proposal))
                val payload=if(request!=null) json.encodeToString(CompanyCertificationRequestDto.serializer(),request)
                    else json.encodeToString(CompanyCertificationOperationDto.serializer(),CompanyCertificationOperationDto(command.operation))
                val tail=if(proposal!=null) "/$proposal/record" else ""
                val result=client.api.request(HttpMethod.Post,path+tail,
                    HiltechRequestOptions(installationId=device,idempotencyKey=command.operation),requestBody=payload) {
                    json.decodeFromString(CompanyPeriodCertificationDto.serializer(),it)
                }
                check(result.organizationId==org && result.periodId==period &&
                    if(proposal!=null) result.recordedId==proposal && result.state=="CERTIFIED"
                    else result.snapshot==request?.snapshot && financeLookupIdIsUuid(result.proposalId.orEmpty()))
                pending=null
                page=result
            } catch(e:CancellationException) {throw e}
            catch(e:HiltechApiException) {
                if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
                if(e.httpStatus in setOf(400,403,404,409,422)) pending=null
                if(e.httpStatus in setOf(403,404,409)) {
                    page=null
                    revision++
                }
                error=true
            } catch(_:Exception) {error=true}
            finally {busy=false}
        }
    }
    if(readError) {
        HiltechPanel(Modifier.fillMaxWidth()) {
            Text(hiltechText("تعذر تحميل حالة شهادة المطابقة.","The reconciliation certificate status could not be loaded."),
                color=MaterialTheme.colorScheme.error)
            OutlinedButton(enabled=!busy && pending==null,onClick={revision++}) {
                Text(hiltechText("إعادة تحميل حالة الشهادة","Reload certificate status"))
            }
        }
    }
    val data=page ?: return
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(hiltechText("شهادة مطابقة الفترة","Period reconciliation certificate"),style=MaterialTheme.typography.titleMedium)
            CompanyCertificationFacts(data)
            if(data.canRequest && data.snapshot!=null) {
                OutlinedTextField(reference,{reference=it.take(180)},enabled=!busy && pending==null,singleLine=true,
                    label={Text(hiltechText("مرجع مراجعة الشركة","Company review reference"))},modifier=Modifier.fillMaxWidth())
                if(pending==null) OutlinedButton(enabled=!busy && reference.trim().length>=4,onClick={
                    val operation=newOperation()
                    send(CompanyCertificationCommand(operation,CompanyCertificationRequestDto(operation,data.snapshot,reference.trim())))
                }) {Text(hiltechText("إرسال المطابقة للاعتماد","Request reconciliation review"))}
            }
            if(data.canRecord && data.proposalId!=null && pending==null) OutlinedButton(enabled=!busy,
                onClick={send(CompanyCertificationCommand(newOperation(),proposal=data.proposalId))}) {
                Text(hiltechText("تسجيل شهادة المطابقة","Record reconciliation certificate"))
            }
            pending?.let {cmd->OutlinedButton(enabled=!busy,onClick={send(cmd)}) {
                Text(hiltechText("إعادة نفس العملية","Retry the same action"))
            }}
            if(error) Text(hiltechText("تعذر تسجيل المطابقة. راجع أدلة الفترة والاعتماد.",
                "The certificate could not be recorded. Check period evidence and approval."),color=MaterialTheme.colorScheme.error)
            if(pending==null) OutlinedButton(enabled=!busy,onClick={error=false;revision++}) {
                Text(hiltechText("تحديث حالة الشهادة","Refresh certificate status"))
            }
        }
    }
}

@Composable
internal fun CompanyPeriodCertificationApproval(
    api: ApprovalApiClient,approval: ApprovalRequestDto,device: String,newOperation: ()->String,
    reauthenticate: ()->Unit,recorded: (String)->Unit,
) = ContractBillingApproval(api,approval,device,newOperation,reauthenticate,recorded,
    hiltechText("اعتماد مطابقة الفترة","Approve period reconciliation"),load={
        api.companyPeriodCertificationReview(approval.approvalRequestId,device).also {check(it.proposalId==approval.subjectId)}
    },facts={CompanyCertificationFacts(it)})

@Composable
internal fun financePeriodDateRange(start: String,end: String): String {
    val from=hiltechDateText(start)
    val to=hiltechDateText(end)
    return hiltechText("من $from إلى $to","$from – $to")
}

@Composable
private fun CompanyCertificationFacts(data: CompanyPeriodCertificationDto) {
    HiltechKeyValue(hiltechText("الفترة","Fiscal period"),financePeriodDateRange(data.dateStart,data.dateEnd))
    data.reviewReference?.let {HiltechKeyValue(hiltechText("مرجع المراجعة","Review reference"),it)}
    Text(when(data.state) {
        "CERTIFIED" -> hiltechText("شهادة المطابقة مسجلة","Reconciliation certificate recorded")
        "APPROVED" -> hiltechText("معتمدة وجاهزة للتسجيل","Approved for recording")
        "PENDING" -> hiltechText("قيد المراجعة","In review")
        "REJECTED" -> hiltechText("المراجعة مرفوضة","Review rejected")
        "CHANGE_REQUESTED" -> hiltechText("المراجع طلب تعديلاً","Reviewer requested changes")
        "RECONCILED" -> hiltechText("أدلة المطابقة جاهزة للمراجعة","Reconciliations ready for review")
        else -> hiltechText("راجع أدلة المطابقة الناقصة أو المتغيرة","Review missing or changed reconciliation evidence")
    })
    data.checks.filter {data.state=="PENDING" || it.state!="PASS"}.forEach {check->
        HiltechKeyValue(readinessCheckLabel(check),if(check.state=="PASS") hiltechText("تم","Passed")
            else hiltechText("يتطلب مراجعة","Check required"))
    }
}
