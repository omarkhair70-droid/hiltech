package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.fillMaxWidth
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
    val state:String,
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
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("تسجيل المستند لا يخصم من الذمة ولا يرحل قيدًا محاسبيًا.","Document intake does not reduce the payable or post a journal."))
        if(error) {
            Text(hiltechText("تعذر قراءة أو حفظ الإشعار.","Credit note unavailable."))
            OutlinedButton(enabled=!busy,onClick={pending?.let(::submit)?:run{error=false;revision++}}){Text(hiltechText("إعادة المحاولة","Retry"))}
            if(pending!=null) OutlinedButton(enabled=!busy,onClick={pending=null;error=false;revision++}){Text(hiltechText("تحديث المصدر","Reload source"))}
        }
        page?.let { p ->
            p.notes.forEach {
                HiltechKeyValue(hiltechText("إشعار دائن — مراجعة مطلوبة","Credit note — review required"),"${it.reference}/${it.lineReference} · ${it.grossAmount} ${it.currency}")
            }
            val enabled=!busy && pending==null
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
