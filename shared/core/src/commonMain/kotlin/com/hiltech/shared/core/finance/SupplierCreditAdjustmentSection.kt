package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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

internal const val SUPPLIER_CREDIT_ADJUSTMENT_REVIEW = "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT"

@Serializable internal data class SupplierCreditAdjustmentDraftDto(
    val operationId: String, val creditId: String, val action: String, val periodId: String,
    val accountId: String, val documentReference: String, val documentOn: String, val reason: String,
)

@Serializable internal data class PostSupplierCreditAdjustmentDto(val operationId: String)

@Serializable internal data class SupplierCreditAdjustmentSourceDto(
    val creditId: String, val action: String, val supplier: String, val creditReference: String,
    val currency: String, val carrying: String, val tax: String, val openedOn: String,
    val clearingAccount: String? = null,
)

@Serializable internal data class SupplierCreditAdjustmentAccountDto(
    val id: String, val code: String, val name: String, val kind: String, val currency: String? = null,
)

@Serializable internal data class SupplierCreditAdjustmentRowDto(
    val id: String, val creditId: String, val action: String, val supplier: String, val creditReference: String,
    val currency: String, val carrying: String, val tax: String, val account: String,
    val payableOrClearingAccount: String, val taxAccount: String? = null,
    val period: String, val documentReference: String, val documentOn: String, val reason: String,
    val state: String, val canPost: Boolean, val journalId: String? = null,
)

@Serializable internal data class SupplierCreditAdjustmentPageDto(
    val organizationId: String, val canPrepare: Boolean, val sources: List<SupplierCreditAdjustmentSourceDto>,
    val accounts: List<SupplierCreditAdjustmentAccountDto>, val periods: List<SupplierCreditPeriodDto>,
    val rows: List<SupplierCreditAdjustmentRowDto>,
)

@Composable
internal fun SupplierCreditAdjustmentSection(
    api: FinancePaymentPreflightApiClient, org: String, device: String, newOperation: () -> String,
) = key(org, device) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }) {
        Text(hiltechText("تصحيح الإشعارات الدائنة", "Supplier credit adjustments"))
    }
    if (expanded) SupplierCreditAdjustmentRegister(api, org, device, newOperation)
}

@Composable
private fun SupplierCreditAdjustmentRegister(
    api: FinancePaymentPreflightApiClient, org: String, device: String, newOperation: () -> String,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<SupplierCreditAdjustmentPageDto?>(null) }
    var selected by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var retry by remember { mutableStateOf<(suspend () -> SupplierCreditAdjustmentRowDto)?>(null) }
    val editable = !busy && retry == null
    LaunchedEffect(revision) {
        try {
            page = api.supplierCreditAdjustments(org, device)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            page = null
            failed = true
        }
    }
    fun submit(command: suspend () -> SupplierCreditAdjustmentRowDto) {
        retry = command
        busy = true
        failed = false
        scope.launch {
            try {
                selected = command().id
                retry = null
                editing = false
                revision++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        if (failed) {
            Text(hiltechText("تعذّر تحديث التصحيح. راجع المستند والفترة والاعتماد.", "The adjustment could not be updated. Check the document, period and approval."))
            OutlinedButton(enabled = !busy, onClick = { retry?.let(::submit) ?: run { failed = false; revision++ } }) {
                Text(hiltechText("إعادة المحاولة", "Retry"))
            }
            if (retry != null) OutlinedButton(enabled = !busy, onClick = { retry = null; failed = false; revision++ }) {
                Text(hiltechText("تحديث السجل", "Reload register"))
            }
        }
        page?.let { current ->
            HiltechRecordPicker(hiltechText("طلبات التصحيح", "Adjustment requests"), selected,
                current.rows.map { HiltechRecordChoice(it.id, it.supplier, it.documentReference) },
                { selected = it }, allowKnownReference = false, enabled = editable)
            current.rows.singleOrNull { it.id == selected }?.let { row ->
                CreditAdjustmentTerms(row)
                if (row.canPost) OutlinedButton(enabled = editable, onClick = {
                    val operation = newOperation()
                    submit { api.postSupplierCreditAdjustment(org, row.id, operation, device) }
                }) { Text(hiltechText("ترحيل القيد المعتمد", "Post approved journal")) }
            }
            if (current.canPrepare && current.sources.isNotEmpty()) {
                OutlinedButton(enabled = editable, onClick = { editing = !editing }) {
                    Text(hiltechText("إعداد تصحيح", "Prepare adjustment"))
                }
                if (editing) CreditAdjustmentDraft(current, editable, newOperation) { input ->
                    submit { api.prepareSupplierCreditAdjustment(org, input, device) }
                }
            } else if (current.canPrepare) {
                Text(hiltechText("لا توجد إشعارات مؤهلة للتصحيح في فترة مفتوحة.", "No credits are eligible for adjustment in an open period."))
            }
        }
    }
}

@Composable
private fun CreditAdjustmentDraft(
    page: SupplierCreditAdjustmentPageDto, editable: Boolean, newOperation: () -> String,
    submit: (SupplierCreditAdjustmentDraftDto) -> Unit,
) {
    var creditId by remember { mutableStateOf("") }
    val choice = page.sources.singleOrNull { it.creditId == creditId }
    HiltechRecordPicker(hiltechText("الإشعار والإجراء", "Credit and action"), creditId,
        page.sources.map { HiltechRecordChoice(it.creditId, "${it.supplier} · ${it.creditReference}", adjustmentLabel(it.action)) },
        { creditId = it }, allowKnownReference = false, enabled = editable)
    if (choice == null) return
    key(choice.creditId, choice.action) {
        var account by remember { mutableStateOf("") }
        var period by remember { mutableStateOf("") }
        var date by remember { mutableStateOf("") }
        var reference by remember { mutableStateOf("") }
        var reason by remember { mutableStateOf("") }
        val accounts = page.accounts.filter {
            (it.currency == null || it.currency == choice.currency) &&
                (it.kind == "EXPENSE" || (choice.action == "REVERSE" && it.kind == "OTHER_ASSET"))
        }
        val selectedPeriod = page.periods.singleOrNull { it.id == period }
        val validDate = selectedPeriod != null && date >= choice.openedOn && date >= selectedPeriod.from && date <= selectedPeriod.through
        HiltechKeyValue(hiltechText("تكلفة المرتجع", "Dispatch carrying cost"), "${choice.carrying} ${choice.currency}")
        choice.clearingAccount?.let { HiltechKeyValue(hiltechText("حساب المقاصة", "Clearing account"), it) }
        HiltechRecordPicker(hiltechText("حساب المدين المعتمد", "Approved debit account"), account,
            accounts.map { HiltechRecordChoice(it.id, "${it.code} ${it.name}",
                if (it.kind == "OTHER_ASSET") hiltechText("مقاصة", "Clearing") else hiltechText("مصروف", "Expense")) },
            { account = it }, allowKnownReference = false, enabled = editable)
        HiltechRecordPicker(hiltechText("الفترة المفتوحة", "Open fiscal period"), period,
            page.periods.map { HiltechRecordChoice(it.id, "${it.from} – ${it.through}") },
            { period = it }, allowKnownReference = false, enabled = editable)
        HiltechDateField(hiltechText("تاريخ المستند", "Document date"), date, { date = it }, optional = false, enabled = editable)
        AdjustmentField(hiltechText("مرجع المستند المؤيد", "Supporting document reference"), reference, { reference = it }, 180, editable)
        AdjustmentField(hiltechText("سبب المعالجة المحاسبية", "Accounting treatment reason"), reason, { reason = it }, 500, editable)
        OutlinedButton(enabled = editable && accounts.any { it.id == account } && validDate &&
            reference.trim().length >= 3 && reason.trim().length >= 8, onClick = {
                submit(SupplierCreditAdjustmentDraftDto(newOperation(), choice.creditId, choice.action, period, account, reference.trim(), date, reason.trim()))
            }) { Text(hiltechText("إرسال للاعتماد", "Send for approval")) }
    }
}

@Composable
private fun CreditAdjustmentTerms(row: SupplierCreditAdjustmentRowDto) {
    HiltechKeyValue(hiltechText("الإجراء", "Action"), adjustmentLabel(row.action))
    HiltechKeyValue(hiltechText("الإشعار الأصلي", "Original credit"), "${row.supplier} · ${row.creditReference}")
    HiltechKeyValue(hiltechText("المستند المؤيد", "Supporting document"), "${row.documentReference} · ${row.documentOn}")
    HiltechKeyValue(hiltechText("الفترة المحاسبية", "Fiscal period"), row.period)
    HiltechKeyValue(hiltechText("المدين والتكلفة", "Debit account and carrying cost"), "${row.account} · ${row.carrying} ${row.currency}")
    row.taxAccount?.takeIf { row.action == "REVERSE" }?.let {
        HiltechKeyValue(hiltechText("مدين الضريبة الأصلية", "Original tax debit"), "$it · ${row.tax} ${row.currency}")
    }
    HiltechKeyValue(hiltechText("حساب الدائن", "Credit account"), row.payableOrClearingAccount)
    HiltechKeyValue(hiltechText("السبب", "Reason"), row.reason)
    Text(when (row.state) {
        "POSTED" -> hiltechText("تم الترحيل", "Posted")
        "APPROVED" -> hiltechText("معتمد وبانتظار الترحيل", "Approved, awaiting posting")
        "PENDING" -> hiltechText("بانتظار الاعتماد", "Awaiting approval")
        "REJECTED" -> hiltechText("مرفوض", "Rejected")
        else -> hiltechText("غير متاح", "Unavailable")
    })
    row.journalId?.let { HiltechKeyValue(hiltechText("مرجع القيد", "Journal ID"), it) }
}

@Composable
private fun adjustmentLabel(action: String) = when (action) {
    "REVERSE" -> hiltechText("عكس الإشعار الدائن", "Reverse posted credit")
    "CLEAR_EXPENSE" -> hiltechText("تحميل تكلفة المرتجع على المصروف", "Clear dispatch cost to expense")
    else -> hiltechText("إجراء غير متاح", "Unavailable action")
}

@Composable
private fun AdjustmentField(label: String, value: String, change: (String) -> Unit, limit: Int, enabled: Boolean) {
    OutlinedTextField(value, { change(it.filterNot(Char::isISOControl).take(limit)) }, Modifier.fillMaxWidth(),
        label = { Text(label) }, enabled = enabled)
}

@Composable
internal fun SupplierCreditAdjustmentReview(
    api: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<SupplierCreditAdjustmentRowDto?>(null) }
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var retry by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row = api.supplierCreditAdjustmentReview(approval.approvalRequestId, device).also {
                check(it.id == approval.subjectId && it.state == "PENDING")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    fun submit(input: ApprovalDecisionRequestDto) {
        retry = input
        busy = true
        failed = false
        scope.launch {
            try {
                val result = api.decide(approval.approvalRequestId, input, device)
                check(result.approvalRequestId == approval.approvalRequestId)
                retry = null
                recorded(result.state)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    row?.let {
        CreditAdjustmentTerms(it)
        AdjustmentField(hiltechText("سبب القرار", "Decision reason"), reason, { reason = it }, 500, !busy && retry == null)
        if (retry == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { decision ->
                OutlinedButton(enabled = !busy && reason.isNotBlank(), onClick = {
                    submit(ApprovalDecisionRequestDto(newOperation(), decision, reason.trim()))
                }) {
                    Text(if (decision == "APPROVE") hiltechText("اعتماد", "Approve") else hiltechText("رفض", "Reject"))
                }
            }
        }
    }
    if (failed) {
        Text(hiltechText("تعذّر إتمام مراجعة التصحيح.", "The adjustment review could not be completed."))
        OutlinedButton(enabled = !busy, onClick = { retry?.let(::submit) ?: run { failed = false; revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        OutlinedButton(enabled = !busy, onClick = reauthenticate) {
            Text(hiltechText("تسجيل الدخول من جديد", "Sign in again"))
        }
    }
}
