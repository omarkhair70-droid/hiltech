package com.hiltech.shared.core.projects

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val PROJECT_VARIATION_REVIEW = "PROJECT_CONTRACT_VARIATION"

@Serializable internal data class VariationPackageDto(val id: String, val title: String, val version: Long, val plannedEnd: String? = null)
@Serializable internal data class VariationEvidenceDto(val id: String, val title: String)
@Serializable internal data class ProjectVariationDto(
    val id: String, val reference: String, val workPackageId: String, val workPackageTitle: String,
    val issues: String, val technical: String, val schedule: String, val cost: String, val priorScope: String? = null,
    val updatedScope: String, val priorEnd: String? = null, val proposedEnd: String? = null, val currency: String,
    val valueChange: String, val state: String, val revisesId: String? = null, val clientReference: String? = null,
    val canRecordClientDecision: Boolean,
)
@Serializable internal data class VariationsPageDto(
    val projectId: String, val canPrepare: Boolean, val currency: String? = null, val packages: List<VariationPackageDto>,
    val evidence: List<VariationEvidenceDto>, val rows: List<ProjectVariationDto>,
)
@Serializable internal data class PrepareVariationDto(
    val operationId: String, val workPackageId: String, val workPackageVersion: Long, val reference: String,
    val issue: String, val technical: String, val schedule: String, val cost: String, val scope: String,
    val proposedEnd: String? = null, val valueChange: String, val revisesId: String? = null,
)
@Serializable internal data class RecordVariationDto(
    val operationId: String, val evidenceId: String, val clientReference: String, val result: String,
)

@Composable
internal fun ProjectVariationsSection(
    client: PlanningApiClient, project: String, device: String, newOperationId: () -> String, refreshPlan: () -> Unit,
) = key(project, device) {
    var open by remember { mutableStateOf(false) }
    HiltechPanel(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { open = !open }) { Text(hiltechText("أوامر تغيير العقد", "Contract variations")) }
        if (open) VariationRegister(client, project, device, newOperationId, refreshPlan)
    }
}

@Composable
private fun VariationRegister(client: PlanningApiClient, project: String, device: String, newOperation: () -> String, refreshPlan: () -> Unit) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<VariationsPageDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf("") }
    var preparing by remember { mutableStateOf(false) }
    var revising by remember { mutableStateOf<ProjectVariationDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(suspend () -> ProjectVariationDto)?>(null) }
    val locked = busy || pending != null
    LaunchedEffect(revision) {
        try {
            page = client.variations(project, device).also { check(it.projectId == project) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
    }
    fun submit(action: suspend () -> ProjectVariationDto) {
        pending = action
        busy = true
        error = false
        scope.launch {
            try {
                val saved = action()
                selected = saved.id
                preparing = false
                revising = null
                pending = null
                revision++
                if (saved.state == "ISSUED") refreshPlan()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    val register = page
    HiltechRecordPicker(
        hiltechText("أوامر التغيير المسجلة", "Recorded variations"), selected,
        register?.rows.orEmpty().map { HiltechRecordChoice(it.id, it.reference, variationState(it.state)) },
        { selected = it }, allowKnownReference = false, enabled = !locked,
    )
    if (error) {
        Text(hiltechText("تعذر إكمال أمر التغيير.", "Could not complete the variation."))
        OutlinedButton(enabled = !busy, onClick = { pending?.let(::submit) ?: run { error = false; revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        if (pending != null) OutlinedButton(enabled = !busy, onClick = { pending = null; error = false; revision++ }) {
            Text(hiltechText("تحديث المصدر", "Reload source"))
        }
    }
    if (register == null) return
    register.rows.singleOrNull { it.id == selected }?.let { row ->
        key(row.id) {
            VariationTerms(row)
            if (register.canPrepare && row.state in setOf("REFUSED", "REJECTED", "STALE"))
                OutlinedButton(enabled = !locked, onClick = { revising = row; preparing = true }) {
                    Text(hiltechText("إعداد مراجعة جديدة", "Prepare revised variation"))
                }
            if (row.canRecordClientDecision) VariationDecisionForm(register.evidence, locked) { evidence, reference, result ->
                val input = RecordVariationDto(newOperation(), evidence, reference, result)
                submit { client.recordVariation(project, row.id, input, device).also { check(it.id == row.id) } }
            }
        }
    }
    if (register.canPrepare) OutlinedButton(enabled = !locked, onClick = { revising = null; preparing = !preparing }) {
        Text(if (preparing) hiltechText("إغلاق النموذج", "Close form") else hiltechText("إعداد أمر تغيير", "Prepare variation"))
    }
    if (preparing && register.canPrepare) key(revising?.id) {
        VariationPrepareForm(register, revising, locked, newOperation) { input ->
            submit { client.prepareVariation(project, input, device).also { check(it.workPackageId == input.workPackageId) } }
        }
    } else if (!register.canPrepare) Text(hiltechText("يلزم عقد موقع وحزمة عمل ومراجع مستقل.", "A signed contract, work package and independent reviewer are required."))
}

@Composable
private fun VariationPrepareForm(
    page: VariationsPageDto, prior: ProjectVariationDto?, locked: Boolean, newOperation: () -> String,
    submit: (PrepareVariationDto) -> Unit,
) {
    var workPackage by remember { mutableStateOf(prior?.workPackageId.orEmpty()) }
    var reference by remember { mutableStateOf(prior?.reference.orEmpty()) }
    var issue by remember { mutableStateOf(prior?.issues.orEmpty()) }
    var technical by remember { mutableStateOf(prior?.technical.orEmpty()) }
    var schedule by remember { mutableStateOf(prior?.schedule.orEmpty()) }
    var cost by remember { mutableStateOf(prior?.cost.orEmpty()) }
    var scope by remember { mutableStateOf(prior?.updatedScope.orEmpty()) }
    var end by remember { mutableStateOf(prior?.proposedEnd.orEmpty()) }
    var amount by remember { mutableStateOf(prior?.valueChange.orEmpty()) }
    HiltechRecordPicker(hiltechText("حزمة العمل", "Work package"), workPackage,
        page.packages.map { HiltechRecordChoice(it.id, it.title, it.plannedEnd.orEmpty()) },
        { workPackage = it }, allowKnownReference = false, enabled = !locked && prior == null)
    VariationField(hiltechText("مرجع أمر التغيير", "Variation reference"), reference, { reference = it }, 96, !locked && prior == null)
    VariationField(hiltechText("سبب التغيير", "Reason for variation"), issue, { issue = it }, 4000, !locked)
    VariationField(hiltechText("التقييم الفني", "Technical assessment"), technical, { technical = it }, 4000, !locked)
    VariationField(hiltechText("أثر الجدول", "Schedule impact"), schedule, { schedule = it }, 4000, !locked)
    VariationField(hiltechText("أثر التكلفة", "Cost assessment"), cost, { cost = it }, 4000, !locked)
    VariationField(hiltechText("نطاق الحزمة بعد التغيير", "Revised package scope"), scope, { scope = it }, 8000, !locked)
    HiltechDateField(hiltechText("نهاية الحزمة الجديدة", "Revised package end"), end, { end = it }, enabled = !locked)
    val moneyLabel = hiltechText("تغيّر قيمة العقد", "Contract value change")
    VariationField("$moneyLabel · ${page.currency.orEmpty()}", amount, { amount = it }, 22, !locked)
    val work = page.packages.singleOrNull { it.id == workPackage }
    val valid = work != null && listOf(reference, issue, technical, schedule, cost, scope).all(String::isNotBlank) &&
        Regex("""[+-]?\d{1,16}(\.\d{1,4})?""").matches(amount.trim())
    OutlinedButton(enabled = valid && !locked, onClick = {
        if (work != null) submit(PrepareVariationDto(newOperation(), work.id, work.version, reference.trim(), issue.trim(),
            technical.trim(), schedule.trim(), cost.trim(), scope.trim(), end.takeIf(String::isNotBlank), amount.trim(), prior?.id))
    }) { Text(hiltechText("إرسال أمر التغيير للاعتماد", "Submit variation for approval")) }
}

@Composable
private fun VariationDecisionForm(evidence: List<VariationEvidenceDto>, locked: Boolean, submit: (String, String, String) -> Unit) {
    var proof by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var outcome by remember { mutableStateOf("") }
    if (evidence.isEmpty()) {
        Text(hiltechText("أضف مستند رد العميل من مستندات التسليم.", "Add the client's decision in delivery documents."))
        return
    }
    HiltechRecordPicker(hiltechText("مستند رد العميل", "Client decision evidence"), proof,
        evidence.map { HiltechRecordChoice(it.id, it.title) }, { proof = it }, allowKnownReference = false, enabled = !locked)
    VariationField(hiltechText("مرجع رد العميل", "Client decision reference"), reference, { reference = it }, 180, !locked)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("ISSUED", "REFUSED").forEach { value ->
            FilterChip(outcome == value, { outcome = value }, enabled = !locked, label = { Text(variationState(value)) })
        }
    }
    OutlinedButton(enabled = !locked && proof.isNotBlank() && reference.isNotBlank() && outcome.isNotBlank(),
        onClick = { submit(proof, reference.trim(), outcome) }) {
        Text(hiltechText("تسجيل رد العميل", "Record client decision"))
    }
}

@Composable private fun VariationField(label: String, value: String, change: (String) -> Unit, max: Int, enabled: Boolean) {
    OutlinedTextField(value, { change(it.take(max)) }, enabled = enabled, modifier = Modifier.fillMaxWidth(), label = { Text(label) })
}

@Composable private fun VariationTerms(row: ProjectVariationDto) {
    Text(row.reference, style = MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("حزمة العمل", "Work package"), row.workPackageTitle)
    HiltechKeyValue(hiltechText("الحالة", "State"), variationState(row.state))
    HiltechKeyValue(hiltechText("سبب التغيير", "Reason for variation"), row.issues)
    HiltechKeyValue(hiltechText("التقييم الفني", "Technical assessment"), row.technical)
    HiltechKeyValue(hiltechText("أثر الجدول", "Schedule impact"), row.schedule)
    HiltechKeyValue(hiltechText("أثر التكلفة", "Cost assessment"), row.cost)
    row.priorScope?.let { HiltechKeyValue(hiltechText("النطاق السابق", "Previous scope"), it) }
    HiltechKeyValue(hiltechText("النطاق المقترح", "Revised scope"), row.updatedScope)
    row.priorEnd?.let { HiltechKeyValue(hiltechText("النهاية السابقة", "Previous end date"), it) }
    row.proposedEnd?.let { HiltechKeyValue(hiltechText("النهاية بعد التغيير", "Revised end date"), it) }
    HiltechKeyValue(hiltechText("تغيّر قيمة العقد", "Contract value change"), "${row.valueChange} ${row.currency}")
    row.clientReference?.let { HiltechKeyValue(hiltechText("مرجع رد العميل", "Client decision reference"), it) }
}

@Composable private fun variationState(value: String) = when (value) {
    "APPROVED" -> hiltechText("معتمد داخليًا", "Internally approved")
    "PENDING" -> hiltechText("بانتظار الاعتماد", "Awaiting approval")
    "ISSUED" -> hiltechText("موافقة العميل وإصدار الأمر", "Client accepted and issued")
    "REFUSED" -> hiltechText("رفض العميل", "Client refused")
    "REJECTED" -> hiltechText("رفض داخلي", "Internally rejected")
    "STALE" -> hiltechText("تغيّر نطاق المصدر", "Scope source changed")
    else -> hiltechText("غير متاح", "Unavailable")
}

@Composable
internal fun ProjectVariationReview(
    client: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<ProjectVariationDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row = client.variationReview(approval.approvalRequestId, device).also { check(it.id == approval.subjectId) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { row = null; error = true }
    }
    fun send(input: ApprovalDecisionRequestDto) {
        busy = true
        error = false
        pending = input
        scope.launch {
            try {
                val receipt = client.decide(approval.approvalRequestId, input, device)
                check(receipt.approvalRequestId == approval.approvalRequestId)
                pending = null
                recorded(receipt.state)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    row?.let {
        VariationTerms(it)
        VariationField(hiltechText("سبب القرار", "Decision reason"), reason, { reason = it }, 500, !busy && pending == null)
        if (pending == null) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { action ->
                OutlinedButton(enabled = !busy && reason.isNotBlank(), onClick = {
                    send(ApprovalDecisionRequestDto(newOperation(), action, reason.trim()))
                }) { Text(if (action == "APPROVE") hiltechText("اعتماد داخلي", "Approve internally") else hiltechText("رفض", "Reject")) }
            }
        }
    }
    if (error) {
        Text(hiltechText("تعذر إكمال المراجعة.", "Could not complete the review."))
        OutlinedButton(enabled = !busy, onClick = { pending?.let(::send) ?: run { error = false; revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        if (pending != null) OutlinedButton(enabled = !busy, onClick = reauthenticate) {
            Text(hiltechText("تجديد التحقق", "Reauthenticate"))
        }
    }
}
