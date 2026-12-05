package com.hiltech.shared.core.service

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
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
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val CONTRACT_SLA_REVIEW="SERVICE_CONTRACT_SLA"
private val permittedPauses=listOf("CLIENT_ACCESS","AWAITING_CLIENT_DECISION","EXTERNAL_DEPENDENCY")
private val contractualProofActions=setOf("RESPONSE_CONFIRMED","RESOLUTION_CONFIRMED")

@Serializable
internal data class ContractSlaPrepareDto(
    val operationId:String,val termsReference:String,val effectiveFrom:String,val zone:String,val weekdays:Int,
    val opens:Int,val closes:Int,val exclusions:List<String>,val responseMinutes:Int,val resolutionMinutes:Int,val pauses:List<String>,
)
@Serializable
internal data class ContractSlaPolicyDto(
    val id:String,val contractId:String,val termsReference:String,val effectiveFrom:String,val zone:String,val weekdays:Int,
    val opens:Int,val closes:Int,val exclusions:List<String>,val responseMinutes:Int,val resolutionMinutes:Int,val pauses:List<String>,
    val ownerName:String,val state:String,val approvalRequestId:String?=null,
)
@Serializable internal data class ContractSlaProjectPageDto(
    val projectId:String,val canPrepare:Boolean,val ownerName:String?=null,val policies:List<ContractSlaPolicyDto>,
)
@Serializable internal data class ContractSlaEventDto(
    val operationId:String,val policyId:String,val expectedVersion:Int,val action:String,val reason:String,
    val occurredAt:String?=null,val evidenceId:String?=null,
)
@Serializable internal data class ContractSlaTargetDto(val state:String,val deadline:String?=null,val completedAt:String?=null)
@Serializable internal data class ContractSlaProofDto(val id:String,val label:String)
@Serializable internal data class ContractSlaEventRowDto(
    val number:Int,val action:String,val reason:String,val actual:String,val actor:String,val automaticDeadline:String?=null,
    val acknowledgedEscalationNumber: Int? = null,
)
@Serializable internal data class ContractSlaTicketDto(
    val ticketId:String,val policy:ContractSlaPolicyDto?=null,val latestVersion:Int,val response:ContractSlaTargetDto?=null,
    val resolution:ContractSlaTargetDto?=null,val escalated:Boolean,val actions:List<String>,
    val proofs:List<ContractSlaProofDto>,val history:List<ContractSlaEventRowDto>,
)

@Composable
internal fun ContractSlaWorkspace(client:SupportTimeApiClient,project:String,ticket:String?,device:String,newOperation:()->String) {
    val scope=rememberCoroutineScope()
    var policies by remember { mutableStateOf<ContractSlaProjectPageDto?>(null) }
    var clock by remember { mutableStateOf<ContractSlaTicketDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    var pendingPolicy by remember { mutableStateOf<ContractSlaPrepareDto?>(null) }
    var pendingEvent by remember { mutableStateOf<ContractSlaEventDto?>(null) }
    suspend fun refresh() {
        if(ticket==null) policies=client.slaProject(project,device).also { check(it.projectId==project) }
        else clock=client.slaTicket(project,ticket,device).also { check(it.ticketId==ticket) }
    }
    fun run(action:suspend ()->Unit) {
        if(busy)return
        busy=true
        failure=false
        scope.launch {
            try { action() }
            catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){
                if ((error as? HiltechApiException)?.httpStatus in setOf(400,403,404,409,422)) {
                    pendingPolicy=null
                    pendingEvent=null
                }
                failure=true
            } finally { busy=false }
        }
    }
    LaunchedEffect(Unit) { run { refresh() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled=!busy,onClick={run{refresh()}}) {Text(hiltechText("تحديث مستويات الخدمة", "Refresh service levels"))}
        if (failure) Text(hiltechText("تعذر تأكيد المصدر. راجع بيانات الطلب أو أعد المحاولة.", "Could not confirm the source. Check the request or retry."),
            color=MaterialTheme.colorScheme.error)
        policies?.let { page ->
            page.policies.forEach { HiltechPanel(Modifier.fillMaxWidth()) { ContractSlaTerms(it) } }
            if(!page.canPrepare) Text(hiltechText("يتطلب الإعداد عقدًا موقعًا ومسؤول مشروع ومراجعًا مستقلًا.", "Setup requires a signed contract, project owner and independent reviewer."))
            if(page.canPrepare || pendingPolicy!=null) ContractSlaPolicyForm(busy || pendingPolicy!=null) { draft ->
                val input=pendingPolicy ?: draft.copy(operationId=newOperation())
                pendingPolicy=input
                run {
                    val saved=client.slaPrepare(project,input,device)
                    check(saved.approvalRequestId!=null && saved.termsReference==input.termsReference)
                    pendingPolicy=null
                    refresh()
                }
            }
            pendingPolicy?.let { input -> OutlinedButton(enabled=!busy,onClick={run{
                val saved=client.slaPrepare(project,input,device)
                check(saved.approvalRequestId!=null && saved.termsReference==input.termsReference)
                pendingPolicy=null
                refresh()
            }}) {Text(hiltechText("إعادة محاولة طلب السياسة", "Retry policy request"))} }
        }
        clock?.let { page ->
            page.policy?.let { ContractSlaTerms(it) }
                ?: Text(hiltechText("لا توجد شروط خدمة معتمدة تغطي هذا البلاغ.", "No approved contractual service level covers this ticket."))
            page.response?.let { SlaTarget(hiltechText("الرد التعاقدي", "Contractual response"),it) }
            page.resolution?.let { SlaTarget(hiltechText("الحل التعاقدي", "Contractual resolution"),it) }
            if(page.escalated) Text(hiltechText("تصعيد بانتظار تأكيد المسؤول.", "An escalation awaits the owner's acknowledgement."))
            if(ticket!=null && page.policy!=null) {
                ContractSlaActionForm(page,busy || pendingEvent!=null) { action,reason,time,proof ->
                    val input=ContractSlaEventDto(newOperation(),page.policy.id,page.latestVersion,action,reason,time,proof)
                    pendingEvent=input
                    run {
                        val saved=client.slaRecord(project,ticket,input,device)
                        check(saved.ticketId==ticket && saved.latestVersion>input.expectedVersion)
                        pendingEvent=null
                        clock=saved
                    }
                }
                pendingEvent?.let { input -> OutlinedButton(enabled=!busy,onClick={run{
                    val saved=client.slaRecord(project,ticket,input,device)
                    check(saved.ticketId==ticket && saved.latestVersion>input.expectedVersion)
                    pendingEvent=null
                    clock=saved
                }}) {Text(hiltechText("إعادة محاولة نفس الإجراء", "Retry this action"))} }
            }
            page.history.asReversed().forEach { event ->
                val deadline = event.automaticDeadline
                val actor = if (deadline == null) event.actor else hiltechText("مراقبة المهل التعاقدية", "Contract deadline monitor")
                val acknowledged = page.history.firstOrNull { it.number == event.acknowledgedEscalationNumber }?.action
                val title = when (acknowledged) {
                    "RESPONSE_ESCALATED" -> hiltechText("تم تأكيد الاطلاع على تصعيد مهلة الاستجابة", "Response escalation acknowledged")
                    "RESOLUTION_ESCALATED" -> hiltechText("تم تأكيد الاطلاع على تصعيد مهلة الحل", "Resolution escalation acknowledged")
                    else -> slaName(event.action)
                }
                HiltechKeyValue(title,"$actor · ${event.actual}")
                if (deadline == null) Text(event.reason)
                else HiltechKeyValue(hiltechText("الموعد التعاقدي الفائت", "Missed contractual deadline"), deadline)
            }
        }
    }
}

@Composable
private fun ContractSlaPolicyForm(disabled:Boolean,submit:(ContractSlaPrepareDto)->Unit) {
    var terms by remember { mutableStateOf("") }
    var effective by remember { mutableStateOf("") }
    var zone by remember { mutableStateOf("") }
    var opens by remember { mutableStateOf("") }
    var closes by remember { mutableStateOf("") }
    var response by remember { mutableStateOf("") }
    var resolution by remember { mutableStateOf("") }
    var weekdays by remember { mutableIntStateOf(0) }
    var pauses by remember { mutableStateOf(setOf<String>()) }
    var exclusions by remember { mutableStateOf(setOf<String>()) }
    var holiday by remember { mutableStateOf("") }
    Text(hiltechText("إعداد شروط الخدمة من العقد", "Prepare service levels from the contract"),style=MaterialTheme.typography.titleMedium)
    OutlinedTextField(terms,{terms=it.take(180)},enabled=!disabled,label={Text(hiltechText("مرجع بند الخدمة", "Service clause reference"))})
    HiltechDateField(hiltechText("بداية سريان الشروط", "Effective from"),effective,{effective=it},enabled=!disabled,optional=false)
    OutlinedTextField(zone,{zone=it},enabled=!disabled,label={Text(hiltechText("المنطقة الزمنية مثل Africa/Cairo", "Time zone, e.g. Africa/Cairo"))})
    val days=listOf(hiltechText("الاثنين","Mon"),hiltechText("الثلاثاء","Tue"),hiltechText("الأربعاء","Wed"),hiltechText("الخميس","Thu"),
        hiltechText("الجمعة","Fri"),hiltechText("السبت","Sat"),hiltechText("الأحد","Sun"))
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        days.forEachIndexed { i,day ->
            val bit=1 shl i
            FilterChip(selected=(weekdays and bit) != 0,onClick={weekdays=weekdays xor bit},enabled=!disabled,label={Text(day)})
        }
    }
    OutlinedTextField(opens,{opens=it},enabled=!disabled,label={Text(hiltechText("بداية الخدمة HH:MM", "Service opens HH:MM"))})
    OutlinedTextField(closes,{closes=it},enabled=!disabled,label={Text(hiltechText("نهاية الخدمة HH:MM", "Service closes HH:MM"))})
    OutlinedTextField(response,{response=it},enabled=!disabled,label={Text(hiltechText("مهلة الرد بالدقائق", "Response target in minutes"))})
    OutlinedTextField(resolution,{resolution=it},enabled=!disabled,label={Text(hiltechText("مهلة الحل بالدقائق", "Resolution target in minutes"))})
    Text(hiltechText("أسباب التوقف المسموح بها", "Permitted pause reasons"))
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        permittedPauses.forEach { reason ->
            FilterChip(reason in pauses,{pauses=if(reason in pauses)pauses-reason else pauses+reason},enabled=!disabled,label={Text(slaName(reason))})
        }
    }
    HiltechDateField(hiltechText("تاريخ مستبعد من التقويم", "Calendar exception"),holiday,{holiday=it},enabled=!disabled)
    OutlinedButton(enabled=!disabled && holiday.isNotBlank(),onClick={exclusions=exclusions+holiday;holiday=""}) {
        Text(hiltechText("إضافة يوم مستبعد", "Add excluded date"))
    }
    exclusions.sorted().forEach { date ->
        OutlinedButton(enabled=!disabled,onClick={exclusions=exclusions-date}) {Text(hiltechText("إزالة", "Remove")+" "+date)}
    }
    val start=slaMinute(opens)
    val end=slaMinute(closes)
    val reply=response.toIntOrNull()
    val resolve=resolution.toIntOrNull()
    val valid=terms.isNotBlank() && effective.isNotBlank() && zone.isNotBlank() && weekdays>0 &&
        start!=null && end!=null && start<end && reply!=null && resolve!=null && reply in 1..259200 && resolve in reply..259200
    OutlinedButton(enabled=!disabled && valid,onClick={
        submit(ContractSlaPrepareDto("",terms.trim(),effective,zone.trim(),weekdays,requireNotNull(start),
            requireNotNull(end),exclusions.sorted(),requireNotNull(reply),requireNotNull(resolve),pauses.sorted()))
    }) {Text(hiltechText("إرسال شروط الخدمة للمراجعة", "Submit service levels for review"))}
}

private fun slaMinute(input:String):Int? {
    if(!input.matches(Regex("[0-9]{2}:[0-9]{2}")))return null
    val h=input.take(2).toInt()
    val m=input.takeLast(2).toInt()
    return if(h==24 && m==0)1440 else (h*60+m).takeIf { h in 0..23 && m in 0..59 }
}
private fun minuteLabel(value:Int)="${(value/60).toString().padStart(2,'0')}:${(value%60).toString().padStart(2,'0')}"

@Composable
private fun ContractSlaActionForm(page:ContractSlaTicketDto,disabled:Boolean,submit:(String,String,String?,String?)->Unit) {
    var action by remember(page.latestVersion) { mutableStateOf("") }
    var reason by remember(page.latestVersion,action) { mutableStateOf("") }
    var evidence by remember(page.latestVersion,action) { mutableStateOf("") }
    var at by remember(page.latestVersion,action) { mutableStateOf("") }
    if(page.actions.isEmpty())return
    HiltechRecordPicker(hiltechText("الإجراء", "Service action"),action,page.actions.map { HiltechRecordChoice(it,slaName(it)) },
        {action=it},allowKnownReference=false,enabled=!disabled)
    if(action.isBlank())return
    if(action=="PAUSE_AUTHORIZED") HiltechRecordPicker(hiltechText("سبب التوقف التعاقدي", "Contractual pause reason"),reason,
        page.policy?.pauses.orEmpty().map { HiltechRecordChoice(it,slaName(it)) },{reason=it},allowKnownReference=false,enabled=!disabled)
    else OutlinedTextField(reason,{reason=it.take(500)},enabled=!disabled,label={Text(hiltechText("السبب", "Reason"))})
    val proof=action in contractualProofActions
    if(proof) {
        HiltechRecordPicker(hiltechText("دليل رد العميل", "Client response evidence"),evidence,
            page.proofs.map { HiltechRecordChoice(it.id,it.label) },{evidence=it},allowKnownReference=false,enabled=!disabled)
        OutlinedTextField(at,{at=it.trim()},enabled=!disabled,
            label={Text(hiltechText("وقت الحدث مع فرق التوقيت", "Actual event time with offset"))},
            supportingText={Text("2026-12-01T09:00:00+02:00")})
    }
    OutlinedButton(enabled=!disabled && reason.isNotBlank() && (!proof || evidence.isNotBlank() && at.isNotBlank()),onClick={
        submit(action,reason.trim(),at.takeIf { proof },evidence.takeIf { proof })
    }) {Text(hiltechText("تسجيل الإجراء", "Record service action"))}
}

@Composable
internal fun SlaTarget(label:String,target:ContractSlaTargetDto) {
    HiltechKeyValue(label,slaName(target.state))
    target.deadline?.let { HiltechKeyValue(hiltechText("الموعد", "Deadline"),it) }
    target.completedAt?.let { HiltechKeyValue(hiltechText("تم في", "Completed at"),it) }
}

@Composable
private fun ContractSlaTerms(p:ContractSlaPolicyDto) {
    Text(p.termsReference,style=MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("الحالة", "Status"),slaName(p.state))
    HiltechKeyValue(hiltechText("ساري من", "Effective from"),p.effectiveFrom)
    HiltechKeyValue(hiltechText("ساعات الخدمة", "Service hours"),minuteLabel(p.opens)+" — "+minuteLabel(p.closes)+" · "+p.zone)
    HiltechKeyValue(hiltechText("أيام الخدمة", "Service days"),
        listOf(hiltechText("اثنين","Mon"),hiltechText("ثلاثاء","Tue"),hiltechText("أربعاء","Wed"),hiltechText("خميس","Thu"),
            hiltechText("جمعة","Fri"),hiltechText("سبت","Sat"),hiltechText("أحد","Sun"))
            .filterIndexed { index,_->(p.weekdays and (1 shl index)) != 0 }.joinToString(" · "))
    HiltechKeyValue(hiltechText("دقائق الرد / الحل", "Response / resolution minutes"),"${p.responseMinutes} / ${p.resolutionMinutes}")
    HiltechKeyValue(hiltechText("مسؤول التصعيد", "Escalation owner"),p.ownerName)
    if(p.pauses.isNotEmpty()) HiltechKeyValue(hiltechText("التوقف المسموح", "Permitted pauses"),
        p.pauses.map { slaName(it) }.joinToString(" · "))
    if(p.exclusions.isNotEmpty()) HiltechKeyValue(hiltechText("الأيام المستبعدة", "Excluded dates"),p.exclusions.joinToString(" · "))
}

@Composable
private fun slaName(type:String):String=when(type) {
    "CLIENT_ACCESS"->hiltechText("إتاحة الموقع", "Client access")
    "AWAITING_CLIENT_DECISION"->hiltechText("بانتظار قرار العميل", "Awaiting client decision")
    "EXTERNAL_DEPENDENCY"->hiltechText("اعتماد خارجي", "External dependency")
    "RESPONSE_CONFIRMED"->hiltechText("تأكيد الرد", "Confirm response")
    "RESOLUTION_CONFIRMED"->hiltechText("تأكيد الحل", "Confirm resolution")
    "SERVICE_REOPENED"->hiltechText("إعادة فتح البلاغ تعاقديًا", "Reopen contractual case")
    "PAUSE_AUTHORIZED"->hiltechText("بدء توقف تعاقدي", "Authorize contractual pause")
    "PAUSE_ENDED"->hiltechText("استئناف التوقيت", "Resume contractual timing")
    "RESPONSE_ESCALATED"->hiltechText("تصعيد تأخر الرد", "Escalate overdue response")
    "RESOLUTION_ESCALATED"->hiltechText("تصعيد تأخر الحل", "Escalate overdue resolution")
    "ESCALATION_ACKNOWLEDGED"->hiltechText("تأكيد استلام التصعيد", "Acknowledge escalation")
    "PAUSED"->hiltechText("متوقف بموجب العقد", "Contractual pause")
    "OVERDUE"->hiltechText("تجاوز الموعد", "Overdue")
    "TRACKING"->hiltechText("قيد المتابعة", "Tracking")
    "MET"->hiltechText("في الموعد", "Met")
    "BREACHED"->hiltechText("تم بعد الموعد", "Completed late")
    "PENDING"->hiltechText("قيد المراجعة", "Under review")
    "APPROVED"->hiltechText("معتمد", "Approved")
    "REJECTED"->hiltechText("مرفوض", "Rejected")
    else->type
}

@Composable
internal fun ContractSlaReview(client:ApprovalApiClient,approval:ApprovalRequestDto,device:String,
                               newOperation:()->String,reauthenticate:()->Unit,recorded:(String)->Unit)=key(approval.approvalRequestId) {
    val scope=rememberCoroutineScope()
    var row by remember { mutableStateOf<ContractSlaPolicyDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row=client.slaReview(approval.approvalRequestId,device).also {
                check(it.id==approval.subjectId && it.approvalRequestId==approval.approvalRequestId)
            }
            failed=false
        } catch(cancelled:CancellationException){throw cancelled}
        catch(_:Exception){row=null;failed=true}
    }
    fun send(input:ApprovalDecisionRequestDto) {
        pending=input
        busy=true
        failed=false
        scope.launch {
            try {
                val r=client.decide(approval.approvalRequestId,input,device)
                check(r.approvalRequestId==approval.approvalRequestId)
                pending=null
                recorded(r.state)
            } catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){failed=true}
            finally {busy=false}
        }
    }
    row?.let {
        ContractSlaTerms(it)
        OutlinedTextField(note,{note=it.take(500)},enabled=!busy && pending==null,label={Text(hiltechText("سبب القرار", "Decision reason"))})
        if(pending==null) Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            OutlinedButton(enabled=!busy && note.isNotBlank(),onClick={send(ApprovalDecisionRequestDto(newOperation(),"APPROVE",note.trim()))}) {
                Text(hiltechText("اعتماد الشروط", "Approve terms"))
            }
            OutlinedButton(enabled=!busy && note.isNotBlank(),onClick={send(ApprovalDecisionRequestDto(newOperation(),"REJECT",note.trim()))}) {
                Text(hiltechText("رفض", "Reject"))
            }
        }
    }
    if(failed) {
        Text(hiltechText("تعذر إكمال المراجعة.", "Could not complete the review."))
        OutlinedButton(enabled=!busy,onClick={pending?.let(::send) ?: run {revision++}}) {Text(hiltechText("إعادة المحاولة", "Retry"))}
        if(pending!=null) OutlinedButton(enabled=!busy,onClick=reauthenticate) {Text(hiltechText("تجديد التحقق", "Reauthenticate"))}
    }
}
