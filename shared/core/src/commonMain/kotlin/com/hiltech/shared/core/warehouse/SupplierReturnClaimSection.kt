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

internal const val SUPPLIER_RETURN_REVIEW = "PROCUREMENT_SUPPLIER_RETURN"
@Serializable internal data class SupplierReturnCapacityDto(
    val receivingLineId: String, val purchaseOrderId: String, val poCode: String,
    val itemCode: String, val itemName: String, val lineVersion: Long, val unitCode: String,
    val receivedQuantity: String, val remainingQuantity: String,
)
@Serializable internal data class SupplierReturnClaimDto(
    val id: String, val receivingRecordId: String, val receivingLineId: String, val purchaseOrderId: String,
    val poCode: String, val itemCode: String, val itemName: String, val quantity: String, val unitCode: String,
    val reason: String, val requestedResolution: String, val state: String,
    val canDispatch: Boolean = false, val dispatchReference: String? = null, val dispatchMovementId: String? = null,
    val canRecordResponse: Boolean = false, val responseSummary: SupplierReturnResponseSummaryDto? = null,
    val responses: List<SupplierReturnResponseDto> = emptyList(),
    val replacementReceipts: List<SupplierReplacementReceiptDto> = emptyList(),
)
@Serializable internal data class RecordSupplierReturnResponseDto(
    val operationId: String, val kind: String, val quantity: String,
    val documentReference: String, val documentLineReference: String, val notes: String,
)
@Serializable internal data class RecordSupplierReplacementReceiptDto(
    val operationId: String, val responseId: String, val quantity: String, val condition: String,
    val deliveryDocumentReference: String, val deliveryLineReference: String,
)
@Serializable internal data class SupplierReplacementReceiptDto(
    val id: String, val responseId: String, val receivingRecordId: String, val quantity: String,
    val condition: String, val documentReference: String, val documentLineReference: String,
)
@Serializable internal data class SupplierReturnResponseDto(
    val id: String, val kind: String, val quantity: String, val documentReference: String,
    val documentLineReference: String, val notes: String, val recordedAt: String,
    val replacementReceived: String? = null, val replacementRemaining: String? = null,
)
@Serializable internal data class SupplierReturnResponseSummaryDto(
    val replacementQuantity: String, val creditQuantity: String, val refusedQuantity: String, val unansweredQuantity: String,
)
@Serializable internal data class RecordSupplierReturnDispatchDto(val operationId: String, val signedHandoffReference: String)
@Serializable internal data class SupplierReturnPageDto(
    val receivingRecordId: String, val canPrepare: Boolean, val lines: List<SupplierReturnCapacityDto>, val claims: List<SupplierReturnClaimDto>,
)
@Serializable internal data class PrepareSupplierReturnDto(
    val operationId: String, val receivingLineId: String, val lineVersion: Long,
    val quantity: String, val reason: String, val requestedResolution: String,
)

@Composable
internal fun SupplierReturnClaimSection(client: WarehouseApiClient, record: String, device: String, operation: (List<Any?>) -> String) {
    var expanded by remember(record) { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }) { Text(hiltechText("مطالبات مرتجعات المورد", "Supplier return claims")) }
    if (expanded) key(record, device) { ReturnClaimRegister(client, record, device, operation) }
}

@Composable
private fun ReturnClaimRegister(client: WarehouseApiClient, record: String, device: String, operation: (List<Any?>) -> String) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<SupplierReturnPageDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(suspend () -> SupplierReturnClaimDto)?>(null) }
    var selected by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    var resolution by remember { mutableStateOf("UNDECIDED") }
    LaunchedEffect(revision) {
        try { page = client.supplierReturnClaims(record, device).also { check(it.receivingRecordId == record) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { page = null; error = true }
    }
    fun submit(action: suspend () -> SupplierReturnClaimDto) {
        pending = action; busy = true; error = false
        scope.launch {
            try {
                val result = action()
                check(result.receivingRecordId == record)
                pending = null; quantity = ""; reason = ""; revision++
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("اعتماد المطالبة لا يعني خروج البضاعة أو تسجيل إشعار دائن.", "Claim approval does not record stock dispatch or a credit note."))
        if (error) {
            Text(hiltechText("تعذر قراءة أو حفظ المطالبة.", "Could not load or save the return claim."))
            OutlinedButton(enabled = !busy, onClick = { pending?.let(::submit) ?: run { error = false; revision++ } }) { Text(hiltechText("إعادة المحاولة", "Retry")) }
            if (pending != null) OutlinedButton(enabled = !busy, onClick = { pending = null; error = false; revision++ }) { Text(hiltechText("تحديث المصدر", "Reload source")) }
        }
        page?.let { p ->
            p.claims.forEach { row ->
                key(row.id, row.state) {
                    ReturnClaimTerms(row)
                    if (row.canDispatch) {
                        var reference by remember { mutableStateOf("") }
                        val enabled = !busy && pending == null
                        ReturnClaimField(hiltechText("مرجع مستند التسليم الفعلي للمورد", "Signed supplier handoff reference"),
                            reference, { reference = it }, 180, enabled)
                        OutlinedButton(enabled = enabled && reference.trim().length >= 8, onClick = {
                            val input = RecordSupplierReturnDispatchDto(
                                operation(listOf("supplier-return-dispatch", record, row.id, reference.trim())), reference.trim())
                            submit { client.dispatchSupplierReturn(record, row.id, input, device).also {
                                check(it.id == row.id && it.dispatchMovementId != null)
                            } }
                        }) { Text(hiltechText("تسجيل إخراج الكمية المعتمدة فعليًا", "Record physical dispatch of approved quantity")) }
                    } else if (row.state == "APPROVED") {
                        Text(hiltechText("التنفيذ غير متاح الآن: راجع صلاحية الإخراج والكمية الحرة والاعتماد.", "Dispatch unavailable: check release authority, free stock and current approval."))
                    }
                    row.responses.filter { it.kind == "REPLACEMENT_PROMISED" &&
                        it.replacementRemaining?.any { digit -> digit in '1'..'9' } == true }.forEach { response ->
                        key(response.id,response.replacementRemaining) {
                            ReplacementReceiptForm(response,!busy && pending == null) { qty,condition,doc,line ->
                                val input = RecordSupplierReplacementReceiptDto(
                                    operation(listOf("supplier-replacement",record,row.id,response.id,qty,condition,doc,line)),
                                    response.id,qty,condition,doc,line)
                                submit { client.receiveSupplierReplacement(record,row.id,input,device).also { check(it.id == row.id) } }
                            }
                        }
                    }
                    if (row.canRecordResponse) key(row.responses.size) {
                        ReturnResponseForm(!busy && pending == null) { kind, qty, doc, line, notes ->
                            val input = RecordSupplierReturnResponseDto(
                                operation(listOf("supplier-return-response", record, row.id, kind, qty, doc, line, notes)),
                                kind, qty, doc, line, notes)
                            submit { client.recordSupplierReturnResponse(record, row.id, input, device).also { check(it.id == row.id) } }
                        }
                    }
                }
            }
            if (p.canPrepare) {
                val locked = busy || pending != null
                val lines = p.lines.filter { it.remainingQuantity.any { digit -> digit in '1'..'9' } }
                HiltechRecordPicker(hiltechText("بند الاستلام الأصلي", "Accepted receipt line"), selected,
                    lines.map { HiltechRecordChoice(it.receivingLineId, it.itemName, "${it.poCode} · ${it.remainingQuantity} ${it.unitCode}") },
                    { selected = it; quantity = "" }, allowKnownReference = false, enabled = !locked)
                val line = lines.singleOrNull { it.receivingLineId == selected }
                ReturnClaimField(hiltechText("كمية المطالبة", "Claim quantity"), quantity, { quantity = it }, 21, !locked)
                ReturnClaimField(hiltechText("سبب المطالبة", "Claim reason"), reason, { reason = it }, 2000, !locked)
                HiltechRecordPicker(hiltechText("الحل المطلوب", "Requested resolution"), resolution,
                    listOf("REPLACEMENT", "CREDIT", "UNDECIDED").map { HiltechRecordChoice(it, returnClaimLabel(it)) },
                    { resolution = it }, allowKnownReference = false, enabled = !locked)
                val valid = Regex("""[0-9]{1,14}(\.[0-9]{1,6})?""").matches(quantity.trim()) && quantity.any { it in '1'..'9' }
                OutlinedButton(enabled = !locked && line != null && valid && reason.trim().length >= 12, onClick = {
                    val l = line ?: return@OutlinedButton
                    val id = operation(listOf("supplier-return", record, l.receivingLineId, l.lineVersion, quantity.trim(), reason.trim(), resolution))
                    val input = PrepareSupplierReturnDto(id, l.receivingLineId, l.lineVersion, quantity.trim(), reason.trim(), resolution)
                    submit { client.prepareSupplierReturn(record, input, device).also { check(it.receivingLineId == input.receivingLineId) } }
                }) { Text(hiltechText("إرسال للاعتماد", "Request approval")) }
            } else Text(hiltechText("لا توجد كمية مؤهلة أو صلاحية اعتماد مستقلة. الأصناف المسلسلة والدفعات تحتاج مسار تتبع مستقل.",
                "No eligible quantity or independent review is available. Serial- and lot-tracked goods require their own traceability workflow."))
        }
    }
}
@Composable
private fun ReturnResponseForm(enabled: Boolean, submit: (String, String, String, String, String) -> Unit) {
    var kind by remember { mutableStateOf("") }
    var qty by remember { mutableStateOf("") }
    var doc by remember { mutableStateOf("") }
    var line by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    Text(hiltechText("تسجيل رد المورد — لا يثبت الاستلام أو الترحيل", "Record supplier response — not receipt or ledger posting"))
    HiltechRecordPicker(hiltechText("الرد", "Response"), kind,
        listOf("REPLACEMENT_PROMISED","CREDIT_PROMISED","REFUSED").map { HiltechRecordChoice(it, returnClaimLabel(it)) },
        { kind = it }, allowKnownReference = false, enabled = enabled)
    ReturnClaimField(hiltechText("كمية الرد", "Response quantity"), qty, { qty = it }, 21, enabled)
    ReturnClaimField(hiltechText("مرجع رد المورد", "Supplier response document"), doc, { doc = it }, 180, enabled)
    ReturnClaimField(hiltechText("بند المستند", "Document line reference"), line, { line = it }, 100, enabled)
    ReturnClaimField(hiltechText("التفاصيل", "Details"), notes, { notes = it }, 2000, enabled)
    val valid = Regex("""[0-9]{1,14}(\.[0-9]{1,6})?""").matches(qty.trim()) && qty.any { it in '1'..'9' }
    OutlinedButton(enabled = enabled && kind.isNotBlank() && valid && doc.trim().length>=3 && line.isNotBlank() && notes.isNotBlank(),
        onClick = { submit(kind, qty.trim(), doc.trim(), line.trim(), notes.trim()) }) { Text(hiltechText("حفظ رد المورد", "Record supplier response")) }
}

@Composable
private fun ReplacementReceiptForm(response: SupplierReturnResponseDto, enabled: Boolean, submit: (String,String,String,String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var qty by remember { mutableStateOf("") }
    var condition by remember { mutableStateOf("GOOD") }
    var doc by remember { mutableStateOf("") }
    var line by remember { mutableStateOf("") }
    OutlinedButton(onClick = { open = !open },enabled=enabled) {
        Text(hiltechText("استلام بديل فعلي", "Receive actual replacement") + " · " + response.documentReference)
    }
    if (open) {
        HiltechKeyValue(hiltechText("الكمية المتبقية للاستلام", "Replacement quantity remaining"),response.replacementRemaining.orEmpty())
        ReturnClaimField(hiltechText("الكمية المستلمة", "Received quantity"),qty,{qty=it},21,enabled)
        HiltechRecordPicker(hiltechText("حالة البضاعة", "Inspected condition"),condition,
            listOf(HiltechRecordChoice("GOOD",hiltechText("جيدة","Good")),HiltechRecordChoice("FAIR",hiltechText("مقبولة","Fair"))),
            {condition=it},allowKnownReference=false,enabled=enabled)
        ReturnClaimField(hiltechText("مستند تسليم البديل", "Replacement delivery document"),doc,{doc=it},180,enabled)
        ReturnClaimField(hiltechText("بند المستند", "Document line"),line,{line=it},100,enabled)
        val valid=Regex("""[0-9]{1,14}(\.[0-9]{1,6})?""").matches(qty.trim()) && qty.any { it in '1'..'9' }
        OutlinedButton(enabled=enabled && valid && doc.trim().length>=3 && line.isNotBlank(),
            onClick={submit(qty.trim(),condition,doc.trim(),line.trim())}) {
            Text(hiltechText("تسجيل الاستلام الفعلي", "Record physical receipt"))
        }
    }
}
@Composable private fun ReturnClaimField(label: String, value: String, change: (String) -> Unit, max: Int, enabled: Boolean) {
    OutlinedTextField(value, { change(it.take(max)) }, enabled = enabled, modifier = Modifier.fillMaxWidth(), label = { Text(label) })
}
@Composable private fun returnClaimLabel(value: String): String = when (value) {
    "REPLACEMENT" -> hiltechText("استبدال", "Replacement")
    "CREDIT" -> hiltechText("إشعار دائن", "Credit note")
    "UNDECIDED" -> hiltechText("غير محدد", "Undecided")
    "PENDING" -> hiltechText("بانتظار الاعتماد", "Awaiting review")
    "APPROVED" -> hiltechText("مطالبة معتمدة — لم يتم إخراج البضاعة", "Claim approved — not dispatched")
    "DISPATCHED" -> hiltechText("تم إخراج المرتجع — التسوية المالية مطلوبة", "Dispatched — financial reconciliation required")
    "RESPONSE_RECORDED" -> hiltechText("تم تسجيل الرد بالكامل — التسوية لم تتم", "Response recorded — settlement outstanding")
    "REPLACEMENT_PROMISED" -> hiltechText("وعد بالاستبدال", "Replacement promised")
    "CREDIT_PROMISED" -> hiltechText("وعد بإشعار دائن", "Credit promised")
    "REFUSED" -> hiltechText("رفض المورد", "Supplier refused")
    "REJECTED" -> hiltechText("مرفوضة", "Rejected")
    "SUPERSEDED" -> hiltechText("استُبدل الاعتماد", "Superseded")
    else -> hiltechText("غير متاح", "Unavailable")
}
@Composable private fun ReturnClaimTerms(row: SupplierReturnClaimDto) {
    Text(row.itemName, style = MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("أمر الشراء", "Purchase order"), row.poCode)
    HiltechKeyValue(hiltechText("الكمية", "Quantity"), "${row.quantity} ${row.unitCode}")
    HiltechKeyValue(hiltechText("السبب", "Reason"), row.reason)
    HiltechKeyValue(hiltechText("الحل المطلوب", "Requested resolution"), returnClaimLabel(row.requestedResolution))
    HiltechKeyValue(hiltechText("الحالة", "State"), returnClaimLabel(row.state))
    row.dispatchReference?.let { HiltechKeyValue(hiltechText("مرجع التسليم", "Handoff reference"), it) }
    row.dispatchMovementId?.let { HiltechKeyValue(hiltechText("حركة المخزون", "Stock movement"), it) }
    row.responseSummary?.let {
        HiltechKeyValue(hiltechText("استبدال موعود", "Replacement promised"), "${it.replacementQuantity} ${row.unitCode}")
        HiltechKeyValue(hiltechText("إشعار دائن موعود", "Credit promised"), "${it.creditQuantity} ${row.unitCode}")
        HiltechKeyValue(hiltechText("مرفوض من المورد", "Supplier refused"), "${it.refusedQuantity} ${row.unitCode}")
        HiltechKeyValue(hiltechText("بانتظار الرد", "Awaiting response"), "${it.unansweredQuantity} ${row.unitCode}")
    }
    row.responses.forEach {
        Text("${returnClaimLabel(it.kind)} · ${it.quantity} ${row.unitCode} · ${it.documentReference}/${it.documentLineReference}")
        Text(it.notes, style = MaterialTheme.typography.bodySmall)
        it.replacementReceived?.let { qty ->
            HiltechKeyValue(hiltechText("بديل مستلم فعليًا", "Replacement actually received"),"$qty ${row.unitCode}")
        }
    }
    row.replacementReceipts.forEach {
        HiltechKeyValue(hiltechText("استلام بديل", "Replacement receipt"),"${it.quantity} ${row.unitCode} · ${it.documentReference}/${it.documentLineReference}")
        Text(it.receivingRecordId,style=MaterialTheme.typography.bodySmall)
    }
}
@Composable
internal fun SupplierReturnClaimReview(
    client: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<SupplierReturnClaimDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row = client.supplierReturnReview(approval.approvalRequestId, device).also { check(it.id == approval.subjectId) }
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
        ReturnClaimTerms(it)
        ReturnClaimField(hiltechText("سبب القرار", "Decision reason"), reason, { reason = it }, 500, !busy && pending == null)
        if (pending == null) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { action ->
                OutlinedButton(enabled = !busy && reason.isNotBlank(), onClick = {
                    decide(ApprovalDecisionRequestDto(newOperation(), action, reason.trim()))
                }) { Text(if (action == "APPROVE") hiltechText("اعتماد مطالبة المرتجع", "Approve return claim") else hiltechText("رفض", "Reject")) }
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
