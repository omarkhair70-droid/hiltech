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

internal const val SUPPLIER_COMMERCIAL_CLAIM_REVIEW = "FINANCE_SUPPLIER_COMMERCIAL_CLAIM"


@Serializable internal data class SupplierClaimDraftDto(
    val operationId: String, val reversalId: String, val action: String, val periodId: String, val accountId: String,
    val bankLineId: String? = null, val amount: String, val documentReference: String, val documentOn: String, val reason: String,
)
@Serializable internal data class SupplierDispatchLossDraftDto(
    val operationId: String, val responseId: String, val periodId: String, val accountId: String,
    val documentReference: String, val documentOn: String, val reason: String,
)
@Serializable internal data class SupplierDispatchLossChoiceDto(
    val responseId: String, val supplier: String, val supplierReference: String, val itemName: String,
    val quantity: String, val unit: String, val currency: String, val carryingAmount: String,
    val dispatchedOn: String, val earliestDocumentOn: String,
)
@Serializable internal data class PostSupplierClaimDto(val operationId: String)
@Serializable internal data class SupplierClaimCorrectionDto(
    val operationId: String, val periodId: String, val documentReference: String, val documentOn: String, val reason: String,
)
@Serializable internal data class SupplierClaimSourceDto(
    val reversalId: String, val supplier: String, val creditReference: String, val currency: String,
    val available: String, val openedOn: String, val recognized: Boolean, val sourceAccount: String,
)
@Serializable internal data class SupplierClaimAccountDto(
    val id: String, val code: String, val name: String, val kind: String, val currency: String? = null,
)
@Serializable internal data class SupplierClaimBankCreditDto(
    val id: String, val accountId: String, val reference: String, val date: String, val currency: String, val available: String,
)
@Serializable internal data class SupplierClaimRowDto(
    val id: String, val reversalId: String? = null, val action: String, val supplier: String, val creditReference: String,
    val currency: String, val amount: String, val debitAccount: String, val creditAccount: String,
    val bankReference: String? = null, val period: String, val documentReference: String, val documentOn: String, val reason: String,
    val state: String, val canPost: Boolean, val journalId: String? = null, val canCorrect: Boolean = false,
    val dispatchResponseId: String? = null, val quantity: String? = null, val unit: String? = null,
    val originalLossId: String? = null, val canReverseLoss: Boolean = false,
)
@Serializable internal data class SupplierClaimPageDto(
    val organizationId: String, val canPrepare: Boolean, val sources: List<SupplierClaimSourceDto>,
    val accounts: List<SupplierClaimAccountDto>, val bankCredits: List<SupplierClaimBankCreditDto>,
    val periods: List<SupplierCreditPeriodDto>, val rows: List<SupplierClaimRowDto>,
    val dispatchLosses: List<SupplierDispatchLossChoiceDto> = emptyList(),
)

@Composable
internal fun SupplierClaimSection(
    api: FinancePaymentPreflightApiClient, org: String, device: String, newOperation: () -> String,
) = key(org, device) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }) {
        Text(hiltechText("مستحقاتنا عند الموردين", "Supplier receivables and refunds"))
    }
    if (expanded) SupplierClaimRegister(api, org, device, newOperation)
}

@Composable
private fun SupplierClaimRegister(
    api: FinancePaymentPreflightApiClient, org: String, device: String, newOperation: () -> String,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<SupplierClaimPageDto?>(null) }
    var selected by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var retry by remember { mutableStateOf<(suspend () -> SupplierClaimRowDto)?>(null) }
    val editable = !busy && retry == null
    LaunchedEffect(revision) {
        try {
            page = api.supplierClaims(org, device)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            page = null
            failed = true
        }
    }
    fun submit(command: suspend () -> SupplierClaimRowDto) {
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
            Text(hiltechText("تعذّر تحديث المطالبة. راجع المستند والفترة والاعتماد.", "The claim could not be updated. Check the document, period and approval."))
            OutlinedButton(enabled = !busy, onClick = { retry?.let(::submit) ?: run { failed = false; revision++ } }) {
                Text(hiltechText("إعادة المحاولة", "Retry"))
            }
            if (retry != null) OutlinedButton(enabled = !busy, onClick = { retry = null; failed = false; revision++ }) {
                Text(hiltechText("تحديث السجل", "Reload register"))
            }
        }
        page?.let { current ->
            HiltechRecordPicker(hiltechText("طلبات المطالبة", "Claim requests"), selected,
                current.rows.map { HiltechRecordChoice(it.id, it.supplier, it.documentReference) },
                { selected = it }, allowKnownReference = false, enabled = editable)
            current.rows.singleOrNull { it.id == selected }?.let { row ->
                ClaimTerms(row)
                val refund = row.journalId
                if (row.canCorrect && refund!=null) key(refund) {
                    ClaimCorrectionForm(current.periods,editable,newOperation) { input ->
                        submit { api.correctSupplierRefund(org,refund,input,device) }
                    }
                }
                if (row.canReverseLoss && refund!=null) key(refund) {
                    ClaimCorrectionForm(current.periods,editable,newOperation,dispatchLoss=true) { input ->
                        submit { api.reverseSupplierDispatchLoss(org,refund,input,device) }
                    }
                }
                if (row.canPost) OutlinedButton(enabled = editable, onClick = {
                    val operation = newOperation()
                    submit { api.postSupplierClaim(org, row.id, operation, device) }
                }) { Text(hiltechText("ترحيل القيد المعتمد", "Post approved journal")) }
            }
            if (current.canPrepare && current.dispatchLosses.isNotEmpty()) {
                DispatchLossForm(current,editable,newOperation) { input ->
                    submit { api.prepareSupplierDispatchLoss(org,input,device) }
                }
            }
            if (current.canPrepare && current.sources.isNotEmpty()) {
                OutlinedButton(enabled = editable, onClick = { editing = !editing }) {
                    Text(hiltechText("إعداد مطالبة أو تسوية", "Prepare claim or settlement"))
                }
                if (editing) ClaimDraft(current, editable, newOperation) { input ->
                    submit { api.prepareSupplierClaim(org, input, device) }
                }
            } else if (current.canPrepare) {
                Text(hiltechText("لا توجد أرصدة مقاصة مؤهلة لإثبات مستحق على المورد.", "No clearing balances are available for supplier receivable recognition."))
            }
        }
    }
}


@Composable
private fun ClaimDraft(
    page: SupplierClaimPageDto, editable: Boolean, newOperation: () -> String, submit: (SupplierClaimDraftDto) -> Unit,
) {
    var selected by remember { mutableStateOf("") }
    val source = page.sources.singleOrNull { it.reversalId == selected }
    HiltechRecordPicker(hiltechText("مرتجع المورد", "Supplier return"), selected,
        page.sources.map { HiltechRecordChoice(it.reversalId, "${it.supplier} · ${it.creditReference}", "${it.available} ${it.currency}") },
        { selected = it }, allowKnownReference = false, enabled = editable)
    if (source == null) return
    key(source.reversalId,source.recognized) {
        val availableActions = if (source.recognized) listOf("REFUND","WRITE_OFF") else listOf("RECOGNIZE")
        var action by remember { mutableStateOf(availableActions.first()) }
        HiltechRecordPicker(hiltechText("الإجراء المحاسبي","Accounting action"),action,
            availableActions.map { HiltechRecordChoice(it,claimActionLabel(it)) }, { action = it },allowKnownReference=false,enabled=editable)
        key(action) { ClaimTermsDraft(page,source,action,editable,newOperation,submit) }
    }
}

@Composable
private fun ClaimTermsDraft(
    page: SupplierClaimPageDto, source: SupplierClaimSourceDto, action: String, editable: Boolean,
    newOperation: () -> String, submit: (SupplierClaimDraftDto) -> Unit,
) {
    var accountId by remember { mutableStateOf("") }
    var bankId by remember { mutableStateOf("") }
    var periodId by remember { mutableStateOf("") }
    var date by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf(if(action=="RECOGNIZE") source.available else "") }
    val bankCredits = page.bankCredits.filter { it.currency==source.currency && it.date>=source.openedOn }
    val bank = bankCredits.singleOrNull { it.id==bankId }
    val kind = if(action=="RECOGNIZE") "SUPPLIER_RECEIVABLE" else "EXPENSE"
    val accounts = page.accounts.filter { it.kind==kind && (it.currency==null || it.currency==source.currency) }
    val period = page.periods.singleOrNull { it.id==periodId }
    val validDate = period!=null && date>=source.openedOn && date>=period.from && date<=period.through &&
        (bank==null || date>=bank.date)
    HiltechKeyValue(hiltechText("الرصيد المتاح", "Available amount"), "${source.available} ${source.currency}")
    HiltechKeyValue(hiltechText("الحساب الدائن","Credit account"),source.sourceAccount)
    if(action=="REFUND") {
        HiltechRecordPicker(hiltechText("رد وارد في كشف البنك","Imported bank credit"),bankId,
            bankCredits.map { HiltechRecordChoice(it.id,"${it.reference} · ${it.date}","${it.available} ${it.currency}") },
            { bankId=it },allowKnownReference=false,enabled=editable)
    } else {
        HiltechRecordPicker(hiltechText("حساب المدين المعتمد","Approved debit account"),accountId,
            accounts.map { HiltechRecordChoice(it.id,"${it.code} ${it.name}") },
            { accountId=it },allowKnownReference=false,enabled=editable)
    }
    if(action!="RECOGNIZE") ClaimField(hiltechText("المبلغ","Amount"),amount,{ amount=it },25,editable)
    HiltechRecordPicker(hiltechText("الفترة المفتوحة","Open fiscal period"),periodId,
        page.periods.map { HiltechRecordChoice(it.id,"${it.from} – ${it.through}") },
        {periodId=it},allowKnownReference=false,enabled=editable)
    HiltechDateField(hiltechText("تاريخ المستند","Document date"),date,{date=it},optional=false,enabled=editable)
    ClaimField(hiltechText("مرجع المستند المؤيد","Supporting document reference"),reference,{reference=it},180,editable)
    ClaimField(hiltechText("سبب المعالجة المحاسبية","Accounting treatment reason"),reason,{reason=it},500,editable)
    val hasAccount = if(action=="REFUND") bank!=null else accounts.any { it.id==accountId }
    OutlinedButton(enabled=editable && hasAccount && validDate && settlementCanonicalAmount(amount.trim())!=null &&
        reference.trim().length>=3 && reason.trim().length>=8, onClick={
            submit(SupplierClaimDraftDto(newOperation(),source.reversalId,action,periodId,bank?.accountId ?: accountId,
                bank?.id,amount.trim(),reference.trim(),date,reason.trim()))
        }) { Text(hiltechText("إرسال للاعتماد","Send for approval")) }
}

@Composable
private fun DispatchLossForm(
    page: SupplierClaimPageDto, editable: Boolean, newOperation: () -> String, submit: (SupplierDispatchLossDraftDto) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var responseId by remember { mutableStateOf("") }
    OutlinedButton(enabled=editable,onClick={open=!open}) {
        Text(hiltechText("إثبات خسارة مرتجع","Record supplier dispatch loss"))
    }
    if (!open) return
    val choice=page.dispatchLosses.singleOrNull { it.responseId==responseId }
    HiltechRecordPicker(hiltechText("كمية رفضها المورد","Refused dispatch quantity"),responseId,
        page.dispatchLosses.map { HiltechRecordChoice(it.responseId,"${it.supplier} · ${it.itemName}","${it.quantity} ${it.unit}") },
        {responseId=it},allowKnownReference=false,enabled=editable)
    if (choice==null) return
    key(choice.responseId) {
        var accountId by remember { mutableStateOf("") }
        var periodId by remember { mutableStateOf("") }
        var date by remember { mutableStateOf("") }
        var reference by remember { mutableStateOf("") }
        var reason by remember { mutableStateOf("") }
        val accounts=page.accounts.filter { it.kind=="EXPENSE" && (it.currency==null || it.currency==choice.currency) }
        val periods=page.periods.filter { choice.dispatchedOn>=it.from && choice.dispatchedOn<=it.through }
        val period=periods.singleOrNull { it.id==periodId }
        HiltechKeyValue(hiltechText("مرجع رد المورد","Supplier reply reference"),choice.supplierReference)
        HiltechKeyValue(hiltechText("القيمة الدفترية للكمية","Carrying cost of the quantity"),"${choice.carryingAmount} ${choice.currency}")
        HiltechRecordPicker(hiltechText("حساب المصروف المعتمد","Approved expense account"),accountId,
            accounts.map { HiltechRecordChoice(it.id,"${it.code} ${it.name}") },{accountId=it},allowKnownReference=false,enabled=editable)
        HiltechRecordPicker(hiltechText("الفترة المفتوحة","Open fiscal period"),periodId,
            periods.map { HiltechRecordChoice(it.id,"${it.from} – ${it.through}") },{periodId=it},allowKnownReference=false,enabled=editable)
        HiltechDateField(hiltechText("تاريخ اعتماد إثبات الخسارة","Loss documentation date"),date,{date=it},optional=false,enabled=editable)
        ClaimField(hiltechText("مرجع مستند تأكيد تعذر الاسترداد","Reference confirming the quantity is irrecoverable"),
            reference,{reference=it},180,editable)
        ClaimField(hiltechText("تفاصيل سبب الخسارة","Reason the quantity is irrecoverable"),reason,{reason=it},500,editable)
        OutlinedButton(enabled=editable && period!=null && date>=choice.earliestDocumentOn && date>=period.from && date<=period.through
            && accounts.any{it.id==accountId} && reference.trim().length>=3 && reason.trim().length>=8, onClick={
                submit(SupplierDispatchLossDraftDto(newOperation(),choice.responseId,periodId,accountId,reference.trim(),date,reason.trim()))
            }) { Text(hiltechText("إرسال خسارة المرتجع للاعتماد","Send dispatch loss for approval")) }
    }
}

@Composable
private fun ClaimCorrectionForm(
    periods: List<SupplierCreditPeriodDto>, editable: Boolean, newOperation: () -> String,
    dispatchLoss: Boolean = false, submit: (SupplierClaimCorrectionDto) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(enabled=editable,onClick={open=!open}) {
        Text(if(dispatchLoss) hiltechText("طلب عكس خسارة المرتجع","Request dispatch loss reversal")
            else hiltechText("تصحيح مطابقة رد المورد","Correct supplier refund match"))
    }
    if (!open) return
    var periodId by remember { mutableStateOf("") }
    var date by remember { mutableStateOf("") }
    var reference by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    val period = periods.singleOrNull { it.id==periodId }
    HiltechRecordPicker(hiltechText("الفترة المفتوحة","Open fiscal period"),periodId,
        periods.map { HiltechRecordChoice(it.id,"${it.from} – ${it.through}") },
        {periodId=it},allowKnownReference=false,enabled=editable)
    HiltechDateField(hiltechText("تاريخ مستند التصحيح","Correction document date"),date,{date=it},optional=false,enabled=editable)
    ClaimField(hiltechText("مرجع التصحيح","Correction reference"),reference,{reference=it},180,editable)
    ClaimField(if(dispatchLoss) hiltechText("سبب عكس الخسارة بالكامل","Reason for reversing the entire loss")
        else hiltechText("سبب خطأ المطابقة","Reason for correcting the match"),reason,{reason=it},500,editable)
    OutlinedButton(enabled=editable && period!=null && date>=period.from && date<=period.through &&
        reference.trim().length>=3 && reason.trim().length>=8, onClick={
            submit(SupplierClaimCorrectionDto(newOperation(),periodId,reference.trim(),date,reason.trim()))
        }) { Text(hiltechText("إرسال التصحيح للاعتماد","Send correction for approval")) }
}

@Composable
internal fun ClaimTerms(row: SupplierClaimRowDto) {
    HiltechKeyValue(hiltechText("الإجراء", "Action"), claimActionLabel(row.action))
    HiltechKeyValue(
        if (row.action in setOf("DISPATCH_LOSS","VOID_LOSS")) hiltechText("رد المورد على المرتجع","Supplier dispatch reply")
        else hiltechText("الإشعار الأصلي","Original credit"),
        "${row.supplier} · ${row.creditReference}",
    )
    row.quantity?.let { HiltechKeyValue(hiltechText("الكمية المعتمدة","Approved quantity"),"$it ${row.unit.orEmpty()}") }
    row.originalLossId?.let { HiltechKeyValue(hiltechText("قيد الخسارة الأصلي","Original loss journal"),it) }
    HiltechKeyValue(hiltechText("المستند المؤيد", "Supporting document"), "${row.documentReference} · ${row.documentOn}")
    HiltechKeyValue(hiltechText("الفترة المحاسبية", "Fiscal period"), row.period)
    HiltechKeyValue(hiltechText("حساب المدين والمبلغ", "Debit account and amount"), "${row.debitAccount} · ${row.amount} ${row.currency}")
    row.bankReference?.let { HiltechKeyValue(hiltechText("رقم الحركة البنكية","Bank transaction"),it) }
    HiltechKeyValue(hiltechText("حساب الدائن", "Credit account"), row.creditAccount)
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
private fun claimActionLabel(action: String) = when (action) {
    "RECOGNIZE" -> hiltechText("إثبات مستحق من المورد", "Recognize supplier receivable")
    "REFUND" -> hiltechText("مطابقة رد من المورد", "Match supplier refund")
    "WRITE_OFF" -> hiltechText("شطب مبلغ مستحق", "Write off receivable")
    "DISPATCH_LOSS" -> hiltechText("خسارة مرتجع مورد", "Supplier dispatch loss")
    "VOID_LOSS" -> hiltechText("عكس خسارة مرتجع مورد", "Supplier dispatch loss reversal")
    "VOID_REFUND" -> hiltechText("عكس مطابقة رد المورد", "Reverse supplier refund match")
    else -> hiltechText("إجراء غير متاح", "Unavailable action")
}

@Composable
private fun ClaimField(label: String, value: String, change: (String) -> Unit, limit: Int, enabled: Boolean) {
    OutlinedTextField(value, { change(it.filterNot(Char::isISOControl).take(limit)) }, Modifier.fillMaxWidth(),
        label = { Text(label) }, enabled = enabled)
}

@Composable
internal fun SupplierClaimReview(
    api: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<SupplierClaimRowDto?>(null) }
    var reason by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var retry by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row = api.supplierClaimReview(approval.approvalRequestId, device).also {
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
        ClaimTerms(it)
        ClaimField(hiltechText("سبب القرار", "Decision reason"), reason, { reason = it }, 500, !busy && retry == null)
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
        Text(hiltechText("تعذّر إتمام مراجعة المطالبة.", "The claim review could not be completed."))
        OutlinedButton(enabled = !busy, onClick = { retry?.let(::submit) ?: run { failed = false; revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        OutlinedButton(enabled = !busy, onClick = reauthenticate) {
            Text(hiltechText("تسجيل الدخول من جديد", "Sign in again"))
        }
    }
}
