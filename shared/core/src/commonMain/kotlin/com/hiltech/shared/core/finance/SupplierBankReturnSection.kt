package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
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

internal const val SUPPLIER_BANK_RETURN_REVIEW = "FINANCE_SUPPLIER_PAYMENT_RETURN"

@Serializable internal data class SupplierBankReturnDraftDto(
    val operationId:String,val eventId:String,val bankLineId:String,val amount:String,val reason:String,
)
@Serializable internal data class SupplierBankReturnCorrectionDto(
    val operationId:String,val originalReturnId:String,val amount:String,val reason:String,
)
@Serializable internal data class SupplierBankDebitDto(
    val id:String,val bank:String,val supplier:String,val reference:String,val currency:String,val bookedOn:String,val remaining:String,
)
@Serializable internal data class SupplierBankCreditDto(
    val id:String,val bank:String,val reference:String,val currency:String,val bookedOn:String,val remaining:String,
)
@Serializable internal data class SupplierBankReturnDto(
    val id:String,val supplier:String,val originalReference:String,val returnReference:String,val returnDate:String,
    val amount:String,val currency:String,val reason:String,val state:String,val canPost:Boolean,val journalId:String?=null,
    val correctionOf:String?=null,val correctionAvailable:String?=null,
)
@Serializable internal data class SupplierBankReturnPageDto(
    val organizationId:String,val debits:List<SupplierBankDebitDto>,val credits:List<SupplierBankCreditDto>,
    val periods:List<SupplierCreditPeriodDto>,val rows:List<SupplierBankReturnDto>,
)

@Composable internal fun SupplierBankReturnSection(
    api:FinancePaymentPreflightApiClient,org:String,device:String,newOperation:()->String,
)=key(org,device) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick={expanded=!expanded}) { Text(hiltechText("دفعات ردها البنك","Returned supplier payments")) }
    if(expanded) SupplierBankReturnRegister(api,org,device,newOperation)
}

@Composable private fun SupplierBankReturnRegister(
    api:FinancePaymentPreflightApiClient,org:String,device:String,newOperation:()->String,
) {
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf<SupplierBankReturnPageDto?>(null) }
    var save by remember { mutableStateOf<(suspend ()->SupplierBankReturnDto)?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf(false) }
    val editable=!busy && save==null
    LaunchedEffect(revision) {
        try { page=api.supplierBankReturns(org,device).also { check(it.organizationId==org) } }
        catch(c:CancellationException){throw c}
        catch(_:Exception){page=null;error=true}
    }
    fun submit(action:suspend ()->SupplierBankReturnDto) {
        save=action
        busy=true
        error=false
        scope.launch {
            try {
                selected=action().id
                save=null
                draft=false
                revision++
            } catch(c:CancellationException){throw c}
            catch(_:Exception){error=true}
            finally {busy=false}
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        if(error) {
            Text(hiltechText("تعذّر تحديث سجل رد الدفعات.","Could not update returned payments."))
            OutlinedButton(enabled=!busy,onClick={save?.let(::submit)?:run{error=false;revision++}}) {
                Text(hiltechText("إعادة المحاولة","Retry"))
            }
            if(save!=null) OutlinedButton(enabled=!busy,onClick={save=null;error=false;revision++}) {
                Text(hiltechText("تحديث المصدر","Reload source"))
            }
        }
        page?.let { current ->
            HiltechRecordPicker(hiltechText("سجل الدفعات المرتدة","Returned payment register"),selected,
                current.rows.map { HiltechRecordChoice(it.id,it.supplier,it.returnReference) },{selected=it},
                allowKnownReference=false,enabled=editable)
            current.rows.singleOrNull { it.id==selected }?.let { row ->
                key(row.id,row.state) {
                    BankReturnTerms(row)
                    if (row.journalId != null && row.correctionAvailable != null && row.correctionOf == null) {
                        BankReturnCorrectionForm(row, editable) { amount, reason ->
                            val input = SupplierBankReturnCorrectionDto(newOperation(), row.journalId, amount, reason)
                            submit { api.prepareSupplierBankReturnCorrection(org, input, device) }
                        }
                    }
                    if(row.canPost) {
                        var period by remember { mutableStateOf("") }
                        HiltechRecordPicker(hiltechText("الفترة المفتوحة","Open accounting period"),period,
                            current.periods.map { HiltechRecordChoice(it.id,"${it.from} – ${it.through}") },
                            {period=it},allowKnownReference=false,enabled=editable)
                        OutlinedButton(enabled=editable && current.periods.any{it.id==period},onClick={
                            val input=PostSupplierCreditDto(newOperation(),period)
                            submit { api.postSupplierBankReturn(org,row.id,input,device).also { check(it.id==row.id && it.journalId!=null) } }
                        }) {Text(if (row.correctionOf == null) hiltechText("ترحيل رد الدفعة","Post returned payment")
                            else hiltechText("ترحيل التصحيح","Post match correction"))}
                    }
                }
            }
            OutlinedButton(enabled=editable && current.debits.isNotEmpty(),onClick={draft=!draft}) {
                Text(hiltechText("إعداد رد دفعة","Prepare returned payment"))
            }
            if(draft) BankReturnDraft(current,editable) { debit,credit,amount,reason ->
                val input=SupplierBankReturnDraftDto(newOperation(),debit,credit,amount,reason)
                submit { api.prepareSupplierBankReturn(org,input,device) }
            }
        }
    }
}

@Composable private fun BankReturnDraft(page:SupplierBankReturnPageDto,editable:Boolean,
    submit:(String,String,String,String)->Unit) {
    var debit by remember { mutableStateOf("") }
    var credit by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    val origin=page.debits.singleOrNull { it.id==debit }
    val compatible=page.credits.filter { origin!=null && it.bank==origin.bank && it.currency==origin.currency && it.bookedOn>=origin.bookedOn }
    HiltechRecordPicker(hiltechText("دفعة المورد الأصلية","Original supplier debit"),debit,
        page.debits.map{HiltechRecordChoice(it.id,it.supplier,"${it.reference} · ${it.remaining} ${it.currency}")},
        {debit=it;credit=""},allowKnownReference=false,enabled=editable)
    HiltechRecordPicker(hiltechText("حركة البنك الدائنة","Imported bank credit"),credit,
        compatible.map{HiltechRecordChoice(it.id,it.reference,"${it.bookedOn} · ${it.remaining} ${it.currency}")},
        {credit=it},allowKnownReference=false,enabled=editable)
    BankReturnField(hiltechText("المبلغ المرتد","Returned amount"),amount,{amount=it},25,editable)
    BankReturnField(hiltechText("مرجع رد الدفعة","Return reason or reference"),reason,{reason=it},180,editable)
    val valid=settlementCanonicalAmount(amount.trim())!=null
    OutlinedButton(enabled=editable && origin!=null && compatible.any{it.id==credit} && valid && reason.trim().length>=8,
        onClick={submit(debit,credit,amount.trim(),reason.trim())}) {
        Text(hiltechText("إرسال للاعتماد المستقل","Send for independent approval"))
    }
}

@Composable private fun BankReturnField(label:String,value:String,change:(String)->Unit,max:Int,enabled:Boolean) {
    OutlinedTextField(value,{change(it.take(max))},Modifier.fillMaxWidth(),enabled=enabled,label={Text(label)})
}

@Composable private fun BankReturnCorrectionForm(row: SupplierBankReturnDto, editable: Boolean, submit: (String, String) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    var amount by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    OutlinedButton(enabled = editable, onClick = { opened = !opened }) {
        Text(hiltechText("تصحيح مطابقة رد البنك", "Correct the bank return match"))
    }
    if (opened) {
        HiltechKeyValue(hiltechText("الحد المتاح للتصحيح", "Available to correct"), "${row.correctionAvailable} ${row.currency}")
        BankReturnField(hiltechText("مبلغ التصحيح", "Correction amount"), amount, { amount = it }, 25, editable)
        BankReturnField(hiltechText("سبب التصحيح", "Correction reason"), reason, { reason = it }, 180, editable)
        OutlinedButton(enabled = editable && settlementCanonicalAmount(amount.trim()) != null && reason.trim().length >= 8,
            onClick = { submit(amount.trim(), reason.trim()) }) {
            Text(hiltechText("إرسال التصحيح للاعتماد", "Request correction approval"))
        }
    }
}

@Composable private fun BankReturnTerms(row:SupplierBankReturnDto) {
    HiltechKeyValue(hiltechText("المورد","Supplier"),row.supplier)
    HiltechKeyValue(hiltechText("خصم البنك الأصلي","Original bank debit"),row.originalReference)
    HiltechKeyValue(hiltechText("حركة رد البنك","Bank return credit"),"${row.returnReference} · ${row.returnDate}")
    HiltechKeyValue(if (row.correctionOf == null) hiltechText("المبلغ الذي رده البنك","Returned amount")
        else hiltechText("مبلغ تصحيح المطابقة","Match correction amount"),"${row.amount} ${row.currency}")
    HiltechKeyValue(if (row.correctionOf == null) hiltechText("مرجع الرد","Return reference")
        else hiltechText("سبب التصحيح","Correction reason"),row.reason)
    if (row.correctionOf != null) Text(hiltechText("التصحيح يعكس مطابقة البنك والذمة مع الاحتفاظ بالحركة الأصلية.",
        "The correction reverses the bank match and payable effect and retains the original entry."))
    Text(when(row.state) {
        "POSTED"->if (row.correctionOf == null) hiltechText("مرحّل ومضاف إلى رصيد ذمة المورد","Posted and restored to the supplier payable")
            else hiltechText("تم ترحيل تصحيح المطابقة","Match correction posted")
        "APPROVED"->hiltechText("معتمد وبانتظار الترحيل","Approved, awaiting posting")
        "PENDING"->hiltechText("بانتظار الاعتماد","Awaiting approval")
        "REJECTED"->hiltechText("مرفوض","Rejected")
        else->hiltechText("غير متاح","Unavailable")
    })
}

@Composable internal fun SupplierBankReturnReview(
    api:ApprovalApiClient,approval:ApprovalRequestDto,device:String,newOperation:()->String,
    reauthenticate:()->Unit,recorded:(String)->Unit,
)=key(approval.approvalRequestId) {
    val scope=rememberCoroutineScope()
    var row by remember { mutableStateOf<SupplierBankReturnDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(attempt) {
        try { row=api.supplierBankReturnReview(approval.approvalRequestId,device).also { check(it.id==approval.subjectId) } }
        catch(c:CancellationException){throw c}
        catch(_:Exception){failed=true}
    }
    fun submit(input:ApprovalDecisionRequestDto) {
        pending=input;busy=true;failed=false
        scope.launch {
            try {
                val r=api.decide(approval.approvalRequestId,input,device)
                check(r.approvalRequestId==approval.approvalRequestId)
                pending=null
                recorded(r.state)
            } catch(c:CancellationException){throw c}
            catch(_:Exception){failed=true}
            finally {busy=false}
        }
    }
    row?.let {
        BankReturnTerms(it)
        BankReturnField(hiltechText("سبب القرار","Decision reason"),reason,{reason=it},500,!busy && pending==null)
        if(pending==null) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE","REJECT").forEach { decision ->
                OutlinedButton(enabled=!busy && reason.isNotBlank(),
                    onClick={submit(ApprovalDecisionRequestDto(newOperation(),decision,reason.trim()))}) {
                    Text(if(decision=="APPROVE")hiltechText("اعتماد رد الدفعة","Approve payment return") else hiltechText("رفض","Reject"))
                }
            }
        }
    }
    if(failed) {
        Text(hiltechText("تعذّر إكمال مراجعة الدفعة.","Could not review the returned payment."))
        OutlinedButton(enabled=!busy,onClick={pending?.let(::submit)?:run{failed=false;attempt++}}) {
            Text(hiltechText("إعادة المحاولة","Retry"))
        }
        if(pending!=null) OutlinedButton(enabled=!busy,onClick=reauthenticate) { Text(hiltechText("تجديد التحقق","Reauthenticate")) }
    }
}
