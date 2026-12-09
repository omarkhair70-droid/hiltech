package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val PROJECT_COST_DISTRIBUTION_SUBJECT = "FINANCE_PROJECT_COST_DISTRIBUTION"

@Serializable
internal data class ProjectCostLineKeyDto(val periodId: String,val family: String,val journalId: String,val lineNumber: Int)
@Serializable
internal data class ProjectCostLineDto(
    val key: ProjectCostLineKeyDto,val accountCode: String,val currency: String,val amount: String,
    val direction: Int,val periodLabel: String,val currentDistributionId: String? = null,
)
@Serializable
internal data class ProjectCostSplitDto(val projectId: String,val projectName: String,val amount: String)
@Serializable
internal data class ProjectCostDistributionDto(
    val id: String,val organizationId: String,val line: ProjectCostLineDto,val reason: String,val policyReference: String,
    val replaces: String? = null,val splits: List<ProjectCostSplitDto>,val state: String,val canPost: Boolean = false,
)
@Serializable
private data class ProjectCostDistributionPageDto(
    val organizationId: String,val canPrepare: Boolean,val lines: List<ProjectCostLineDto>,
    val records: List<ProjectCostDistributionDto>,val hasMore: Boolean,
)
@Serializable
internal data class ProjectCostSplitInputDto(val projectId: String,val amount: String)
@Serializable
internal data class ProjectCostRequestDto(
    val operationId: String,val line: ProjectCostLineKeyDto,val replaces: String?,
    val policyReference: String,val reason: String,val splits: List<ProjectCostSplitInputDto>,
)
@Serializable
private data class ProjectCostOperationDto(val operationId: String)
internal data class ProjectCostRetry(val operation: String,val request: ProjectCostRequestDto?=null,val proposalId: String?=null)
private data class CostShareDraft(val project: FinanceProjectChoiceDto,val amount: String="")

class ProjectCostDistributionSession {
    internal var pending by mutableStateOf<ProjectCostRetry?>(null)
    internal var busy by mutableStateOf(false)
}

@Composable
internal fun ProjectCostDistributionPanel(
    source: FinanceProjectSourceApiClient,org: String,device: String,newOperation: ()->String,reauthenticate: ()->Unit,
    session: ProjectCostDistributionSession,onPosted: ()->Unit,
) {
    val scope=rememberCoroutineScope()
    val json=remember {Json { ignoreUnknownKeys=true }}
    val path="/v1/finance/organizations/$org/project-cost-distributions"
    var data by remember { mutableStateOf<ProjectCostDistributionPageDto?>(null) }
    var expanded by remember { mutableStateOf(session.pending!=null) }
    val busy=session.busy
    var offset by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var line by remember { mutableStateOf<ProjectCostLineDto?>(null) }
    val pending=session.pending
    var error by remember { mutableStateOf(false) }

    suspend fun refresh() {
        data=source.api.request(HttpMethod.Get,"$path?offset=$offset",HiltechRequestOptions(installationId=device)) {
            json.decodeFromString(ProjectCostDistributionPageDto.serializer(),it).also { page ->
                check(page.organizationId==org && page.records.all { row->row.organizationId==org })
            }
        }
    }
    LaunchedEffect(offset,revision) {
        try {refresh()}
        catch(e: CancellationException) {throw e}
        catch(e: HiltechApiException) {
            if(e.httpStatus in setOf(403,404)) data=null
            else if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
            else error=true
        } catch(_: Exception) {error=true}
    }

    fun send(command: ProjectCostRetry) {
        if(session.busy || session.pending?.let {it!=command}==true) return
        session.pending=command
        session.busy=true
        error=false
        scope.launch(start=CoroutineStart.UNDISPATCHED) {
            try {
                val id=command.proposalId
                val request=command.request
                val suffix=if(id!=null) "/$id/post" else ""
                if(id!=null) require(financeLookupIdIsUuid(id))
                val body=if(request!=null) json.encodeToString(ProjectCostRequestDto.serializer(),request)
                    else json.encodeToString(ProjectCostOperationDto.serializer(),ProjectCostOperationDto(command.operation))
                val row=source.api.request(HttpMethod.Post,path+suffix,HiltechRequestOptions(installationId=device,
                    idempotencyKey=command.operation),requestBody=body) { json.decodeFromString(ProjectCostDistributionDto.serializer(),it) }
                check(row.organizationId==org)
                if(id!=null) {
                    check(row.id==id && row.state in setOf("ACTIVE","VOIDED","REPLACED"))
                    onPosted()
                } else check(request!=null && row.line.key==request.line && row.replaces==request.replaces)
                session.pending=null
                line=null
                revision++
            } catch(e: CancellationException) {throw e}
            catch(e: HiltechApiException) {
                if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
                if(e.httpStatus in setOf(400,403,404,409,422)) session.pending=null
                error=true
            } catch(_: Exception) {error=true}
            finally {session.busy=false}
        }
    }

    val page=data ?: return
    OutlinedButton(enabled=!busy && pending==null,onClick={expanded=!expanded}) {
        Text(hiltechText("توزيع تكاليف المشاريع","Distribute project costs"))
    }
    if(!expanded) return
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(hiltechText("التوزيع من القيود المرحّلة","Distributions from posted expenses"),style=MaterialTheme.typography.titleMedium)
            if(page.canPrepare) {
                val selected=line
                if(selected==null) {
                    page.lines.forEach { entry ->
                        OutlinedButton(onClick={line=entry},modifier=Modifier.fillMaxWidth(),enabled=!busy) {
                            Column(Modifier.fillMaxWidth()) { ProjectCostLineDetails(entry) }
                        }
                    }
                    if(page.lines.isEmpty()) Text(hiltechText("لا توجد تكاليف مؤهلة في الفترات المفتوحة.","No eligible expenses in open periods."))
                    if(offset>0) TextButton(onClick={offset-=25},enabled=!busy) {Text(hiltechText("السابق","Previous"))}
                    if(page.hasMore) TextButton(onClick={offset+=25},enabled=!busy && offset<100_000) {Text(hiltechText("التالي","Next"))}
                } else {
                    ProjectCostLineDetails(selected)
                    TextButton(onClick={line=null},enabled=!busy && pending==null) {Text(hiltechText("اختيار قيد آخر","Choose another journal line"))}
                    ProjectCostSplitForm(source,org,device,selected,busy || pending!=null) { policy,reason,splits ->
                        val operation=newOperation()
                        send(ProjectCostRetry(operation,request=ProjectCostRequestDto(operation,selected.key,
                            selected.currentDistributionId,policy,reason,splits)))
                    }
                }
            }
            pending?.let { retry ->
                OutlinedButton(enabled=!busy,onClick={send(retry)}) {Text(hiltechText("إعادة نفس العملية","Retry the same action"))}
            }
            if(error) {
                Text(hiltechText("تعذر إتمام العملية. راجع القيد والتوزيع واحدث اعتماد.",
                    "The action could not be completed. Check the journal, distribution and latest approval."),
                    color=MaterialTheme.colorScheme.error)
                if(pending==null) TextButton(enabled=!busy,onClick={error=false;revision++}) {Text(hiltechText("تحديث","Refresh"))}
            }
            page.records.forEach { row ->
                HiltechPanel(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        ProjectCostDistributionFacts(row)
                        if(row.canPost && pending==null) OutlinedButton(enabled=!busy,
                            onClick={send(ProjectCostRetry(newOperation(),proposalId=row.id))}) {
                            Text(hiltechText("تسجيل التوزيع المعتمد","Record approved distribution"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProjectCostSplitForm(
    source: FinanceProjectSourceApiClient,org: String,device: String,line: ProjectCostLineDto,busy: Boolean,
    request: (String,String,List<ProjectCostSplitInputDto>)->Unit,
) {
    var query by remember(line.key) { mutableStateOf("") }
    var searched by remember(line.key) { mutableStateOf<String?>(null) }
    var choices by remember(line.key) { mutableStateOf<List<FinanceProjectChoiceDto>>(emptyList()) }
    var failed by remember(line.key) { mutableStateOf(false) }
    var searchVersion by remember(line.key) { mutableIntStateOf(0) }
    var policy by remember(line.key) { mutableStateOf("") }
    var reason by remember(line.key) { mutableStateOf("") }
    var shares by remember(line.key) { mutableStateOf<List<CostShareDraft>>(emptyList()) }
    var cancelDistribution by remember(line.key) { mutableStateOf(false) }
    LaunchedEffect(line.key,searched,searchVersion) {
        val term=searched ?: return@LaunchedEffect
        failed=false
        try { choices=source.choices(org,term,0,device).projects }
        catch(e: CancellationException) {throw e}
        catch(_: Exception) {failed=true}
    }
    if(line.currentDistributionId!=null) OutlinedButton(enabled=!busy,onClick={cancelDistribution=!cancelDistribution}) {
        Text(if(cancelDistribution) hiltechText("توزيع بديل","Replace with another distribution")
            else hiltechText("طلب إلغاء التوزيع الحالي","Request cancellation of the existing distribution"))
    }
    if(!cancelDistribution) {
        OutlinedTextField(query,{query=it.take(100)},label={Text(hiltechText("اسم المشروع أو رمزه","Project name or code"))},
            modifier=Modifier.fillMaxWidth(),singleLine=true,enabled=!busy)
        TextButton(enabled=!busy,onClick={searched=query.trim();searchVersion++}) {Text(hiltechText("بحث","Search"))}
        if(failed) Text(hiltechText("تعذر تحميل المشاريع.","Projects could not be loaded."))
        choices.filter { choice->shares.none { it.project.id==choice.id } }.take(25).forEach { choice ->
            TextButton(enabled=!busy && shares.size<50,onClick={shares=shares+CostShareDraft(choice)}) {
                Text("${choice.code} · ${choice.name}")
            }
        }
        shares.forEach { s ->
            Text("${s.project.code} · ${s.project.name}",style=MaterialTheme.typography.titleSmall)
            OutlinedTextField(s.amount,{ value->shares=shares.map {if(it.project.id==s.project.id) it.copy(amount=value.map { digit -> digit.digitToIntOrNull()?.digitToChar() ?: if(digit=='٫') '.' else digit }.joinToString("").take(25)) else it} },
                label={Text(hiltechText("نصيب المشروع من التكلفة","Project share"))},singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth(),enabled=!busy)
            TextButton(enabled=!busy,onClick={shares=shares.filter { it.project.id!=s.project.id }}) {
                Text(hiltechText("حذف المشروع من المقترح","Remove project from proposal"))
            }
        }
    }
    OutlinedTextField(policy,{ policy=it.take(180) },label={Text(hiltechText("مرجع سياسة الشركة","Company policy reference"))},
        modifier=Modifier.fillMaxWidth(),singleLine=true,enabled=!busy)
    OutlinedTextField(reason,{ reason=it.take(500) },label={Text(hiltechText("أساس التوزيع أو سبب التصحيح","Allocation basis or correction reason"))},
        modifier=Modifier.fillMaxWidth(),enabled=!busy)
    val validShares=shares.isNotEmpty() && shares.all { it.amount.matches(Regex("[0-9]{1,18}(\\.[0-9]{1,6})?")) &&
        it.amount.any { digit->digit in '1'..'9' } }
    OutlinedButton(enabled=!busy && policy.trim().length>=4 && reason.trim().length>=8 && (cancelDistribution || validShares),
        onClick={request(policy.trim(),reason.trim(),if(cancelDistribution) emptyList()
            else shares.map {ProjectCostSplitInputDto(it.project.id,it.amount)})}) {
        Text(hiltechText("إرسال للاعتماد","Request independent review"))
    }
}

@Composable
internal fun ProjectCostDistributionApproval(
    api: ApprovalApiClient,approval: ApprovalRequestDto,device: String,newOperation: ()->String,
    reauthenticate: ()->Unit,onRecorded: (String)->Unit,
) = ContractBillingApproval(api,approval,device,newOperation,reauthenticate,onRecorded,
    hiltechText("اعتماد التوزيع","Approve distribution"),load={
        api.projectCostDistributionReview(approval.approvalRequestId,device).also {check(it.id==approval.subjectId)}
    },facts={ProjectCostDistributionFacts(it)})

@Composable
private fun ProjectCostLineDetails(line: ProjectCostLineDto) {
    Text(when(line.key.family) {
        "AP" -> hiltechText("مصروف من قيد مورد","Expense from supplier journal")
        "SERVICE_AP" -> hiltechText("مصروف خدمة مشتراة","Purchased service expense")
        "AP_REVERSAL" -> hiltechText("عكس قيد مورد","Supplier journal reversal")
        "PAYROLL" -> hiltechText("تكلفة رواتب معترف بها","Posted payroll expense")
        "FIXED_ASSET" -> hiltechText("تكلفة أصول ثابتة","Fixed asset expense")
        else -> hiltechText("مصروف تسوية","Settlement expense")
    },style=MaterialTheme.typography.titleSmall)
    val sign=if(line.direction<0) "−" else ""
    HiltechKeyValue(hiltechText("حساب التكلفة","Expense account"),"${line.accountCode} · $sign${line.amount} ${line.currency}")
    HiltechKeyValue(hiltechText("الفترة المحاسبية","Fiscal period"),line.periodLabel)
    HiltechKeyValue(hiltechText("القيد والسطر","Journal and line"),"${line.key.journalId.take(8)} · ${line.key.lineNumber}")
}

@Composable
private fun ProjectCostDistributionFacts(row: ProjectCostDistributionDto) {
    ProjectCostLineDetails(row.line)
    HiltechKeyValue(hiltechText("سياسة الشركة","Company policy"),row.policyReference)
    Text(row.reason)
    if(row.replaces!=null) Text(hiltechText("تصحيح لتوزيع مسجل","Correction to a recorded distribution"))
    if(row.splits.isEmpty()) Text(hiltechText("إلغاء التوزيع","Distribution cancellation"))
    row.splits.forEach { split->HiltechKeyValue(split.projectName,"${split.amount} ${row.line.currency}") }
    Text(when(row.state) {
        "ACTIVE" -> hiltechText("توزيع مسجل","Distribution recorded")
        "VOIDED" -> hiltechText("توزيع ملغى","Distribution cancelled")
        "REPLACED" -> hiltechText("استُبدل بتوزيع أحدث","Replaced by a later distribution")
        "APPROVED" -> hiltechText("معتمد للتسجيل","Approved for recording")
        "REJECTED" -> hiltechText("مرفوض","Rejected")
        "STALE" -> hiltechText("تغير أساس التوزيع","Distribution source changed")
        else -> hiltechText("قيد المراجعة","In review")
    })
}
