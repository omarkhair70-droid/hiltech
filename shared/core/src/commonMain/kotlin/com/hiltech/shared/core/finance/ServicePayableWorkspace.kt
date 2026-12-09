package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val SERVICE_PAYABLE_SUBJECT = "FINANCE_SERVICE_PAYABLE"

@Serializable internal data class ServicePayableDocumentDto(
    val id: String, val supplier: String, val invoiceNumber: String, val invoiceDate: String,
    val currency: String, val gross: String, val tax: String,
)
@Serializable internal data class ServicePayableRequestDto(
    val operationId: String, val periodId: String, val policyReference: String, val reason: String,
    val handoffId: String? = null, val originalId: String? = null, val expenseAccountId: String? = null,
    val payableAccountId: String? = null, val taxAccountId: String? = null, val taxTreatment: String? = null,
)
@Serializable internal data class ServicePayableRecordDto(
    val id: String, val organizationId: String, val action: String, val document: ServicePayableDocumentDto,
    val period: String, val expenseAccount: String, val payableAccount: String, val taxAccount: String? = null,
    val taxTreatment: String, val expenseAmount: String, val recoverableTax: String,
    val policyReference: String, val reason: String, val state: String,
    val originalId: String? = null, val journalId: String? = null, val canPost: Boolean = false,
)
@Serializable internal data class ServicePayablePageDto(
    val organizationId: String, val canPrepare: Boolean, val documents: List<ServicePayableDocumentDto>,
    val reversible: List<ServicePayableDocumentDto>, val accounts: List<FinanceGlAccountChoiceDto>,
    val periods: List<FinanceDeskPeriodDto>, val records: List<ServicePayableRecordDto>, val hasMore: Boolean,
)

internal data class ServicePayableCommand(
    val operationId: String, val proposalId: String? = null, val request: ServicePayableRequestDto? = null,
)

class ServicePayableCommandSession {
    internal var pending by mutableStateOf<ServicePayableCommand?>(null)
    internal var busy by mutableStateOf(false)
}

@Composable
internal fun ServicePayableSection(
    api: FinancePaymentPreflightApiClient, org: String, device: String, newOperation: () -> String,
    session: ServicePayableCommandSession,
) = key(org, device, session) {
    ServicePayableRegister(api, org, device, newOperation, session)
}

@Composable
private fun ServicePayableRegister(
    api: FinancePaymentPreflightApiClient, org: String, device: String, newOperation: () -> String,
    session: ServicePayableCommandSession,
) {
    var page by remember { mutableStateOf<ServicePayablePageDto?>(null) }
    var expanded by remember { mutableStateOf(session.pending != null) }
    var selected by remember { mutableStateOf("") }
    var form by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var registerUnavailable by remember { mutableStateOf(false) }
    var registerDenied by remember { mutableStateOf(false) }
    var wasAuthorized by remember { mutableStateOf(false) }
    val busy = session.busy
    var offset by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    val pending = session.pending
    val scope = rememberCoroutineScope()
    LaunchedEffect(revision, offset) {
        registerUnavailable = false
        try {
            page = api.servicePayables(org, device, offset)
            wasAuthorized = true
            registerDenied = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: HiltechApiException) {
            page = null
            if (e.httpStatus in setOf(401, 403, 404) || e.code == "REAUTH_REQUIRED") registerDenied = true
            registerUnavailable = true
        } catch (_: Exception) {
            page = null
            registerUnavailable = true
        }
    }

    fun submit(command: ServicePayableCommand) {
        if (session.busy || session.pending?.let { it != command } == true) return
        session.pending = command
        session.busy = true
        failure = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val request = command.request
                val record = if (request == null) {
                    api.postServicePayable(org, requireNotNull(command.proposalId), command.operationId, device)
                } else api.requestServicePayable(org, request, device)
                selected = record.id
                session.pending = null
                form = null
                confirmation = null
                offset = 0
                revision++
            } catch (e: CancellationException) {
                throw e
            } catch (e: HiltechApiException) {
                if (e.httpStatus in setOf(401, 403) || e.code == "REAUTH_REQUIRED") {
                    page = null
                    registerDenied = true
                    registerUnavailable = true
                    return@launch
                }
                failure = if (e.httpStatus in setOf(400, 404, 409, 422)) "REJECTED" else "RETRY"
                if (failure == "REJECTED") {
                    session.pending = null
                    confirmation = null
                    revision++
                }
            } catch (_: Exception) {
                failure = "RETRY"
            } finally {
                session.busy = false
            }
        }
    }

    val data = page
    if (data == null) {
        if (pending != null || (wasAuthorized && registerUnavailable && !registerDenied)) {
            HiltechPanel(Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(when {
                        !registerUnavailable -> hiltechText("جارٍ قراءة سجل الخدمات المشتراة…", "Reading the purchased service register…")
                        registerDenied -> hiltechText("تعذّر تأكيد صلاحية حسابات الخدمات. أعد التحقق من الوصول.",
                            "Purchased service accounting access could not be verified. Recheck access.")
                        else -> hiltechText("تعذّر قراءة سجل الخدمات المشتراة.", "The purchased service register could not be read.")
                    },
                        color = MaterialTheme.colorScheme.error)
                    if (pending != null && !registerDenied) ServicePayableRetry(!busy) { submit(pending) }
                    if (registerUnavailable) OutlinedButton(enabled = !busy, onClick = { revision++ }) {
                        Text(hiltechText("تحديث سجل الخدمات", "Refresh service register"))
                    }
                }
            }
        }
        return
    }
    val editable = !busy && pending == null
    OutlinedButton(enabled = editable, onClick = { expanded = !expanded }) {
        Text(hiltechText("حسابات الخدمات المشتراة", "Purchased service accounting"))
    }
    if (expanded) HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (failure != null) Text(
                if (failure == "RETRY") hiltechText("تعذر تأكيد العملية. أعد نفس الطلب.", "The outcome could not be confirmed. Retry the same request.")
                else hiltechText("راجع صلاحيتك والمستند والفترة والاعتماد.", "Check access, the document, the period and approval."),
                color = MaterialTheme.colorScheme.error,
            )
            pending?.let { command ->
                ServicePayableRetry(!busy) { submit(command) }
            }
            HiltechRecordPicker(hiltechText("طلبات الترحيل والعكس", "Posting and reversal requests"), selected,
                data.records.map { HiltechRecordChoice(it.id, it.document.invoiceNumber, it.document.supplier) },
                { selected = it; confirmation = null }, allowKnownReference = false, enabled = editable)
            if (offset > 0 || data.hasMore) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (offset > 0) OutlinedButton(enabled = editable, onClick = { offset -= 25 }) { Text(hiltechText("السابق", "Previous")) }
                if (data.hasMore) OutlinedButton(enabled = editable, onClick = { offset += 25 }) { Text(hiltechText("التالي", "Next")) }
            }
            data.records.singleOrNull { it.id == selected }?.let { row ->
                ServicePayableFacts(row)
                Text(servicePayableState(row.state))
                if (row.canPost) {
                    if (confirmation == row.id) {
                        Text(hiltechText("هل تؤكد تسجيل هذا القيد في دفتر الأستاذ؟", "Confirm posting this journal to the general ledger."))
                        OutlinedButton(enabled = editable, onClick = {
                            val operation = newOperation()
                            submit(ServicePayableCommand(operation, proposalId = row.id))
                        }) { Text(hiltechText("تأكيد الترحيل", "Confirm posting")) }
                    } else OutlinedButton(enabled = editable, onClick = { confirmation = row.id }) {
                        Text(hiltechText("ترحيل القيد المعتمد", "Post approved journal"))
                    }
                }
            }
            if (data.canPrepare) {
                if (form == null) {
                    if (data.documents.isNotEmpty()) OutlinedButton(enabled = editable, onClick = { form = "RECOGNIZE" }) {
                        Text(hiltechText("إثبات فاتورة خدمة مقبولة", "Recognize an accepted service invoice"))
                    }
                    if (data.reversible.isNotEmpty()) OutlinedButton(enabled = editable, onClick = { form = "REVERSE" }) {
                        Text(hiltechText("طلب عكس قيد خدمة", "Request a service journal reversal"))
                    }
                    if (data.documents.isEmpty() && data.reversible.isEmpty()) {
                        Text(hiltechText("لا توجد فواتير مطابقة أو قيود قابلة للعكس.", "No matched invoices or journals eligible for reversal."))
                    }
                } else key(form) {
                    ServicePayableForm(data, form == "REVERSE", editable, newOperation) { input ->
                        submit(ServicePayableCommand(input.operationId, request = input))
                    }
                    OutlinedButton(enabled = editable, onClick = { form = null }) { Text(hiltechText("إلغاء", "Cancel")) }
                }
            }
            if (editable) OutlinedButton(onClick = { failure = null; revision++ }) { Text(hiltechText("تحديث السجل", "Refresh register")) }
        }
    }
}

@Composable
private fun ServicePayableRetry(enabled: Boolean, retry: () -> Unit) {
    OutlinedButton(enabled = enabled, onClick = retry) { Text(hiltechText("إعادة نفس الطلب", "Retry same request")) }
}

@Composable
private fun ServicePayableForm(
    page: ServicePayablePageDto, reversal: Boolean, enabled: Boolean, newOperation: () -> String,
    submit: (ServicePayableRequestDto) -> Unit,
) {
    var sourceId by remember { mutableStateOf("") }
    var period by remember { mutableStateOf("") }
    var expense by remember { mutableStateOf("") }
    var payable by remember { mutableStateOf("") }
    var taxAccount by remember { mutableStateOf("") }
    var taxTreatment by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    val documents = if (reversal) page.reversible else page.documents
    val document = documents.singleOrNull { it.id == sourceId }
    val choices = page.accounts.filter { it.currency == null || it.currency == document?.currency }
    val treatment = if (document?.tax?.all { it == '0' || it == '.' } == true) "NO_TAX" else taxTreatment
    HiltechRecordPicker(if (reversal) hiltechText("القيد الأصلي", "Original journal") else hiltechText("الفاتورة المطابقة", "Matched invoice"),
        sourceId, documents.map { HiltechRecordChoice(it.id, it.invoiceNumber, "${it.supplier} · ${it.gross} ${it.currency}") },
        { sourceId = it; expense = ""; payable = ""; taxAccount = ""; taxTreatment = "" },
        allowKnownReference = false, enabled = enabled)
    if (document != null) {
        ServicePayableDocumentFacts(document)
        if (!reversal) {
            ServicePayableAccount(hiltechText("حساب مصروف الخدمة", "Service expense account"), "EXPENSE", expense, choices, enabled) { expense = it }
            ServicePayableAccount(hiltechText("حساب مستحقات المورد", "Supplier payable account"), "SUPPLIER_PAYABLE", payable, choices, enabled) { payable = it }
            if (treatment != "NO_TAX") HiltechRecordPicker(hiltechText("معالجة الضريبة", "Tax treatment"), taxTreatment,
                listOf("RECOVERABLE", "EXPENSED").map { HiltechRecordChoice(it, serviceTaxTreatment(it)) },
                { taxTreatment = it; taxAccount = "" }, allowKnownReference = false, enabled = enabled)
            if (treatment == "RECOVERABLE") ServicePayableAccount(hiltechText("حساب الضريبة القابلة للاسترداد", "Recoverable tax account"),
                "TAX_RECOVERABLE", taxAccount, choices, enabled) { taxAccount = it }
        }
    }
    HiltechRecordPicker(hiltechText("فترة الترحيل المفتوحة", "Open posting period"), period,
        page.periods.map { HiltechRecordChoice(it.id, financePeriodDateRange(it.dateStart, it.dateEnd)) },
        { period = it }, allowKnownReference = false, enabled = enabled)
    OutlinedTextField(reference, { reference = it.take(180) }, enabled = enabled, singleLine = true,
        label = { Text(hiltechText("مرجع سياسة الشركة", "Company accounting policy reference")) }, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(reason, { reason = it.take(500) }, enabled = enabled, minLines = 2,
        label = { Text(hiltechText("سبب القيد", "Reason for entry")) }, modifier = Modifier.fillMaxWidth())
    val accountsReady = reversal || (expense.isNotEmpty() && payable.isNotEmpty() &&
        treatment.isNotEmpty() && (treatment != "RECOVERABLE" || taxAccount.isNotEmpty()))
    OutlinedButton(enabled = enabled && document != null && page.periods.any { it.id == period } &&
        accountsReady && reference.trim().length >= 4 && reason.trim().length >= 8, onClick = {
        submit(ServicePayableRequestDto(newOperation(), period, reference.trim(), reason.trim(),
            handoffId = sourceId.takeUnless { reversal }, originalId = sourceId.takeIf { reversal },
            expenseAccountId = expense.takeUnless { reversal }, payableAccountId = payable.takeUnless { reversal },
            taxAccountId = taxAccount.takeIf { !reversal && treatment == "RECOVERABLE" },
            taxTreatment = treatment.takeUnless { reversal }))
    }) { Text(hiltechText("إرسال للاعتماد", "Send for approval")) }
}

@Composable
private fun ServicePayableAccount(
    label: String, kind: String, value: String, choices: List<FinanceGlAccountChoiceDto>, enabled: Boolean, onChange: (String) -> Unit,
) = HiltechRecordPicker(label, value, choices.filter { it.accountKind == kind }.map {
    HiltechRecordChoice(it.id, it.accountCode ?: it.accountKind, it.accountName.orEmpty())
}, onChange, allowKnownReference = false, enabled = enabled)

@Composable
internal fun ServicePayableApproval(
    api: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = ContractBillingApproval(api, approval, device, newOperation, reauthenticate, recorded,
    hiltechText("اعتماد قيد خدمة مشتراة", "Review purchased service journal"),
    load = { api.servicePayableReview(approval.approvalRequestId, device).also { check(it.id == approval.subjectId) } },
    facts = { ServicePayableFacts(it) })

@Composable
internal fun ServicePayableJournalSource(
    api: FinancePaymentPreflightApiClient, org: String, device: String, journal: String, invoice: String, reversal: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var source by remember { mutableStateOf<ServicePayableRecordDto?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    LaunchedEffect(open, revision) {
        if (!open) return@LaunchedEffect
        source = null
        unavailable = false
        try {
            val result = api.postedServicePayable(org, journal, device)
            check(result.document.id == invoice && result.action == if (reversal) "REVERSE" else "RECOGNIZE")
            source = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable = true
        }
    }
    OutlinedButton(onClick = { open = !open }) {
        Text(if (open) hiltechText("إخفاء مصدر الخدمة", "Hide service source")
            else hiltechText("فتح مصدر قيد الخدمة", "Open service journal source"))
    }
    if (open) when {
        unavailable -> {
            Text(hiltechText("تعذّر فتح مصدر قيد الخدمة لهذا الحساب.", "The service journal source is unavailable for this account."),
                color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { revision++ }) { Text(hiltechText("إعادة المحاولة", "Retry")) }
        }
        source == null -> Text(hiltechText("جارٍ قراءة مصدر الخدمة…", "Reading service source…"))
        else -> source?.let { ServicePayableFacts(it) }
    }
}

@Composable
private fun ServicePayableDocumentFacts(document: ServicePayableDocumentDto) {
    HiltechKeyValue(hiltechText("فاتورة المورد", "Supplier invoice"), "${document.supplier} · ${document.invoiceNumber}")
    HiltechKeyValue(hiltechText("تاريخ الفاتورة", "Invoice date"), document.invoiceDate)
    HiltechKeyValue(hiltechText("إجمالي الفاتورة", "Invoice total"), "${document.gross} ${document.currency}")
    HiltechKeyValue(hiltechText("الضريبة", "Tax"), "${document.tax} ${document.currency}")
}

@Composable
private fun ServicePayableFacts(row: ServicePayableRecordDto) {
    val reverse = row.action == "REVERSE"
    Text(if (reverse) hiltechText("عكس القيد الأصلي", "Reverse original journal") else hiltechText("إثبات مستحق المورد", "Recognize supplier payable"),
        style = MaterialTheme.typography.titleMedium)
    ServicePayableDocumentFacts(row.document)
    HiltechKeyValue(hiltechText("الفترة", "Period"), row.period)
    HiltechKeyValue(if (reverse) hiltechText("مصروف الخدمة · دائن", "Expense · credit") else hiltechText("مصروف الخدمة · مدين", "Expense · debit"),
        "${row.expenseAccount} · ${row.expenseAmount} ${row.document.currency}")
    HiltechKeyValue(if (reverse) hiltechText("المورد · مدين", "Payable · debit") else hiltechText("المورد · دائن", "Payable · credit"),
        "${row.payableAccount} · ${row.document.gross} ${row.document.currency}")
    row.taxAccount?.let {
        HiltechKeyValue(if (reverse) hiltechText("الضريبة · دائن", "Tax · credit") else hiltechText("الضريبة · مدين", "Tax · debit"),
            "$it · ${row.recoverableTax} ${row.document.currency}")
    }
    HiltechKeyValue(hiltechText("معالجة الضريبة", "Tax treatment"), serviceTaxTreatment(row.taxTreatment))
    HiltechKeyValue(hiltechText("مرجع السياسة", "Policy reference"), row.policyReference)
    HiltechKeyValue(hiltechText("السبب", "Reason"), row.reason)
    row.journalId?.let { HiltechKeyValue(hiltechText("مرجع القيد المرحّل", "Posted journal reference"), it) }
}

@Composable
private fun serviceTaxTreatment(value: String) = when (value) {
    "RECOVERABLE" -> hiltechText("ضريبة قابلة للاسترداد", "Recoverable tax")
    "EXPENSED" -> hiltechText("تحميل الضريبة على المصروف", "Expense the tax")
    else -> hiltechText("بدون ضريبة", "No tax")
}

@Composable
private fun servicePayableState(value: String) = when (value) {
    "APPROVED" -> hiltechText("معتمد للترحيل", "Approved for posting")
    "POSTED" -> hiltechText("تم الترحيل", "Posted")
    "STALE" -> hiltechText("تغيّرت شروط الترحيل", "Posting conditions changed")
    "REJECTED" -> hiltechText("مرفوض", "Rejected")
    "CHANGE_REQUESTED" -> hiltechText("مطلوب تعديل", "Changes requested")
    else -> hiltechText("قيد المراجعة", "In review")
}
