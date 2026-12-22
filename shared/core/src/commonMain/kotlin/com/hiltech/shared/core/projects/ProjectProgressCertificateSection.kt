package com.hiltech.shared.core.projects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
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
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

internal const val PROJECT_PROGRESS_REVIEW = "PROJECT_PROGRESS_CERTIFICATE"
private val progressMoney = Regex("[0-9]{1,15}(\\.[0-9]{1,4})?")

@Serializable
internal data class ProjectProgressPrepareDto(
    val operationId:String, val basis:String, val reference:String, val valuationReference:String,
    val duePercentage:String, val deduction:String, val tax:String,
)
@Serializable internal data class ProjectProgressOperationDto(val operationId:String)
@Serializable
internal data class ProjectProgressLineDto(
    val id:String, val code:String, val description:String, val unit:String, val rate:JsonPrimitive,
    val previous:JsonPrimitive, val current:JsonPrimitive, val cumulative:JsonPrimitive,
)
@Serializable
internal data class ProjectProgressCertificateDto(
    val id:String, val projectId:String, val organizationId:String, val reference:String, val valuationReference:String,
    val currency:String, val gross:JsonPrimitive, val duePercentage:JsonPrimitive, val deduction:JsonPrimitive,
    val tax:JsonPrimitive, val amount:JsonPrimitive, val state:String, val lines:List<ProjectProgressLineDto>,
    val approvalRequestId:String?=null,
)
@Serializable
internal data class ProjectProgressPageDto(
    val projectId:String, val organizationId:String, val basis:String, val currency:String,
    val lines:List<ProjectProgressLineDto>, val certificates:List<ProjectProgressCertificateDto>, val canSubmit:Boolean,
)

@Composable
internal fun ProjectProgressCertificateSection(
    client:PlanningApiClient, org:String, project:String, installation:String, newOperationId:()->String,
) {
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf<ProjectProgressPageDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var receipt by remember { mutableStateOf<ProjectProgressCertificateDto?>(null) }
    var reference by remember { mutableStateOf("") }
    var valuation by remember { mutableStateOf("") }
    var percent by remember { mutableStateOf("") }
    var deduction by remember { mutableStateOf("") }
    var tax by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ProjectProgressPrepareDto?>(null) }
    var publishing by remember { mutableStateOf<Pair<String,ProjectProgressOperationDto>?>(null) }
    val failed=hiltechText("تعذر تأكيد العملية. راجع المصدر أو أعد المحاولة.", "Could not confirm the operation. Check the source or retry.")

    suspend fun read()=client.progressCertificates(project,installation).also {
        check(it.organizationId==org && it.projectId==project)
    }
    fun run(action:suspend ()->Unit) {
        if (busy) return
        busy=true
        error=false
        scope.launch {
            try { action() }
            catch(cancelled:CancellationException){throw cancelled}
            catch(failure:Exception){
                if ((failure as? HiltechApiException)?.httpStatus in setOf(400,403,404,409,422)) {
                    pending=null
                    publishing=null
                }
                error=true
            }
            finally {busy=false}
        }
    }

    OutlinedButton(enabled=!busy,onClick={run{page=read()}}) {
        Text(hiltechText("مستخلصات المشروع", "Progress certificates"))
    }
    if(error) Text(failed,color=MaterialTheme.colorScheme.error)
    receipt?.let { row ->
        Text(hiltechText("تم تسجيل المستخلص", "Certificate recorded") + " · " + row.reference + " · " + row.amount.content + " " + row.currency)
    }
    val current=page ?: return
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            current.certificates.forEach { row ->
                HiltechKeyValue(row.reference, progressState(row.state) + " · " + row.amount.content + " " + row.currency)
                if (row.state=="APPROVED" || publishing?.first==row.id) {
                    OutlinedButton(enabled=!busy && pending==null && (publishing==null || publishing?.first==row.id),onClick={
                        val input=publishing?.second ?: ProjectProgressOperationDto(newOperationId())
                        publishing=row.id to input
                        run {
                            val p=client.publishProgress(project,row.id,input,installation)
                            check(p.id==row.id && p.projectId==project && p.organizationId==org && p.state=="CERTIFIED")
                            publishing=null
                            receipt=p
                            page=read()
                        }
                    }) {Text(hiltechText("إتاحة للمالية", "Release to Finance"))}
                }
            }
            if (!current.canSubmit) Text(hiltechText("يتطلب تجهيز المستخلص تعيين مراجع مستقل في إعدادات الشركة.",
                "Assign an independent reviewer in company settings to prepare a certificate."))
            if (current.lines.isEmpty() && pending==null) Text(hiltechText("لا توجد قياسات جديدة جاهزة للمستخلص.", "There are no new measured quantities."))
            if ((current.lines.isNotEmpty() && current.canSubmit) || pending!=null) {
                Text(hiltechText("قياسات المستخلص التالي", "Measurements for the next certificate"),style=MaterialTheme.typography.titleSmall)
                current.lines.forEach { ProgressCertificateLine(it) }
                val editable = !busy && pending==null && publishing==null
                OutlinedTextField(reference,{reference=it.take(140)},enabled=editable,label={Text(hiltechText("مرجع المستخلص", "Certificate reference"))})
                OutlinedTextField(valuation,{valuation=it.take(180)},enabled=editable,label={Text(hiltechText("مرجع شروط التقييم والضريبة", "Valuation and tax reference"))})
                OutlinedTextField(percent,{percent=it},enabled=editable,label={Text(hiltechText("نسبة الاستحقاق", "Due percentage"))})
                OutlinedTextField(deduction,{deduction=it},enabled=editable,label={Text(hiltechText("الخصم المعتمد", "Approved deduction"))})
                OutlinedTextField(tax,{tax=it},enabled=editable,label={Text(hiltechText("الضريبة المعتمدة", "Approved tax amount"))})
                val valid=reference.trim().length in 8..140 && valuation.isNotBlank() && listOf(percent,deduction,tax).all(progressMoney::matches)
                OutlinedButton(enabled=!busy && publishing==null && (pending!=null || valid && current.canSubmit && current.lines.isNotEmpty()),onClick={
                    val input=pending ?: ProjectProgressPrepareDto(newOperationId(),current.basis,reference.trim(),valuation.trim(),percent,deduction,tax)
                    pending=input
                    run {
                        val p=client.prepareProgress(project,input,installation)
                        check(p.organizationId==org && p.projectId==project && p.reference==input.reference && p.approvalRequestId!=null)
                        pending=null
                        receipt=p
                        reference=""
                        valuation=""
                        percent=""
                        deduction=""
                        tax=""
                        page=read()
                    }
                }) {Text(if(pending==null) hiltechText("إرسال المستخلص للمراجعة", "Submit certificate for review")
                    else hiltechText("إعادة محاولة نفس المستخلص", "Retry this certificate"))}
            }
        }
    }
}

@Composable
private fun ProgressCertificateLine(line:ProjectProgressLineDto) {
    Text(line.code + " · " + line.description,style=MaterialTheme.typography.titleSmall)
    HiltechKeyValue(hiltechText("السابق / الحالي / التراكمي", "Previous / current / cumulative"),
        "${line.previous.content} / ${line.current.content} / ${line.cumulative.content} ${line.unit}")
    HiltechKeyValue(hiltechText("سعر الوحدة", "Unit rate"),line.rate.content)
}

@Composable
private fun progressState(state:String):String=when(state) {
    "PENDING" -> hiltechText("قيد المراجعة", "Under review")
    "APPROVED" -> hiltechText("تم الاعتماد", "Approved")
    "CERTIFIED" -> hiltechText("متاح للمالية", "Released to Finance")
    "STALE" -> hiltechText("تغيّر المصدر", "Source changed")
    "REJECTED" -> hiltechText("مرفوض", "Rejected")
    "CHANGE_REQUESTED" -> hiltechText("مطلوب تعديل", "Changes requested")
    else -> hiltechText("المراجعة غير متاحة", "Review unavailable")
}

@Composable
internal fun ProjectProgressCertificateReview(
    client:ApprovalApiClient, approval:ApprovalRequestDto, installation:String, newOperationId:()->String,
    onReauthenticate:()->Unit, onRecorded:(String)->Unit,
)=key(approval.approvalRequestId,approval.subjectVersion) {
    val scope=rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var row by remember { mutableStateOf<ProjectProgressCertificateDto?>(null) }
    var reviewed by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(revision) {
        error=false
        try {
            row=client.progressReview(approval.approvalRequestId,installation).also {
                check(it.id==approval.subjectId && it.approvalRequestId==approval.approvalRequestId)
            }
        } catch(cancelled:CancellationException){throw cancelled}
        catch(_:Exception){row=null;error=true}
    }
    fun decide(input:ApprovalDecisionRequestDto) {
        pending=input
        busy=true
        error=false
        scope.launch {
            try {
                val result=client.decide(approval.approvalRequestId,input,installation)
                val expected = if(input.decision=="APPROVE") "APPROVED" else "REJECTED"
                check(result.approvalRequestId==approval.approvalRequestId && result.state==expected)
                pending=null
                onRecorded(result.state)
            } catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){error=true}
            finally {busy=false}
        }
    }
    Text(hiltechText("مراجعة مستخلص المشروع", "Review progress certificate"),style=MaterialTheme.typography.titleLarge)
    row?.let {
        HiltechKeyValue(it.reference,it.valuationReference)
        it.lines.forEach { line -> ProgressCertificateLine(line) }
        HiltechKeyValue(hiltechText("إجمالي القياس", "Measured gross"),it.gross.content + " " + it.currency)
        HiltechKeyValue(hiltechText("الاستحقاق", "Due percentage"),it.duePercentage.content + "%")
        HiltechKeyValue(hiltechText("الخصم", "Deduction"),it.deduction.content)
        HiltechKeyValue(hiltechText("الضريبة", "Tax"),it.tax.content)
        HiltechKeyValue(hiltechText("القيمة للفوترة", "Billable amount"),it.amount.content + " " + it.currency)
        Row {
            Checkbox(reviewed,{reviewed=it},enabled=!busy && pending==null)
            Text(hiltechText("راجعت الكميات والقيمة ومرجع المستخلص.", "I reviewed the quantities, valuation and reference."))
        }
        OutlinedTextField(note,{note=it.take(500)},enabled=!busy && pending==null,label={Text(hiltechText("ملاحظة أو سبب الرفض", "Review note or reason for rejection"))})
        if (pending==null) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled=!busy && reviewed,onClick={
                decide(ApprovalDecisionRequestDto(newOperationId(),"APPROVE",note.trim().ifBlank{null}))
            }) {Text(hiltechText("اعتماد", "Approve"))}
            OutlinedButton(enabled=!busy && note.isNotBlank(),onClick={
                decide(ApprovalDecisionRequestDto(newOperationId(),"REJECT",note.trim()))
            }) {Text(hiltechText("رفض", "Reject"))}
        }
    }
    if (error) {
        Text(hiltechText("تعذر التحقق من الطلب أو تسجيل القرار.", "Could not verify the request or record the decision."))
        OutlinedButton(enabled=!busy,onClick={pending?.let(::decide) ?: run {revision++}}) {Text(hiltechText("إعادة المحاولة", "Retry"))}
        if(pending!=null) OutlinedButton(onClick=onReauthenticate,enabled=!busy) {Text(hiltechText("تجديد التحقق", "Reauthenticate"))}
    }
}
