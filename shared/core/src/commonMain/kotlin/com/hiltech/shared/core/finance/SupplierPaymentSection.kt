package com.hiltech.shared.core.finance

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

internal const val SUPPLIER_PAYMENT_REVIEW = "FINANCE_SUPPLIER_PAYMENT"

@Serializable internal data class SupplierPaymentBankDto(val id: String, val currency: String, val label: String)
@Serializable internal data class SupplierPaymentAllocationDto(val id: String, val reference: String, val amount: String)
@Serializable internal data class SupplierPaymentEventDto(val number: Int, val action: String, val reference: String, val recordedAt: String)
@Serializable internal data class SupplierPaymentDto(
    val id: String, val journalId: String, val supplier: String, val bank: String, val currency: String, val amount: String,
    val beneficiaryReference: String, val mandateReference: String, val confirmedAmount: String, val postedAmount: String,
    val state: String, val version: Int, val actions: List<String>,
    val bankDebits: List<SupplierPaymentAllocationDto> = emptyList(), val events: List<SupplierPaymentEventDto> = emptyList(),
    val voidedAllocationAmount: String = "0", val voidReversalPostedAmount: String = "0",
    val payableCorrectionHeld: Boolean = false,
)
@Serializable internal data class SupplierPaymentPageDto(
    val organizationId: String, val canPrepare: Boolean, val bankAccounts: List<SupplierPaymentBankDto>,
    val instructions: List<SupplierPaymentDto>,
)
@Serializable internal data class PrepareSupplierPaymentDto(
    val operationId: String, val payableJournalId: String, val bankAccountId: String, val amount: String,
    val verifiedBeneficiaryReference: String, val signingMandateReference: String,
)
@Serializable internal data class RecordSupplierPaymentDto(
    val operationId: String, val expectedVersion: Int, val action: String, val reference: String, val allocationId: String? = null,
)

@Composable
internal fun SupplierPaymentSection(
    client: FinancePaymentPreflightApiClient, org: String, device: String, payables: List<FinancePaymentPreflightRowDto>,
    operation: () -> String, refreshPreflight: () -> Unit,
) {
    var open by remember(org, device) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }) { Text(hiltechText("تعليمات صرف الموردين", "Supplier payment instructions")) }
    if (open) key(org, device) { SupplierPaymentRegister(client, org, device, payables, operation, refreshPreflight) }
}

@Composable
private fun SupplierPaymentRegister(
    client: FinancePaymentPreflightApiClient, org: String, device: String, payables: List<FinancePaymentPreflightRowDto>,
    operation: () -> String, refreshPreflight: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<SupplierPaymentPageDto?>(null) }
    var selected by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<(suspend () -> SupplierPaymentDto)?>(null) }
    val locked = busy || pending != null
    LaunchedEffect(revision) {
        try {
            page = client.instructions(org, device).also { check(it.organizationId.equals(org, true)) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true; page = null }
    }
    fun submit(action: suspend () -> SupplierPaymentDto) {
        pending = action
        busy = true
        error = false
        scope.launch {
            try {
                selected = action().id
                pending = null
                revision++
                refreshPreflight()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        if (error) {
            Text(hiltechText("تعذّر تحميل أو حفظ تعليمات الصرف.", "Could not load or save payment instructions."))
            OutlinedButton(enabled = !busy, onClick = { pending?.let(::submit) ?: run { error = false; revision++ } }) {
                Text(hiltechText("إعادة المحاولة", "Retry"))
            }
            if (pending != null) OutlinedButton(enabled = !busy, onClick = { pending = null; error = false; revision++ }) {
                Text(hiltechText("تحديث المصدر", "Reload source"))
            }
        }
        val current = page
        if (current != null) {
            if (current.instructions.isNotEmpty()) HiltechRecordPicker(
                hiltechText("تعليمة صرف", "Payment instruction"), selected,
                current.instructions.map { HiltechRecordChoice(it.id, it.supplier, "${it.amount} ${it.currency} · ${supplierState(it.state)}") },
                { selected = it }, allowKnownReference = false, enabled = !locked,
            )
            current.instructions.singleOrNull { it.id == selected }?.let { row ->
                key(row.id, row.version) {
                    SupplierPaymentTerms(row)
                    HiltechKeyValue(hiltechText("تمت مطابقته بالبنك", "Confirmed bank amount"), "${row.confirmedAmount} ${row.currency}")
                    HiltechKeyValue(hiltechText("تم ترحيله", "Posted to ledger"), "${row.postedAmount} ${row.currency}")
                    if (row.payableCorrectionHeld || row.state == "ALLOCATION_CORRECTION_REQUIRED") {
                        Text(hiltechText("هناك تصحيح غير محسوم على هذه الذمة.", "An unresolved correction affects this payable."))
                        HiltechKeyValue(hiltechText("تخصيصات هذه التعليمة التي أُلغيت", "Voided allocations on this instruction"), "${row.voidedAllocationAmount} ${row.currency}")
                        HiltechKeyValue(hiltechText("عكس قيود هذه التعليمة المرحّل", "Posted GL reversals on this instruction"), "${row.voidReversalPostedAmount} ${row.currency}")
                        Text(hiltechText("إلغاء التخصيص لا يثبت رد البنك للمبلغ. يلزم التحقق من حركة البنك قبل أي صرف جديد.",
                            "Voiding an allocation does not prove a bank refund. Verify bank evidence before another payment."))
                    }
                    row.events.forEach { Text("${supplierState(it.action)} · ${it.reference} · ${it.recordedAt}") }
                    if (row.actions.isNotEmpty()) SupplierPaymentEventForm(row, locked) { action, proof, allocation ->
                        val input = RecordSupplierPaymentDto(operation(), row.version, action, proof, allocation)
                        submit { client.recordPayment(org, row.id, input, device).also { check(it.id == row.id && it.journalId == row.journalId) } }
                    }
                }
            }
            if (current.canPrepare) SupplierPaymentPrepareForm(payables, current.bankAccounts, locked) { journal, bank, amount, beneficiary, mandate ->
                val input = PrepareSupplierPaymentDto(operation(), journal, bank, amount, beneficiary, mandate)
                submit { client.preparePayment(org, input, device).also { check(it.journalId == journal) } }
            }
        }
    }
}

@Composable
private fun SupplierPaymentPrepareForm(
    rows: List<FinancePaymentPreflightRowDto>, banks: List<SupplierPaymentBankDto>, locked: Boolean,
    submit: (String, String, String, String, String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var payable by remember { mutableStateOf("") }
    var bank by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var beneficiary by remember { mutableStateOf("") }
    var mandate by remember { mutableStateOf("") }
    val possible = rows.filter { it.actionablePaymentInstruction }
    OutlinedButton(enabled = !locked && possible.isNotEmpty(), onClick = { expanded = !expanded }) {
        Text(hiltechText("إعداد تعليمة صرف", "Prepare payment instruction"))
    }
    if (!expanded) return
    HiltechRecordPicker(hiltechText("فاتورة مورد مرحلة", "Posted supplier payable"), payable,
        possible.mapNotNull { row -> row.postedBalance?.let { HiltechRecordChoice(it.journalId, row.invoiceNumber, "${it.outstandingAmount} ${it.currency}") } },
        { payable = it; bank = "" }, allowKnownReference = false, enabled = !locked)
    val source = possible.singleOrNull { it.postedBalance?.journalId == payable }
    val matching = banks.filter { it.currency == source?.currency }
    HiltechRecordPicker(hiltechText("حساب الشركة المعتمد", "Approved company bank account"), bank,
        matching.map { HiltechRecordChoice(it.id, it.label) }, { bank = it }, allowKnownReference = false, enabled = !locked)
    SupplierField(hiltechText("مبلغ التعليمة", "Instruction amount"), amount, { amount = it }, 25, !locked)
    SupplierField(hiltechText("مرجع التحقق من المستفيد", "Beneficiary verification reference"), beneficiary, { beneficiary = it }, 180, !locked)
    SupplierField(hiltechText("مرجع تفويض التوقيع", "Signing mandate reference"), mandate, { mandate = it }, 180, !locked)
    val validAmount = Regex("""\d{1,18}(\.\d{1,6})?""").matches(amount.trim()) && amount.any { it in '1'..'9' }
    OutlinedButton(enabled = !locked && source != null && matching.any { it.id == bank } && validAmount &&
        beneficiary.trim().length >= 8 && mandate.trim().length >= 8,
        onClick = { submit(payable, bank, amount.trim(), beneficiary.trim(), mandate.trim()) }) {
        Text(hiltechText("إرسال للمفوّض بالتوقيع", "Send for sign-off"))
    }
}

@Composable
private fun SupplierPaymentEventForm(row: SupplierPaymentDto, locked: Boolean, submit: (String, String, String?) -> Unit) {
    var action by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var debit by remember { mutableStateOf("") }
    HiltechRecordPicker(hiltechText("الإجراء المالي", "Payment action"), action, row.actions.map { HiltechRecordChoice(it, supplierState(it)) },
        { action = it; reference = ""; debit = "" }, allowKnownReference = false, enabled = !locked)
    if (action.isEmpty()) return
    val confirm = action == "BANK_DEBIT_CONFIRMED"
    val matched = row.bankDebits.singleOrNull { it.id == debit }
    if (confirm) {
        HiltechRecordPicker(hiltechText("خصم بنكي مخصص للذمة", "Allocated bank debit"), debit,
            row.bankDebits.map { HiltechRecordChoice(it.id, it.reference, "${it.amount} ${row.currency}") },
            { debit = it }, allowKnownReference = false, enabled = !locked)
        if (row.bankDebits.isEmpty()) Text(hiltechText("استورد كشف البنك واعتمد تخصيص الخصم لهذه الذمة أولًا.",
            "Import the bank statement and approve allocation of the debit to this payable."))
    } else SupplierField(hiltechText("المرجع الخارجي أو سبب الإلغاء", "External or cancellation reference"), reference, { reference = it }, 180, !locked)
    OutlinedButton(enabled = !locked && (if (confirm) matched != null else reference.trim().length >= 5), onClick = {
        submit(action, matched?.reference ?: reference.trim(), matched?.id)
    }) { Text(hiltechText("تسجيل النتيجة", "Record result")) }
}

@Composable private fun SupplierField(label: String, value: String, change: (String) -> Unit, max: Int, enabled: Boolean) {
    OutlinedTextField(value, { change(it.take(max)) }, enabled = enabled, modifier = Modifier.fillMaxWidth(), label = { Text(label) })
}

@Composable private fun SupplierPaymentTerms(row: SupplierPaymentDto) {
    Text(row.supplier, style = MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("حساب الصرف", "Paying account"), row.bank)
    HiltechKeyValue(hiltechText("المبلغ المعتمد للصرف", "Instruction amount"), "${row.amount} ${row.currency}")
    HiltechKeyValue(hiltechText("مرجع التحقق من المستفيد", "Beneficiary verification reference"), row.beneficiaryReference)
    HiltechKeyValue(hiltechText("مرجع تفويض التوقيع", "Signing mandate reference"), row.mandateReference)
    HiltechKeyValue(hiltechText("الحالة", "State"), supplierState(row.state))
}

@Composable private fun supplierState(value: String) = when (value) {
    "PENDING" -> hiltechText("بانتظار التوقيع", "Awaiting sign-off")
    "APPROVED" -> hiltechText("معتمد للتسليم اليدوي", "Approved for manual handoff")
    "REJECTED" -> hiltechText("مرفوض", "Rejected")
    "HANDED_OFF" -> hiltechText("تم التسليم الخارجي", "External handoff recorded")
    "BANK_DEBIT_CONFIRMED" -> hiltechText("إثبات خصم بنكي", "Confirm bank debit")
    "UNPAID_REMAINDER" -> hiltechText("إغلاق الجزء غير المدفوع", "Close unpaid remainder")
    "CANCELLED" -> hiltechText("ملغى", "Cancelled")
    "FAILED" -> hiltechText("فشل الصرف", "Payment failed")
    "PARTIAL_CLOSED" -> hiltechText("صُرف جزء وأُغلق الباقي", "Partial payment, remainder closed")
    "PARTIALLY_CONFIRMED" -> hiltechText("تم تأكيد جزء من الصرف", "Partial payment confirmed")
    "CONFIRMED_UNPOSTED" -> hiltechText("مؤكد وبانتظار الترحيل", "Bank-confirmed, posting pending")
    "POSTED" -> hiltechText("تم الترحيل", "Posted")
    "ALLOCATION_CORRECTION_REQUIRED" -> hiltechText("يتطلب مراجعة تصحيح التخصيص", "Allocation correction review required")
    else -> hiltechText("غير متاح", "Unavailable")
}

@Composable
internal fun SupplierPaymentReview(
    client: ApprovalApiClient, approval: ApprovalRequestDto, device: String, operation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<SupplierPaymentDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row = client.supplierPaymentReview(approval.approvalRequestId, device).also { check(it.id == approval.subjectId) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { row = null; error = true }
    }
    fun send(input: ApprovalDecisionRequestDto) {
        busy = true
        pending = input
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
        SupplierPaymentTerms(it)
        SupplierField(hiltechText("سبب قرار التوقيع", "Sign-off decision reason"), reason, { reason = it }, 500, !busy && pending == null)
        if (pending == null) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { decision ->
                OutlinedButton(enabled = !busy && reason.isNotBlank(), onClick = { send(ApprovalDecisionRequestDto(operation(), decision, reason.trim())) }) {
                    Text(if (decision == "APPROVE") hiltechText("اعتماد تعليمة الصرف", "Sign off instruction") else hiltechText("رفض", "Reject"))
                }
            }
        }
    }
    if (error) {
        Text(hiltechText("تعذّر إكمال التوقيع.", "Could not complete sign-off."))
        OutlinedButton(enabled = !busy, onClick = { pending?.let(::send) ?: run { error = false; revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        if (pending != null) OutlinedButton(enabled = !busy, onClick = reauthenticate) { Text(hiltechText("تجديد التحقق", "Reauthenticate")) }
    }
}
