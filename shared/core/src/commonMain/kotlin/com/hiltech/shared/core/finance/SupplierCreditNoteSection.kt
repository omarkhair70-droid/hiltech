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
import com.hiltech.shared.core.design.ProtectedDocumentPageViewer
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.procurement.ServiceSelectedFile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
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
    val canAttachProof:Boolean=false,val evidenceId:String?=null,
    val postingState:String?=null,val posting:SupplierCreditPostingDto?=null,
    val revisesId:String?=null,val supersededBy:String?=null,val revisionReason:String?=null,val canRevise:Boolean=false,
)
internal const val SUPPLIER_CREDIT_REVIEW="FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW"
@Serializable internal data class RequestSupplierCreditReviewDto(val operationId:String,val evidenceId:String)
@Serializable internal data class SupplierCreditProofPageDto(val reviewId:String,val evidenceId:String,val index:Int,val pageCount:Int,val pngBase64:String)
@Serializable internal data class SupplierCreditReviewDto(
    val id:String,val note:SupplierCreditNoteDto,val invoiceNumber:String,val poCode:String,val state:String,val evidenceId:String?=null,
)
@Serializable internal data class SupplierCreditNotePageDto(
    val organizationId:String,val sources:List<SupplierCreditNoteSourceDto>,val notes:List<SupplierCreditNoteDto>,
    val postingPeriods:List<SupplierCreditPeriodDto> = emptyList(),
)
@Serializable internal data class SupplierCreditPeriodDto(val id:String,val from:String,val through:String)
@Serializable internal data class PostSupplierCreditDto(val operationId:String,val periodId:String)
@Serializable internal data class SupplierCreditPostingDto(
    val id:String,val noteId:String,val periodId:String,val payableJournalId:String,val currency:String,
    val inventoryCredit:String,val taxCredit:String,val payableDebit:String,
)
@Serializable internal data class RecordSupplierCreditNoteDto(
    val operationId:String,val responseId:String,val payableJournalId:String,val quantity:String,
    val netAmount:String,val taxAmount:String,val reference:String,val lineReference:String,
    val revisesId:String?=null,val revisionReason:String?=null,
)

@Composable internal fun SupplierCreditNoteSection(api:FinancePaymentPreflightApiClient,org:String,device:String,newOperation:()->String,
    evidenceApi:EvidenceApiClient?,pickDocument:(suspend ()->ServiceSelectedFile?)?) = key(org,device) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick={expanded=!expanded}) { Text(hiltechText("إشعارات المورد الدائنة","Supplier credit notes")) }
    if(expanded) CreditRegister(api,org,device,newOperation,evidenceApi,pickDocument)
}

@Composable private fun CreditRegister(api:FinancePaymentPreflightApiClient,org:String,device:String,newOperation:()->String,
    evidenceApi:EvidenceApiClient?,pickDocument:(suspend ()->ServiceSelectedFile?)?) {
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf<SupplierCreditNotePageDto?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<RecordSupplierCreditNoteDto?>(null) }
    var pendingReview by remember { mutableStateOf<Pair<String,RequestSupplierCreditReviewDto>?>(null) }
    var pendingPost by remember { mutableStateOf<Pair<String,PostSupplierCreditDto>?>(null) }
    var selected by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("") }
    var net by remember { mutableStateOf("") }
    var tax by remember { mutableStateOf("0") }
    var ref by remember { mutableStateOf("") }
    var line by remember { mutableStateOf("") }
    var revising by remember { mutableStateOf<SupplierCreditNoteDto?>(null) }
    var reason by remember { mutableStateOf("") }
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
                pending=null;quantity="";net="";tax="0";ref="";line="";revising=null;reason=""
            } catch(c:CancellationException){throw c}
            catch(_:Exception){error=true}
            finally {busy=false}
        }
    }
    fun requestReview(input:Pair<String,RequestSupplierCreditReviewDto>) {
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
    fun post(input:Pair<String,PostSupplierCreditDto>) {
        pendingPost=input;busy=true;error=false
        scope.launch {
            try {
                val receipt=api.postSupplierCredit(org,input.first,input.second,device)
                check(receipt.noteId==input.first && receipt.periodId==input.second.periodId && financeLookupIdIsUuid(receipt.id))
                pendingPost=null;revision++
            } catch(c:CancellationException){throw c}
            catch(_:Exception){error=true}
            finally {busy=false}
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("تسجيل المستند لا يخصم من الذمة ولا يرحل قيدًا محاسبيًا.","Document intake does not reduce the payable or post a journal."))
        if(error) {
            Text(hiltechText("تعذر قراءة أو حفظ الإشعار.","Credit note unavailable."))
            OutlinedButton(enabled=!busy,onClick={pendingPost?.let(::post)?:pendingReview?.let(::requestReview)?:pending?.let(::submit)?:run{error=false;revision++}}){Text(hiltechText("إعادة المحاولة","Retry"))}
            if(pending!=null || pendingReview!=null || pendingPost!=null) OutlinedButton(enabled=!busy,onClick={pending=null;pendingReview=null;pendingPost=null;error=false;revision++}){Text(hiltechText("تحديث المصدر","Reload source"))}
        }
        page?.let { p ->
            val enabled=!busy && pending==null && pendingReview==null && pendingPost==null
            p.notes.forEach { note ->
                key(note.id) {
                    CreditNoteTerms(note)
                    note.revisionReason?.let { HiltechKeyValue(hiltechText("سبب التصحيح","Correction reason"),it) }
                    if(note.canRevise) OutlinedButton(enabled=enabled,onClick={
                        revising=note
                        quantity=note.quantity
                        net=note.netAmount
                        tax=note.taxAmount
                        ref=note.reference
                        line=note.lineReference
                        reason=""
                    }) { Text(hiltechText("إعداد نسخة مصححة","Prepare corrected version")) }
                    if(note.postingState=="READY") {
                        var period by remember { mutableStateOf("") }
                        HiltechRecordPicker(hiltechText("الفترة المحاسبية المفتوحة","Open accounting period"),period,
                            p.postingPeriods.map { HiltechRecordChoice(it.id,"${it.from} – ${it.through}") },
                            {period=it},allowKnownReference=false,enabled=enabled)
                        OutlinedButton(enabled=enabled && p.postingPeriods.any{it.id==period},onClick={
                            post(note.id to PostSupplierCreditDto(newOperation(),period))
                        }) {Text(hiltechText("ترحيل الإشعار الدائن","Post supplier credit"))}
                    } else note.postingState?.let { Text(creditPostingState(it)) }
                    note.posting?.let { receipt ->
                        HiltechKeyValue(hiltechText("تخفيض ذمة المورد","Payable debit"),"${receipt.payableDebit} ${receipt.currency}")
                        HiltechKeyValue(hiltechText("تخفيض المخزون","Inventory credit"),"${receipt.inventoryCredit} ${receipt.currency}")
                        HiltechKeyValue(hiltechText("عكس الضريبة القابلة للاسترداد","Recoverable tax credit"),"${receipt.taxCredit} ${receipt.currency}")
                    }
                    if(note.canAttachProof) FinanceArPdfUpload(evidenceApi,pickDocument,FinanceArPdfTarget.FINANCE_SUPPLIER_CREDIT_NOTE_PDF,
                        note.id,device,enabled,newOperation) { revision++ }
                    val proof=note.evidenceId
                    if(proof!=null) Text(hiltechText("أُرفق مستند PDF موثّق","Verified private PDF attached"))
                    if(note.canRequestReview && proof!=null) OutlinedButton(enabled=enabled,
                        onClick={requestReview(note.id to RequestSupplierCreditReviewDto(newOperation(),proof))}) {
                        Text(hiltechText("إرسال للاعتماد المستقل","Request independent review"))
                    }
                }
            }
            val revisionSource=revising
            val candidate=p.sources.singleOrNull{it.responseId==selected}
            if(revisionSource==null) {
                HiltechRecordPicker(hiltechText("رد المورد والفاتورة الأصلية","Supplier response and original invoice"),selected,
                    p.sources.map{HiltechRecordChoice(it.responseId,it.invoiceNumber,"${it.poCode} · ${it.remainingQuantity} ${it.unitCode}")},
                    {selected=it},allowKnownReference=false,enabled=enabled)
                candidate?.let { HiltechKeyValue(hiltechText("الكمية المتبقية","Remaining quantity"),"${it.remainingQuantity} ${it.unitCode}") }
            } else {
                HiltechKeyValue(hiltechText("الإشعار المطلوب تصحيحه","Credit note being corrected"),"${revisionSource.reference}/${revisionSource.lineReference}")
                OutlinedButton(enabled=enabled,onClick={revising=null;quantity="";net="";tax="0";ref="";line="";reason=""}) {
                    Text(hiltechText("إلغاء نموذج التصحيح","Cancel correction form"))
                }
                CreditField(hiltechText("سبب التصحيح","Correction reason"),reason,{reason=it},enabled,500)
            }
            val responseId=revisionSource?.responseId ?: candidate?.responseId
            val journalId=revisionSource?.payableJournalId ?: candidate?.payableJournalId
            val currency=revisionSource?.currency ?: candidate?.currency
            if(responseId!=null && journalId!=null && currency!=null) {
                CreditField(hiltechText("الكمية","Quantity"),quantity,{quantity=it},enabled,21)
                CreditField(hiltechText("الصافي","Net amount")+" · "+currency,net,{net=it},enabled,25)
                CreditField(hiltechText("الضريبة الفعلية بالمستند","Document tax")+" · "+currency,tax,{tax=it},enabled,25)
                CreditField(hiltechText("رقم الإشعار الدائن","Credit note reference"),ref,{ref=it},enabled,180)
                CreditField(hiltechText("بند الإشعار","Credit note line"),line,{line=it},enabled,100)
                val decimal=Regex("""[0-9]{1,18}(\.[0-9]{1,6})?""")
                val valid=listOf(quantity,net,tax).all{decimal.matches(it.trim())} &&
                    quantity.any{it in '1'..'9'} && net.any{it in '1'..'9'}
                OutlinedButton(enabled=enabled && valid && ref.trim().length>=3 && line.isNotBlank() &&
                    (revisionSource==null || reason.isNotBlank()),onClick={
                    submit(RecordSupplierCreditNoteDto(newOperation(),responseId,journalId,quantity.trim(),net.trim(),tax.trim(),
                        ref.trim(),line.trim(),revisionSource?.id,reason.trim().takeIf { revisionSource!=null }))
                }) {
                    Text(if(revisionSource==null) hiltechText("تسجيل للمراجعة المحاسبية","Record for accounting review")
                        else hiltechText("حفظ نسخة مصححة","Save corrected version"))
                }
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
        "POSTED"->hiltechText("مرحّل إلى الذمة والدفتر","Posted to payable and ledger")
        "LEGACY_APPROVAL_PROOF_REQUIRED"->hiltechText("الاعتماد السابق يتطلب مراجعة المستند","Previous approval requires document review")
        "APPROVED_UNPOSTED"->hiltechText("معتمد — لم يرحل","Approved — unposted")
        "PENDING"->hiltechText("بانتظار الاعتماد","Pending review")
        "SUPERSEDED"->hiltechText("حُفظت نسخة مصححة بدل هذا السجل","Superseded by a corrected version")
        "REJECTED"->hiltechText("مرفوض","Rejected")
        "ACCOUNTING_REVIEW_REQUIRED"->hiltechText("مراجعة مطلوبة","Review required")
        else->note.state
    })
}
@OptIn(ExperimentalEncodingApi::class)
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
    var viewer by remember { mutableStateOf(false) }
    var loadingProof by remember { mutableStateOf(false) }
    var proofError by remember { mutableStateOf(false) }
    var proofIndex by remember { mutableIntStateOf(0) }
    var pageCount by remember { mutableIntStateOf(0) }
    var seen by remember { mutableStateOf(emptySet<Int>()) }
    var png by remember { mutableStateOf<ByteArray?>(null) }
    fun loadProof(index:Int) {
        val review=row ?: return
        val id=review.evidenceId ?: return
        viewer=true
        loadingProof=true
        proofIndex=index
        proofError=false
        png=null
        scope.launch {
            try {
                val source=client.supplierCreditProof(approval.approvalRequestId,index,device)
                check(source.reviewId==review.id && source.evidenceId==id && source.index==index &&
                    source.pageCount in (index+1)..500 && (pageCount==0 || pageCount==source.pageCount))
                val rendered=Base64.Default.decode(source.pngBase64)
                if(viewer && proofIndex==index) {
                    png=rendered
                    pageCount=source.pageCount
                }
            } catch(c:CancellationException){throw c}
            catch(_:Exception){proofError=true}
            finally {loadingProof=false}
        }
    }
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
        if(it.evidenceId!=null) OutlinedButton(enabled=!busy && pending==null && !loadingProof,onClick={loadProof(0)}) {
            Text(hiltechText("فتح الإشعار الدائن الموثّق","Open verified credit note"))
        }
        if(viewer) ProtectedDocumentPageViewer(it.note.reference,proofIndex,pageCount,png,loadingProof,
            if(proofError) hiltechText("تعذرت قراءة هذه الصفحة","Could not read this page") else null,
            onPage={page->if(!loadingProof) loadProof(page)},onRetry={if(!loadingProof) loadProof(proofIndex)},
            onClose={viewer=false;png=null},onDisplayed={seen=seen+proofIndex})
        Text(hiltechText("الاعتماد لا يرحل قيدًا أو يخصم من الذمة.","Approval does not post a journal or reduce the payable."))
        CreditField(hiltechText("سبب القرار", "Decision reason"), reason, { reason = it }, !busy && pending == null, 500)
        if (pending == null) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("APPROVE", "REJECT").forEach { decision ->
                OutlinedButton(enabled = !busy && reason.isNotBlank() && (decision=="REJECT" || (pageCount>0 && seen.size==pageCount)),
                    onClick = { send(ApprovalDecisionRequestDto(operation(), decision, reason.trim())) }) {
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

@Composable private fun creditPostingState(value:String)=when(value) {
    "SEPARATE_OPERATOR_REQUIRED" -> hiltechText("يلزم مُرحّل مستقل عن المُعد والمراجع.","A separate accounting operator must post this note.")
    "CARRYING_AMOUNT_REVIEW_REQUIRED" -> hiltechText("صافي الإشعار يختلف عن تكلفة المخزون المقيدة.","The credit net differs from recorded inventory cost.")
    "TAX_BASIS_EXCEEDED" -> hiltechText("الضريبة تتجاوز المسجل بالفاتورة الأصلية.","Tax exceeds the original recorded recoverable tax.")
    "AVAILABLE_PAYABLE_EXCEEDED" -> hiltechText("يتجاوز الإشعار الذمة المتاحة بعد المدفوعات.","The credit exceeds the payable remaining after payments.")
    else -> hiltechText("يلزم إثبات تكلفة المرتجع ومعالجته المحاسبية قبل الترحيل.","The return needs a verified carrying and accounting basis before posting.")
}
