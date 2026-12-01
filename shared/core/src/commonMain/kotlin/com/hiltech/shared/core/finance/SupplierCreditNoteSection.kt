package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.approval.ApprovalDecisionRequestDto
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable internal data class SupplierCreditNoteSourceDto(
    val responseId:String,val payableJournalId:String,val poCode:String,val invoiceNumber:String,val currency:String,
    val unitCode:String,val promisedQuantity:String,val remainingQuantity:String,
)
@Serializable internal data class SupplierCreditNoteDto(
    val id:String,val responseId:String,val payableJournalId:String,val quantity:String,val currency:String,
    val netAmount:String,val taxAmount:String,val grossAmount:String,val reference:String,val lineReference:String,
    val state:String,val canRequestReview:Boolean=false,val reviewId:String?=null,
)
internal const val SUPPLIER_CREDIT_REVIEW="FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW"
@Serializable internal data class RequestSupplierCreditReviewDto(val operationId:String)
@Serializable internal data class SupplierCreditReviewDto(
    val id:String,val note:SupplierCreditNoteDto,val invoiceNumber:String,val poCode:String,val state:String,
)
@Serializable internal data class SupplierCreditNotePageDto(
    val organizationId:String,val sources:List<SupplierCreditNoteSourceDto>,val notes:List<SupplierCreditNoteDto>,
)
@Serializable internal data class RecordSupplierCreditNoteDto(
    val operationId:String,val responseId:String,val payableJournalId:String,val quantity:String,
    val netAmount:String,val taxAmount:String,val reference:String,val lineReference:String,
)

@Composable internal fun SupplierCreditNoteSection(api:FinancePaymentPreflightApiClient,org:String,device:String,newOperation:()->String) = key(org,device) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick={expanded=!expanded}) { Text(hiltechText("إشعارات المورد الدائنة","Supplier credit notes")) }
    if(expanded) CreditRegister(api,org,device,newOperation)
}

@Composable private fun CreditRegister(api:FinancePaymentPreflightApiClient,org:String,device:String,newOperation:()->String) {
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf<SupplierCreditNotePageDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<RecordSupplierCreditNoteDto?>(null) }
    var pendingReview by remember { mutableStateOf<Pair<String,String>?>(null) }
    var selected by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("") }
    var net by remember { mutableStateOf("") }
    var tax by remember { mutableStateOf("0") }
    var ref by remember { mutableStateOf("") }
    var line by remember { mutableStateOf("") }
    LaunchedEffect(revision) {
        try { page=api.supplierCreditNotes(org,device).also { check(it.organizationId==org) } }
        catch(c:CancellationException){throw c}
        catch(_:Exception){page=null;error=true}
    }
    fun submit(input:RecordSupplierCreditNoteDto) {
        pending=input;busy=true;error=false
        scope.launch {
            try {
                page=api.recordSupplierCreditNote(org,input,device).also { check(it.organizationId==org) }
                pending=null;quantity="";net="";tax="0";ref="";line=""
            } catch(c:CancellationException){throw c}
            catch(_:Exception){error=true}
            finally {busy=false}
        }
    }
    fun requestReview(input:Pair<String,String>) {
        pendingReview=input;busy=true;error=false
        scope.launch {
            try {
                val response=api.requestSupplierCreditReview(org,input.first,input.second,device)
                check(response.note.id==input.first)
                pendingReview=null;revision++
            } catch(c:CancellationException){throw c}
            catch(_:Exception){error=true}
            finally {busy=false}
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("تسجيل المستند لا يخصم من الذمة ولا يرحل قيدًا محاسبيًا.","Document intake does not reduce the payable or post a journal."))
        if(error) {
            Text(hiltechText("تعذر قراءة أو حفظ الإشعار.","Credit note unavailable."))
            OutlinedButton(enabled=!busy,onClick={pendingReview?.let(::requestReview)?:pending?.let(::submit)?:run{error=false;revision++}}){Text(hiltechText("إعادة المحاولة","Retry"))}
            if(pending!=null || pendingReview!=null) OutlinedButton(enabled=!busy,onClick={pending=null;pendingReview=null;error=false;revision++}){Text(hiltechText("تحديث المصدر","Reload source"))}
        }
        page?.let { p ->
            p.notes.forEach {
                CreditNoteTerms(it)
                if(it.canRequestReview) OutlinedButton(enabled=!busy && pending==null && pendingReview==null,
                    onClick={requestReview(it.id to newOperation())}) {Text(hiltechText("إرسال للاعتماد المستقل","Request independent review"))}
            }
            val enabled=!busy && pending==null && pendingReview==null
            HiltechRecordPicker(hiltechText("رد المورد والفاتورة الأصلية","Supplier response and original invoice"),selected,
                p.sources.map{HiltechRecordChoice(it.responseId,it.invoiceNumber,"${it.poCode} · ${it.remainingQuantity} ${it.unitCode}")},
                {selected=it},allowKnownReference=false,enabled=enabled)
            p.sources.singleOrNull{it.responseId==selected}?.let { source ->
                HiltechKeyValue(hiltechText("الكمية المتبقية","Remaining quantity"),"${source.remainingQuantity} ${source.unitCode}")
                CreditField(hiltechText("الكمية","Quantity"),quantity,{quantity=it},enabled,21)
                CreditField(hiltechText("الصافي","Net amount")+" · "+source.currency,net,{net=it},enabled,25)
                CreditField(hiltechText("الضريبة الفعلية بالمستند","Document tax")+" · "+source.currency,tax,{tax=it},enabled,25)
                CreditField(hiltechText("رقم الإشعار الدائن","Credit note reference"),ref,{ref=it},enabled,180)
                CreditField(hiltechText("بند الإشعار","Credit note line"),line,{line=it},enabled,100)
                val decimal=Regex("""[0-9]{1,18}(\.[0-9]{1,6})?""")
                val valid=listOf(quantity,net,tax).all{decimal.matches(it.trim())} &&
                    quantity.any{it in '1'..'9'} && net.any{it in '1'..'9'}
                OutlinedButton(enabled=enabled && valid && ref.trim().length>=3 && line.isNotBlank(),onClick={
                    submit(RecordSupplierCreditNoteDto(newOperation(),source.responseId,source.payableJournalId,
                        quantity.trim(),net.trim(),tax.trim(),ref.trim(),line.trim()))
                }) {Text(hiltechText("تسجيل للمراجعة المحاسبية","Record for accounting review"))}
            }
        }
    }
}
@Composable private fun CreditField(label:String,value:String,change:(String)->Unit,enabled:Boolean,max:Int) {
    OutlinedTextField(value,{change(it.take(max))},modifier=Modifier.fillMaxWidth(),enabled=enabled,label={Text(label)})
}

@Composable private fun CreditNoteTerms(note:SupplierCreditNoteDto) {
    HiltechKeyValue(hiltechText("الإشعار الدائن","Credit note"),"${note.reference}/${note.lineReference}")
    HiltechKeyValue(hiltechText("الكمية","Quantity"),note.quantity)
    HiltechKeyValue(hiltechText("الصافي","Net"),"${note.netAmount} ${note.currency}")
    HiltechKeyValue(hiltechText("الضريبة","Tax"),"${note.taxAmount} ${note.currency}")
    HiltechKeyValue(hiltechText("الإجمالي","Gross"),"${note.grossAmount} ${note.currency}")
    Text(when(note.state){
        "APPROVED_UNPOSTED"->hiltechText("معتمد — لم يرحل","Approved — unposted")
        "PENDING"->hiltechText("بانتظار الاعتماد","Pending review")
        "REJECTED"->hiltechText("مرفوض","Rejected")
        "ACCOUNTING_REVIEW_REQUIRED"->hiltechText("مراجعة مطلوبة","Review required")
        else->note.state
    })
}
@Composable
internal fun SupplierCreditReview(
    client: ApprovalApiClient, approval: ApprovalRequestDto, device: String, operation: () -> String,
    reauthenticate: () -> Unit, recorded: (String) -> Unit,
) = key(approval.approvalRequestId) {
    val scope = rememberCoroutineScope()
    var row by remember { mutableStateOf<SupplierCreditReviewDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reason by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(revision) {
        try {
            row = client.supplierCreditReview(approval.approvalRequestId, device).also { check(it.id == approval.subjectId) }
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
        HiltechKeyValue(hiltechText("الفاتورة الأصلية","Original invoice"),it.invoiceNumber)
        HiltechKeyValue(hiltechText("أمر الشراء","Purchase order"),it.poCode)
        CreditNoteTerms(it.note)
        Text(hiltechText("الاعتماد لا يرحل قيدًا أو يخصم من الذمة.","Approval does not post a journal or reduce the payable."))
        CreditField(hiltechText("سبب القرار", "Decision reason"), reason, { reason = it }, !busy && pending == null, 500)
        if (pending == null) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { decision ->
                OutlinedButton(enabled = !busy && reason.isNotBlank(), onClick = { send(ApprovalDecisionRequestDto(operation(), decision, reason.trim())) }) {
                    Text(if (decision == "APPROVE") hiltechText("اعتماد الإشعار الدائن", "Approve credit note") else hiltechText("رفض", "Reject"))
                }
            }
        }
    }
    if (error) {
        Text(hiltechText("تعذّر إكمال الاعتماد.", "Could not complete review."))
        OutlinedButton(enabled = !busy, onClick = { pending?.let(::send) ?: run { error = false; revision++ } }) {
            Text(hiltechText("إعادة المحاولة", "Retry"))
        }
        if (pending != null) OutlinedButton(enabled = !busy, onClick = reauthenticate) { Text(hiltechText("تجديد التحقق", "Reauthenticate")) }
    }
}
