package com.hiltech.shared.core.service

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
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.design.ProtectedDocumentPageViewer
import com.hiltech.shared.core.design.HiltechDateField
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.io.encoding.Base64
import kotlinx.serialization.Serializable

internal const val PREVENTIVE_REVIEW = "SERVICE_PREVENTIVE_SCHEDULE"
internal const val PREVENTIVE_CANCELLATION_REVIEW = "SERVICE_PREVENTIVE_CANCELLATION"

@Serializable internal data class PreventiveSiteDto(val id: String, val name: String)
@Serializable internal data class PreventiveDueDto(
    val date: String, val due: String, val status: String, val fieldVisitId: String? = null, val fieldDate: String? = null,
    val workTitle: String? = null, val reason: String? = null,
)
@Serializable internal data class PreventiveScheduleDto(
    val id: String, val siteId: String, val siteName: String, val termsReference: String, val zone: String,
    val firstDue: String, val lastDue: String, val minute: Int, val cadence: String, val every: Int,
    val state: String, val plannedCount: Int, val due: List<PreventiveDueDto>,
    val cancellation: PreventiveCancellationDto? = null,
)
@Serializable internal data class PreventiveCancellationDto(
    val id: String, val effectiveDate: String, val evidenceId: String, val evidenceSha256: String, val evidenceTitle: String,
    val reason: String, val state: String, val recorded: Boolean,
)
@Serializable internal data class PreventiveProjectDto(
    val canPrepare: Boolean, val sites: List<PreventiveSiteDto>, val schedules: List<PreventiveScheduleDto>,
    val cancellationProofs: List<PreventiveSiteDto> = emptyList(),
)
@Serializable internal data class PreventivePrepareDto(
    val operationId: String, val siteId: String, val termsReference: String, val zone: String,
    val firstDue: String, val lastDue: String, val minute: Int, val cadence: String, val every: Int,
)
@Serializable internal data class PreventiveActivateDto(val operationId: String)
@Serializable internal data class PreventiveCancellationInput(
    val operationId: String, val effectiveDate: String, val evidenceId: String, val reason: String,
)
@Serializable internal data class PreventiveAttachDto(
    val operationId: String, val workOrderId: String, val workVersion: Long, val fieldDate: String? = null, val reason: String? = null,
)

@Composable
internal fun PreventiveScheduleWorkspace(
    client: SupportTimeApiClient, maintenance: MaintenanceApiClient?, project: String, device: String, newOperation: () -> String,
) = key(project, device) {
    val scope = rememberCoroutineScope()
    var change by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<PreventiveProjectDto?>(null) }
    var activeId by remember { mutableStateOf<String?>(null) }
    var record by remember { mutableStateOf<PreventiveScheduleDto?>(null) }
    var choices by remember { mutableStateOf<List<MaintenanceWorkChoiceDto>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf(false) }
    var detailError by remember { mutableStateOf(false) }
    var commandError by remember { mutableStateOf(false) }
    var uncertain by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf<(suspend () -> PreventiveScheduleDto)?>(null) }
    val locked = busy || retry != null
    LaunchedEffect(project, device, change) {
        try {
            page = client.preventiveSchedules(project, device)
            loadError = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { loadError = true }
    }
    LaunchedEffect(activeId, change) {
        record = null
        choices = emptyList()
        detailError = false
        val id = activeId ?: return@LaunchedEffect
        try {
            record = client.preventiveSchedule(project, id, device).also { check(it.id == id) }
            if (maintenance != null && record?.state in setOf("ACTIVE", "CANCELLATION_SCHEDULED")) {
                choices = maintenance.workChoices(project, device)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { detailError = true }
    }
    fun submit(command: suspend () -> PreventiveScheduleDto) {
        if (busy) return
        val previousUncertain = uncertain
        retry = command
        busy = true
        commandError = false
        scope.launch {
            try {
                val saved = command()
                activeId = saved.id
                retry = null
                uncertain = false
                change++
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val disposition = serviceDeliveryFailure(previousUncertain, failure)
                uncertain = disposition.unknown
                if (disposition.rejected) retry = null
                if ((failure as? HiltechApiException)?.httpStatus in setOf(401, 403, 404)) {
                    record = null
                    choices = emptyList()
                }
                commandError = true
            }
            finally { busy = false }
        }
    }

    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("الصيانة الوقائية التعاقدية", "Contractual preventive maintenance"), style = MaterialTheme.typography.titleMedium)
        HiltechRecordPicker(
            label = hiltechText("جدول الموقع", "Site schedule"), value = activeId.orEmpty(),
            choices = page?.schedules.orEmpty().map { HiltechRecordChoice(it.id, it.siteName, it.termsReference) },
            onChange = { activeId = it.takeIf(String::isNotBlank) }, allowKnownReference = false, enabled = !locked,
        )
        val pendingCommand = retry
        if (commandError) {
            Text(if (uncertain) hiltechText("تعذر تأكيد الحفظ. أعد محاولة الطلب نفسه.", "Save status is unknown. Retry the same request.")
                else hiltechText("تعذر حفظ الطلب.", "The request could not be saved."))
            if (pendingCommand != null) OutlinedButton(enabled = !busy, onClick = { submit(pendingCommand) }) {
                Text(hiltechText("إعادة محاولة الطلب", "Retry request"))
            }
        }
        if (loadError || detailError || commandError) {
            if (loadError || detailError) Text(hiltechText("تعذر تحديث بيانات الجدول.", "The schedule could not be refreshed."))
            OutlinedButton(enabled = !busy, onClick = { change++ }) {
                Text(hiltechText("تحديث المصدر", "Reload source"))
            }
        }
        record?.let { selected ->
            PreventiveTerms(selected)
            selected.cancellation?.let { cancellation ->
                PreventiveCancellationDetails(cancellation)
                if (!cancellation.recorded && cancellation.state == "APPROVED") OutlinedButton(enabled = !locked, onClick = {
                    val input = PreventiveActivateDto(newOperation())
                    submit { client.applyPreventiveCancellation(project, selected.id, cancellation.id, input, device)
                        .also { check(it.id == selected.id && it.cancellation?.id == cancellation.id && it.cancellation?.recorded == true) } }
                }) { Text(hiltechText("تسجيل الإيقاف المعتمد", "Record approved cancellation")) }
            }
            val proofs = page?.cancellationProofs.orEmpty()
            if (selected.state == "ACTIVE" && proofs.isNotEmpty() && selected.cancellation?.state !in setOf("PENDING", "APPROVED")) {
                key(selected.id) {
                    PreventiveCancellationForm(proofs, locked) { date, evidence, reason ->
                        val input = PreventiveCancellationInput(newOperation(), date, evidence, reason)
                        submit { client.requestPreventiveCancellation(project, selected.id, input, device).also {
                            check(it.id == selected.id && it.cancellation?.effectiveDate == date)
                        } }
                    }
                }
            }
            if (selected.state == "APPROVED") OutlinedButton(enabled = !locked, onClick = {
                val input = PreventiveActivateDto(newOperation())
                submit { client.activatePreventive(project, selected.id, input, device).also { check(it.id == selected.id) } }
            }) { Text(hiltechText("تفعيل مواعيد العقد", "Activate contractual dates")) }
            if (selected.plannedCount > 0) key(selected.id) {
                PreventiveOccurrences(selected, choices.filter { it.siteId == selected.siteId }, locked) { due, choice, fieldDate, reason ->
                    val input = PreventiveAttachDto(newOperation(), choice.workOrderId, choice.version, fieldDate, reason)
                    submit { client.attachPreventive(project, selected.id, due.date, input, device).also { check(it.id == selected.id) } }
                }
            }
        }
        if (page?.canPrepare == true) key(project) {
            PreventivePrepareForm(page?.sites.orEmpty(), locked) { site, reference, zone, first, last, minute, cadence, every ->
                val input = PreventivePrepareDto(newOperation(), site, reference, zone, first, last, minute, cadence, every)
                submit { client.preparePreventive(project, input, device).also { check(it.siteId == site) } }
            }
        } else if (page != null) Text(hiltechText("الجدولة تحتاج موقعًا نشطًا وعقدًا موقعًا ومراجعًا معيّنًا.", "Scheduling requires an active site, signed contract and assigned reviewer."))
    }
}

@Composable
private fun PreventiveCancellationForm(
    proofs: List<PreventiveSiteDto>, locked: Boolean, submit: (String, String, String) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    var date by remember { mutableStateOf("") }
    var proof by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    OutlinedButton(enabled = !locked, onClick = { editing = !editing }) {
        Text(if (editing) hiltechText("إغلاق طلب الإيقاف", "Close cancellation form")
        else hiltechText("طلب إيقاف الجدول", "Request schedule cancellation"))
    }
    if (!editing) return
    HiltechDateField(hiltechText("تاريخ سريان الإيقاف", "Cancellation effective date"), date, { date = it }, enabled = !locked, optional = false)
    HiltechRecordPicker(hiltechText("مستند الإيقاف", "Cancellation evidence"), proof,
        proofs.map { HiltechRecordChoice(it.id, it.name) }, { proof = it }, allowKnownReference = false, enabled = !locked)
    OutlinedTextField(reason, { reason = it.take(500) }, enabled = !locked, modifier = Modifier.fillMaxWidth(),
        label = { Text(hiltechText("سبب الإيقاف", "Cancellation reason")) })
    OutlinedButton(enabled = !locked && date.isNotBlank() && proofs.any { it.id == proof } && reason.isNotBlank(),
        onClick = { submit(date, proof, reason.trim()) }) {
        Text(hiltechText("إرسال الإيقاف للمراجعة", "Submit cancellation for review"))
    }
}

@Composable
private fun PreventiveCancellationDetails(change: PreventiveCancellationDto) {
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("إيقاف الجدول", "Schedule cancellation"), style = MaterialTheme.typography.titleSmall)
        HiltechKeyValue(hiltechText("تاريخ السريان", "Effective date"), change.effectiveDate)
        if (change.evidenceTitle.isNotBlank()) HiltechKeyValue(hiltechText("المستند", "Evidence"), change.evidenceTitle)
        Text(change.reason)
        if (!change.recorded) HiltechKeyValue(hiltechText("حالة المراجعة", "Review status"), preventiveState(change.state))
    }
}

@Composable
private fun PreventivePrepareForm(
    sites: List<PreventiveSiteDto>, locked: Boolean,
    submit: (String, String, String, String, String, Int, String, Int) -> Unit,
) {
    var show by remember { mutableStateOf(false) }
    var site by remember { mutableStateOf<String?>(null) }
    var reference by remember { mutableStateOf("") }
    var zone by remember { mutableStateOf("") }
    var first by remember { mutableStateOf("") }
    var last by remember { mutableStateOf("") }
    var time by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("1") }
    var cadence by remember { mutableStateOf("WEEK") }
    OutlinedButton(enabled = !locked, onClick = { show = !show }) {
        Text(if (show) hiltechText("إغلاق النموذج", "Close form") else hiltechText("إعداد جدول جديد", "Prepare schedule"))
    }
    if (!show) return
    HiltechRecordPicker(
        label = hiltechText("الموقع المتعاقد عليه", "Contract site"), value = site.orEmpty(),
        choices = sites.map { HiltechRecordChoice(it.id, it.name) }, onChange = { site = it.takeIf(String::isNotBlank) }, allowKnownReference = false, enabled = !locked,
    )
    OutlinedTextField(reference, { reference = it.take(180) }, enabled = !locked,
        label = { Text(hiltechText("مرجع بند الصيانة في العقد", "Contract maintenance clause")) })
    OutlinedTextField(zone, { zone = it.take(96) }, enabled = !locked,
        label = { Text(hiltechText("المنطقة الزمنية للعقد", "Contract time zone")) },
        placeholder = { Text("Africa/Cairo") })
    HiltechDateField(hiltechText("أول استحقاق", "First due date"), first, { first = it }, enabled = !locked, optional = false)
    HiltechDateField(hiltechText("نهاية الجدول", "Schedule end"), last, { last = it }, enabled = !locked, optional = false)
    OutlinedTextField(time, { time = it.take(5) }, enabled = !locked,
        label = { Text(hiltechText("وقت الاستحقاق المحلي (HH:MM)", "Local due time (HH:MM)")) })
    OutlinedTextField(repeat, { repeat = it.filter(Char::isDigit).take(2) }, enabled = !locked,
        label = { Text(hiltechText("يتكرر كل", "Repeat every")) })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("WEEK", "MONTH").forEach { item ->
            FilterChip(selected = cadence == item, onClick = { cadence = item }, enabled = !locked, label = { Text(preventiveCadence(item)) })
        }
    }
    val selected = site
    val minute = preventiveTime(time)
    val count = repeat.toIntOrNull()?.takeIf { it in 1..12 }
    if (selected != null && minute != null && count != null) {
        OutlinedButton(enabled = !locked && reference.isNotBlank() && zone.isNotBlank() && first.isNotBlank() && last >= first, onClick = {
            submit(selected, reference.trim(), zone.trim(), first, last, minute, cadence, count)
        }) { Text(hiltechText("إرسال للاعتماد", "Submit for approval")) }
    }
}

@Composable
private fun PreventiveOccurrences(
    selected: PreventiveScheduleDto, choices: List<MaintenanceWorkChoiceDto>, locked: Boolean,
    submit: (PreventiveDueDto, MaintenanceWorkChoiceDto, String?, String?) -> Unit,
) {
    var dueDate by remember { mutableStateOf<String?>(null) }
    val due = selected.due.singleOrNull { it.date == dueDate }
    HiltechRecordPicker(
        label = hiltechText("المواعيد المتعاقد عليها", "Contractual dates"), value = dueDate.orEmpty(), enabled = !locked,
        choices = selected.due.map { HiltechRecordChoice(it.date, it.date, preventiveState(it.status)) },
        onChange = { dueDate = it.takeIf(String::isNotBlank) }, allowKnownReference = false,
    )
    if (due == null) return
    HiltechKeyValue(hiltechText("موعد العقد", "Contractual due"), due.due)
    HiltechKeyValue(hiltechText("الحالة", "State"), preventiveState(due.status))
    due.fieldDate?.let { HiltechKeyValue(hiltechText("موعد الزيارة", "Field visit"), it) }
    due.workTitle?.let { Text(it) }
    due.reason?.let { Text(it) }
    if (due.fieldVisitId != null || due.status == "CANCELLED" || selected.state == "CANCELLED") return
    key(due.date) {
        var work by remember { mutableStateOf<String?>(null) }
        var changed by remember { mutableStateOf(due.status == "UNASSIGNED_OVERDUE") }
        var day by remember { mutableStateOf("") }
        var time by remember { mutableStateOf("") }
        var reason by remember { mutableStateOf("") }
        HiltechRecordPicker(
            label = hiltechText("أمر عمل الموقع", "Site work order"), value = work.orEmpty(), enabled = !locked,
            choices = choices.map { HiltechRecordChoice(it.workOrderId, it.title) }, onChange = { work = it.takeIf(String::isNotBlank) }, allowKnownReference = false,
        )
        FilterChip(selected = changed, enabled = !locked && due.status != "UNASSIGNED_OVERDUE", onClick = { changed = !changed },
            label = { Text(hiltechText("تاريخ زيارة مختلف", "Different field date")) })
        if (changed) {
            HiltechDateField(hiltechText("يوم الزيارة (UTC)", "Field date (UTC)"), day, { day = it }, enabled = !locked, optional = false)
            OutlinedTextField(time, { time = it.take(5) }, enabled = !locked,
                label = { Text(hiltechText("وقت الزيارة UTC (HH:MM)", "Field time UTC (HH:MM)")) })
            OutlinedTextField(reason, { reason = it.take(500) }, enabled = !locked,
                label = { Text(hiltechText("سبب تغيير موعد الزيارة", "Field date change reason")) })
        }
        val source = choices.singleOrNull { it.workOrderId == work }
        val override = if (changed && day.isNotBlank() && preventiveTime(time) != null) "${day}T$time:00Z" else null
        if (source != null) OutlinedButton(enabled = !locked && (!changed || (override != null && reason.isNotBlank())), onClick = {
            submit(due, source, override, reason.trim().takeIf { changed })
        }) { Text(hiltechText("ربط زيارة بأمر العمل", "Link visit to work order")) }
    }
}

@Composable private fun PreventiveTerms(schedule: PreventiveScheduleDto) {
    HiltechKeyValue(hiltechText("الموقع", "Site"), schedule.siteName)
    HiltechKeyValue(hiltechText("مرجع البند", "Clause reference"), schedule.termsReference)
    HiltechKeyValue(hiltechText("مدة الجدول", "Schedule term"), "${schedule.firstDue} – ${schedule.lastDue}")
    val time = "${(schedule.minute / 60).toString().padStart(2, '0')}:${(schedule.minute % 60).toString().padStart(2, '0')}"
    HiltechKeyValue(hiltechText("وقت الاستحقاق", "Due time"), "$time · ${schedule.zone}")
    HiltechKeyValue(hiltechText("التكرار", "Frequency"), "${schedule.every} × ${preventiveCadence(schedule.cadence)}")
    HiltechKeyValue(hiltechText("الحالة", "State"), preventiveState(schedule.state))
    if (schedule.plannedCount > 0) HiltechKeyValue(hiltechText("عدد المواعيد", "Occurrence count"), schedule.plannedCount.toString())
}

private fun preventiveTime(text: String): Int? {
    if (!Regex("""\d{2}:\d{2}""").matches(text)) return null
    val (h, m) = text.split(':').map { it.toIntOrNull() ?: return null }
    return (h * 60 + m).takeIf { h in 0..23 && m in 0..59 }
}

@Composable private fun preventiveCadence(value: String) =
    if (value == "MONTH") hiltechText("شهر", "Month") else hiltechText("أسبوع", "Week")

@Composable private fun preventiveState(value: String) = when (value) {
    "ACTIVE" -> hiltechText("مفعّل", "Active")
    "CANCELLED" -> hiltechText("موقوف", "Cancelled")
    "CANCELLATION_SCHEDULED" -> hiltechText("الإيقاف مجدول", "Cancellation scheduled")
    "LINKED_VISIT_REQUIRES_REVIEW" -> hiltechText("الزيارة المرتبطة تحتاج مراجعة", "Linked visit needs review")
    "APPROVED" -> hiltechText("معتمد", "Approved")
    "PENDING" -> hiltechText("في انتظار المراجعة", "Awaiting review")
    "REJECTED" -> hiltechText("مرفوض", "Rejected")
    "STALE" -> hiltechText("تغيّر المصدر. يلزم طلب جديد.", "The source changed. A new request is required.")
    "UNASSIGNED" -> hiltechText("بانتظار أمر عمل", "Awaiting work order")
    "UNASSIGNED_OVERDUE" -> hiltechText("متأخر وبلا أمر عمل", "Overdue and unassigned")
    "FIELD_VISIT_PLANNED" -> hiltechText("لها زيارة مجدولة", "Field visit planned")
    "FIELD_VISIT_OVERDUE" -> hiltechText("موعد العقد تجاوز الاستحقاق", "Contractual date passed")
    "VISIT_COMPLETED_INTERNAL" -> hiltechText("أغلقت الزيارة داخليًا", "Visit completed internally")
    else -> hiltechText("غير متاح", "Unavailable")
}

@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
@Composable
internal fun PreventiveScheduleReview(
    client: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<PreventiveScheduleDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    var viewingProof by remember { mutableStateOf(false) }
    var proofDisplayed by remember { mutableStateOf(false) }
    var proofIndex by remember { mutableIntStateOf(0) }
    var proofRetry by remember { mutableIntStateOf(0) }
    var proofPage by remember { mutableStateOf<ServiceDeliveryEvidencePageDto?>(null) }
    var proofBytes by remember { mutableStateOf<ByteArray?>(null) }
    var proofError by remember { mutableStateOf(false) }
    val cancellation = source?.cancellation
    LaunchedEffect(viewingProof, proofIndex, proofRetry, cancellation?.id) {
        proofPage = null
        proofBytes = null
        proofError = false
        if (!viewingProof || cancellation == null) return@LaunchedEffect
        try {
            val page = client.preventiveCancellationPage(approval.approvalRequestId, proofIndex, device)
            check(page.proposalId == cancellation.id && page.evidenceId == cancellation.evidenceId &&
                page.originalSha256 == cancellation.evidenceSha256 && page.pageNumber == proofIndex &&
                page.pageCount in 1..500 && proofIndex < page.pageCount && page.imageBase64.length in 1..22_369_624)
            proofBytes = Base64.Default.decode(page.imageBase64).also { check(it.size in 1..16_777_216) }
            proofPage = page
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { proofError = true }
    }
    LaunchedEffect(revision) {
        try {
            source = client.preventiveReview(approval.approvalRequestId, device).also {
                val exactSubject = if (approval.subjectType == PREVENTIVE_CANCELLATION_REVIEW) it.cancellation?.id else it.id
                check(exactSubject == approval.subjectId)
            }
            error = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { source = null; error = true }
    }
    fun decide(input: ApprovalDecisionRequestDto) {
        pending = input
        busy = true
        error = false
        scope.launch {
            try {
                val result = client.decide(approval.approvalRequestId, input, device)
                check(result.approvalRequestId == approval.approvalRequestId)
                pending = null
                recorded(result.state)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    source?.let {
        PreventiveTerms(it)
        if (approval.subjectType == PREVENTIVE_CANCELLATION_REVIEW) it.cancellation?.let { change ->
            PreventiveCancellationDetails(change)
            OutlinedButton(enabled = pending == null && !busy, onClick = {
                proofIndex = 0
                viewingProof = true
            }) { Text(hiltechText("فتح مستند الإيقاف", "Open cancellation evidence")) }
        }
        OutlinedTextField(reason, { reason = it.take(500) }, enabled = pending == null && !busy,
            label = { Text(hiltechText("سبب القرار", "Decision reason")) })
        if (pending == null) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { decision ->
                OutlinedButton(enabled = !busy && reason.isNotBlank() && (decision == "REJECT" ||
                    approval.subjectType != PREVENTIVE_CANCELLATION_REVIEW || proofDisplayed), onClick = {
                    decide(ApprovalDecisionRequestDto(newOperation(), decision, reason.trim()))
                }) { Text(when {
                    decision == "REJECT" -> hiltechText("رفض", "Reject")
                    approval.subjectType == PREVENTIVE_CANCELLATION_REVIEW -> hiltechText("اعتماد إيقاف الجدول", "Approve schedule cancellation")
                    else -> hiltechText("اعتماد الجدول", "Approve schedule")
                }) }
            }
        }
    }
    if (viewingProof && cancellation != null) {
        ProtectedDocumentPageViewer(cancellation.evidenceTitle, proofIndex, proofPage?.pageCount ?: 0, proofBytes,
            loading = proofPage == null && !proofError,
            error = if (proofError) hiltechText("تعذر فتح المستند الأصلي.", "The original evidence could not be opened.") else null,
            onPage = { proofIndex = it }, onRetry = { proofRetry++ },
            onClose = { viewingProof = false; proofPage = null; proofBytes = null },
            onDisplayed = { proofDisplayed = true },
        )
    }
    if (error) {
        Text(hiltechText("تعذر إكمال المراجعة.", "Could not complete the review."))
        OutlinedButton(enabled = !busy, onClick = { pending?.let(::decide) ?: run { revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        if (pending != null) OutlinedButton(enabled = !busy, onClick = reauthenticate) { Text(hiltechText("تجديد التحقق", "Reauthenticate")) }
    }
}
