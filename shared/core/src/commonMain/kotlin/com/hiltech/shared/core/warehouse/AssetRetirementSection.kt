package com.hiltech.shared.core.warehouse

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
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
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val ASSET_RETIREMENT_REVIEW = "ASSET_RETIREMENT_REQUEST"

@Serializable internal data class AssetRetirementDto(
    val id: String, val assetId: String, val assetCode: String, val locationCode: String, val condition: String,
    val disposition: String, val assessment: String, val state: String, val reference: String? = null, val notes: String? = null,
    val financeSaleJournalId: String? = null, val canRecord: Boolean, val canCancel: Boolean,
)
@Serializable internal data class AssetRetirementPageDto(
    val assetId: String, val canPrepare: Boolean, val assetVersion: Long, val custodyMovementId: String? = null,
    val actions: List<String>, val history: List<AssetRetirementDto>,
)
@Serializable internal data class PrepareRetirementDto(
    val operationId: String, val assetVersion: Long, val custodyMovementId: String, val condition: String,
    val disposition: String, val assessment: String,
)
@Serializable internal data class FinalizeRetirementDto(
    val operationId: String, val result: String, val reference: String, val notes: String, val saleInvoiceNumber: String? = null,
)

@Composable
internal fun AssetRetirementSection(
    client: WarehouseApiClient, asset: String, device: String, operationId: (List<Any?>) -> String, refreshAsset: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }) {
        Text(hiltechText("استبعاد الأصل", "Asset retirement"))
    }
    if (open) RetirementRegister(client, asset, device, operationId, refreshAsset)
}

@Composable
private fun RetirementRegister(
    client: WarehouseApiClient, asset: String, device: String, operationId: (List<Any?>) -> String, refreshAsset: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<AssetRetirementPageDto?>(null) }
    var selection by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    var unavailable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(suspend () -> AssetRetirementDto)?>(null) }
    val locked = busy || pending != null
    LaunchedEffect(revision) {
        try {
            page = client.retirement(asset, device).also { check(it.assetId == asset) }
            if (selection.isEmpty()) selection = page?.history?.firstOrNull()?.id.orEmpty()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { page = null; unavailable = true }
    }
    fun submit(action: suspend () -> AssetRetirementDto) {
        busy = true
        unavailable = false
        pending = action
        scope.launch {
            try {
                selection = action().also { check(it.assetId == asset) }.id
                pending = null
                revision++
                refreshAsset()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { unavailable = true }
            finally { busy = false }
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        if (unavailable) {
            Text(hiltechText("تعذر تحميل أو تسجيل استبعاد الأصل.", "Could not load or record asset retirement."))
            OutlinedButton(enabled = !busy, onClick = { pending?.let(::submit) ?: run { unavailable = false; revision++ } }) {
                Text(hiltechText("إعادة المحاولة", "Retry"))
            }
            if (pending != null) OutlinedButton(enabled = !busy, onClick = { pending = null; unavailable = false; revision++ }) {
                Text(hiltechText("تحديث المصدر", "Reload source"))
            }
        }
        page?.let { snapshot ->
            if (snapshot.history.isNotEmpty()) HiltechRecordPicker(hiltechText("سجل الاستبعاد", "Retirement history"), selection,
                snapshot.history.map { HiltechRecordChoice(it.id, retirementLabel(it.disposition), retirementLabel(it.state)) },
                { selection = it }, allowKnownReference = false, enabled = !locked)
            snapshot.history.singleOrNull { it.id == selection }?.let { row ->
                key(row.id, row.state) {
                    RetirementTerms(row)
                    if (row.canRecord || row.canCancel) RetirementOutcomeForm(row, locked) { result, ref, notes, sale ->
                        val id = operationId(listOf(asset, row.id, result, ref, notes, sale))
                        val input = FinalizeRetirementDto(id, result, ref, notes, sale)
                        submit { client.recordRetirement(asset, row.id, input, device).also { check(it.id == row.id) } }
                    }
                }
            }
            val custody = snapshot.custodyMovementId
            if (snapshot.canPrepare && custody != null) key(snapshot.assetVersion) {
                RetirementAssessment(snapshot.actions, locked) { condition, disposition, notes ->
                    val id = operationId(listOf(asset, snapshot.assetVersion, custody, condition, disposition, notes))
                    val input = PrepareRetirementDto(id, snapshot.assetVersion, custody, condition, disposition, notes)
                    submit { client.prepareRetirement(asset, input, device) }
                }
            } else if (snapshot.history.isEmpty()) {
                Text(hiltechText("يبدأ الطلب بعد رد الأصل للمخزن وتعيين مراجع مستقل.", "Request retirement after warehouse return and reviewer assignment."))
            }
        }
    }
}

@Composable
private fun RetirementAssessment(actions: List<String>, locked: Boolean, submit: (String, String, String) -> Unit) {
    var condition by remember { mutableStateOf("") }
    var disposition by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    HiltechRecordPicker(hiltechText("حالة الأصل بالفحص", "Inspected condition"), condition,
        listOf("GOOD", "FAIR", "DAMAGED", "UNFIT").map { HiltechRecordChoice(it, retirementLabel(it)) },
        { condition = it }, allowKnownReference = false, enabled = !locked)
    HiltechRecordPicker(hiltechText("طريقة الاستبعاد", "Disposition"), disposition, actions.map { HiltechRecordChoice(it, retirementLabel(it)) },
        { disposition = it }, allowKnownReference = false, enabled = !locked)
    RetirementField(hiltechText("سبب الاستبعاد وتقييم الحالة", "Condition and reason for retirement"), notes, { notes = it }, 4000, !locked)
    OutlinedButton(enabled = !locked && condition.isNotBlank() && disposition.isNotBlank() && notes.isNotBlank(),
        onClick = { submit(condition, disposition, notes.trim()) }) {
        Text(hiltechText("طلب اعتماد الاستبعاد", "Request retirement approval"))
    }
}

@Composable
private fun RetirementOutcomeForm(row: AssetRetirementDto, locked: Boolean, submit: (String, String, String, String?) -> Unit) {
    var action by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var sale by remember { mutableStateOf("") }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (row.canRecord) OutlinedButton(enabled = !locked, onClick = { action = "RETIRED" }) {
            Text(hiltechText("تسجيل التنفيذ الفعلي", "Record completed disposition"))
        }
        if (row.canCancel) OutlinedButton(enabled = !locked, onClick = { action = "CANCELLED" }) {
            Text(hiltechText("إلغاء الطلب", "Cancel request"))
        }
    }
    if (action.isEmpty()) return
    val saleRequired = action == "RETIRED" && row.disposition == "SALE"
    RetirementField(hiltechText("مرجع المستند الفعلي", "Supporting document reference"), reference, { reference = it }, 180, !locked)
    RetirementField(hiltechText("تفاصيل القرار", "Decision details"), notes, { notes = it }, 2000, !locked)
    if (saleRequired) RetirementField(hiltechText("رقم فاتورة بيع الأصل المرحلة", "Posted asset sale invoice number"), sale, { sale = it }, 100, !locked)
    OutlinedButton(enabled = !locked && reference.isNotBlank() && notes.isNotBlank() && (!saleRequired || sale.isNotBlank()),
        onClick = { submit(action, reference.trim(), notes.trim(), sale.trim().takeIf { saleRequired }) }) {
        Text(hiltechText("حفظ النتيجة", "Record outcome"))
    }
}

@Composable private fun RetirementField(label: String, value: String, change: (String) -> Unit, max: Int, enabled: Boolean) {
    OutlinedTextField(value, { change(it.take(max)) }, enabled = enabled, modifier = Modifier.fillMaxWidth(), label = { Text(label) })
}

@Composable private fun RetirementTerms(row: AssetRetirementDto) {
    Text(row.assetCode, style = MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("موقع العهدة الأخير", "Last custody location"), row.locationCode)
    HiltechKeyValue(hiltechText("حالة الأصل", "Inspected condition"), retirementLabel(row.condition))
    HiltechKeyValue(hiltechText("طريقة الاستبعاد", "Disposition"), retirementLabel(row.disposition))
    HiltechKeyValue(hiltechText("التقييم", "Assessment"), row.assessment)
    HiltechKeyValue(hiltechText("الحالة", "State"), retirementLabel(row.state))
    row.reference?.let { HiltechKeyValue(hiltechText("مرجع المستند", "Document reference"), it) }
    row.notes?.let { Text(it) }
    if (row.financeSaleJournalId != null) Text(hiltechText("مرتبط بقيد بيع مرحّل", "Linked to posted sale"))
}

@Composable private fun retirementLabel(value: String) = when (value) {
    "GOOD" -> hiltechText("جيد", "Good")
    "FAIR" -> hiltechText("مقبول", "Fair")
    "DAMAGED" -> hiltechText("تالف", "Damaged")
    "UNFIT" -> hiltechText("غير صالح", "Unfit")
    "SCRAP" -> hiltechText("تخريد", "Scrap")
    "SALE" -> hiltechText("بيع", "Sale")
    "TRANSFER_OUT" -> hiltechText("نقل ملكية للخارج", "Transfer out")
    "WRITE_OFF" -> hiltechText("شطب الأصل", "Write-off")
    "PENDING" -> hiltechText("قيد المراجعة", "Awaiting review")
    "APPROVED" -> hiltechText("تم الاعتماد", "Approved")
    "REJECTED" -> hiltechText("مرفوض", "Rejected")
    "RETIRED" -> hiltechText("مستبعد", "Retired")
    "CANCELLED" -> hiltechText("ملغى", "Cancelled")
    else -> hiltechText("غير متاح", "Unavailable")
}

@Composable
internal fun AssetRetirementReview(
    client: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<AssetRetirementDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row = client.retirementReview(approval.approvalRequestId, device).also { check(it.id == approval.subjectId) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { row = null; error = true }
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
    row?.let {
        RetirementTerms(it)
        RetirementField(hiltechText("سبب القرار", "Decision reason"), reason, { reason = it }, 500, !busy && pending == null)
        if (pending == null) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { action ->
                OutlinedButton(enabled = !busy && reason.isNotBlank(), onClick = {
                    decide(ApprovalDecisionRequestDto(newOperation(), action, reason.trim()))
                }) { Text(if (action == "APPROVE") hiltechText("اعتماد الاستبعاد", "Approve disposition") else hiltechText("رفض", "Reject")) }
            }
        }
    }
    if (error) {
        Text(hiltechText("تعذر إكمال المراجعة.", "Could not complete the review."))
        OutlinedButton(enabled = !busy, onClick = { pending?.let(::decide) ?: run { error = false; revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        if (pending != null) OutlinedButton(enabled = !busy, onClick = reauthenticate) { Text(hiltechText("تجديد التحقق", "Reauthenticate")) }
    }
}
