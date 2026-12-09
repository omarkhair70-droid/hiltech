package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalDecisionRequestDto
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.*
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.evidence.EvidenceMetadataDto
import com.hiltech.shared.core.evidence.ReserveEvidenceUploadRequestDto
import com.hiltech.shared.core.evidence.FinalizeEvidenceRequestDto
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.procurement.ServiceSelectedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal fun stocktakeValuationProofMatches(meta:EvidenceMetadataDto,basis:StocktakeSurplusBasisDto,file:ServiceSelectedFile):Boolean=
    financeLookupIdIsUuid(meta.evidenceId)&&financeLookupIdIsUuid(meta.uploadSessionId)&&
        meta.targetId.equals(basis.adjustmentId,true)&&meta.targetType=="FINANCE_STOCKTAKE_VALUATION"&&
        meta.evidenceTypeCode=="FINANCE_STOCKTAKE_VALUATION"&&meta.evidenceRequirementKey=="FINANCE_STOCKTAKE_VALUATION_BINARY"&&
        meta.classificationCode=="HIGHLY_RESTRICTED"&&meta.clientVisibilityMode=="INTERNAL_ONLY"&&
        meta.contentType==file.contentType&&meta.sha256==file.sha256&&meta.sizeBytes==file.bytes.size.toLong()

internal suspend fun uploadStocktakeValuationProof(evidence:EvidenceApiClient,basis:StocktakeSurplusBasisDto,file:ServiceSelectedFile,
    reserveOp:String,finalizeOp:String,installation:String):EvidenceMetadataDto{
    require(stocktakeSurplusBasisValid(basis)&&financingFileValid(file)&&financeLookupIdIsUuid(basis.adjustmentId)&&financeLookupIdIsUuid(reserveOp)&&
        financeLookupIdIsUuid(finalizeOp)&&reserveOp!=finalizeOp)
    val r=evidence.reserve(ReserveEvidenceUploadRequestDto(operationId=reserveOp,targetType="FINANCE_STOCKTAKE_VALUATION",
        targetId=basis.adjustmentId,evidenceRequirementKey="FINANCE_STOCKTAKE_VALUATION_BINARY",evidenceTypeCode="FINANCE_STOCKTAKE_VALUATION",
        contentType=file.contentType,originalFileName=file.originalFileName,sizeBytes=file.bytes.size.toLong(),
        expectedSha256=file.sha256,capturedAt=file.capturedAt),installation)
    check(stocktakeValuationProofMatches(r.evidence,basis,file))
    if(r.evidence.storageState=="READY")return r.evidence
    check(r.evidence.storageState=="RESERVED")
    evidence.uploadBytes(r.upload,file.contentType,file.bytes)
    val result=evidence.finalize(r.evidence.evidenceId,FinalizeEvidenceRequestDto(finalizeOp,r.evidence.uploadSessionId,
        file.sha256,file.bytes.size.toLong()),installation).evidence
    check(stocktakeValuationProofMatches(result,basis,file)&&result.evidenceId==r.evidence.evidenceId&&result.storageState=="READY")
    return result
}


@Composable
private fun SurplusBasis(b:StocktakeSurplusBasisDto){
    Text(b.itemName,style=MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("الصنف","Item"),b.itemCode)
    HiltechKeyValue(hiltechText("الكمية الدفترية","Expected quantity"),b.expectedQuantity+" "+b.unit)
    HiltechKeyValue(hiltechText("الكمية المعدودة","Counted quantity"),b.countedQuantity+" "+b.unit)
    HiltechKeyValue(hiltechText("الزيادة المعتمدة","Approved surplus"),b.deltaQuantity+" "+b.unit)
    HiltechKeyValue(hiltechText("تاريخ التسوية","Adjustment date"),b.occurredOn)
    HiltechKeyValue(hiltechText("مرجع تسوية الجرد","Stocktake adjustment"),b.adjustmentId)
    HiltechKeyValue(hiltechText("اعتماد الجرد","Physical approval"),b.physicalApprovalId)
}
@Composable
private fun SurplusProposal(p:StocktakeSurplusProposalDto){
    Text(p.amount+" "+p.currency,style=MaterialTheme.typography.headlineSmall)
    HiltechKeyValue(hiltechText("حساب المخزون المدين","Inventory debit"),p.inventoryAccountName)
    HiltechKeyValue(hiltechText("حساب الإيرادات الأخرى الدائن","Other income credit"),p.incomeAccountName)
    HiltechKeyValue(hiltechText("مرجع التقييم","Valuation reference"),p.valuationReference)
    HiltechKeyValue(hiltechText("مرجع المعالجة","Treatment reference"),p.treatmentReference)
    HiltechKeyValue(hiltechText("مرجع الفترة","Period reference"),p.periodId)
}

@Composable
internal fun StocktakeSurplusPreparation(client:FinanceAccountingDeskApiClient,org:String,installation:String,row:FinanceStockCostCoverageRowDto,
    evidence:EvidenceApiClient,pickDocument:suspend()->ServiceSelectedFile?,newOperationId:()->String,onReauthenticate:()->Unit){
    val adjustment=row.adjustmentId?:return
    val scope=rememberCoroutineScope()
    var currency by remember{mutableStateOf("")}
    var work by remember{mutableStateOf<StocktakeSurplusWorkDto?>(null)}
    var inventory by remember{mutableStateOf("")}
    var income by remember{mutableStateOf("")}
    var amount by remember{mutableStateOf("")}
    var valuation by remember{mutableStateOf("")}
    var treatment by remember{mutableStateOf("")}
    var confirmed by remember{mutableStateOf(false)}
    var file by remember{mutableStateOf<ServiceSelectedFile?>(null)}
    var proof by remember{mutableStateOf<EvidenceMetadataDto?>(null)}
    var reserveOp by remember{mutableStateOf<String?>(null)}
    var finalizeOp by remember{mutableStateOf<String?>(null)}
    var pendingPrepare by remember{mutableStateOf<StocktakeSurplusPrepareDto?>(null)}
    var pendingReview by remember{mutableStateOf<Pair<StocktakeSurplusProposalDto,String>?>(null)}
    var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf(false)}
    fun act(block:suspend()->Unit){
        if(busy)return
        busy=true;error=false
        scope.launch{try{block()}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){error=true}finally{busy=false}}
    }
    fun accept(w:StocktakeSurplusWorkDto){check(stocktakeSurplusRowMatches(w.basis,org,row));work=w;currency=w.currency}
    fun save(i:StocktakeSurplusPrepareDto){pendingPrepare=i;act{accept(client.prepareStocktakeSurplus(org,i,installation));pendingPrepare=null}}
    fun review(p:StocktakeSurplusProposalDto,op:String){pendingReview=p to op;act{accept(client.requestStocktakeSurplusReview(org,p,op,installation));pendingReview=null}}
    val editable=!busy&&pendingPrepare==null&&pendingReview==null
    Text(hiltechText("تقييم زيادة الجرد","Surplus valuation"),style=MaterialTheme.typography.titleMedium)
    Text(hiltechText("القيمة من مستند معتمد وليست سعرًا مفترضًا. هذا المسار للزيادة المملوكة للشركة فقط.",
        "Use documented value, not an assumed price. This route is for company-owned surplus only."))
    OutlinedTextField(currency,{currency=it.uppercase().take(3);work=null;inventory="";income="";confirmed=false},Modifier.fillMaxWidth(),
        enabled=editable&&reserveOp==null&&work?.proposal==null,singleLine=true,label={Text(hiltechText("عملة التقييم (رمز من 3 أحرف)","Valuation currency (3-letter code)"))})
    OutlinedButton(enabled=editable&&currency.matches(Regex("[A-Z]{3}")),onClick={act{
        accept(client.stocktakeSurplusWork(org,adjustment,currency,installation));confirmed=false
    }}){Text(hiltechText("تحميل حسابات التقييم وحالة القيد","Load valuation accounts and journal status"))}
    work?.let{w->
        SurplusBasis(w.basis)
        w.period?.let{HiltechKeyValue(hiltechText("الفترة المفتوحة","Open period"),it.dateStart+" — "+it.dateEnd)}
        w.proposal?.let{SurplusProposal(it)}
        when(w.state){
            "AVAILABLE"->{
                HiltechRecordPicker(hiltechText("حساب المخزون المعتمد","Approved inventory account"),inventory,
                    w.inventoryChoices.map{HiltechRecordChoice(it.id,it.name,it.code)},onChange={inventory=it;confirmed=false},allowKnownReference=false,enabled=editable)
                HiltechRecordPicker(hiltechText("حساب الإيرادات الأخرى المعتمد","Approved other income account"),income,
                    w.incomeChoices.map{HiltechRecordChoice(it.id,it.name,it.code)},onChange={income=it;confirmed=false},allowKnownReference=false,enabled=editable)
                if(w.inventoryChoices.isEmpty()||w.incomeChoices.isEmpty())Text(hiltechText("الحسابات المعتمدة المطلوبة غير متاحة.","Required approved accounts are unavailable."))
                if(w.hasMoreInventoryChoices||w.hasMoreIncomeChoices)Text(hiltechText("تظهر أول 100 حساب من كل نوع.","Showing first 100 accounts of each kind."))
                OutlinedTextField(amount,{amount=it.take(25);confirmed=false},Modifier.fillMaxWidth(),enabled=editable,singleLine=true,
                    label={Text(hiltechText("إجمالي قيمة الزيادة","Total documented surplus value"))})
                OutlinedTextField(valuation,{valuation=it.take(240);confirmed=false},Modifier.fillMaxWidth(),enabled=editable,
                    label={Text(hiltechText("مرجع مستند التقييم","Valuation document reference"))})
                OutlinedTextField(treatment,{treatment=it.take(240);confirmed=false},Modifier.fillMaxWidth(),enabled=editable,
                    label={Text(hiltechText("مرجع المعالجة المحاسبية","Accounting treatment reference"))})
                OutlinedButton(enabled=editable&&reserveOp==null,onClick={act{
                    pickDocument()?.let{check(financingFileValid(it));file=it;proof=null;confirmed=false}
                }}){Text(hiltechText("اختيار مستند التقييم","Choose valuation document"))}
                file?.let{f->
                    Text(f.originalFileName+" · "+f.bytes.size+" B")
                    if(proof==null)OutlinedButton(enabled=editable,onClick={
                        val r=reserveOp?:newOperationId().also{reserveOp=it}
                        val x=finalizeOp?:newOperationId().also{finalizeOp=it}
                        act{proof=uploadStocktakeValuationProof(evidence,w.basis,f,r,x,installation);confirmed=false}
                    }){Text(hiltechText("رفع المستند والتحقق","Upload and verify document"))}
                }
                proof?.let{p->
                    Text(hiltechText("المستند محفوظ ومؤكد","Document stored and verified"),color=MaterialTheme.colorScheme.primary)
                    Row{
                        Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=editable)
                        Text(hiltechText("تحققت من ملكية الشركة للزيادة ومن إجمالي قيمتها ومعالجتها؛ ليست تصحيحًا تاريخيًا أو التزامًا.",
                            "I verified company ownership, total value and treatment; this is not a historical correction or liability."))
                    }
                    if(pendingPrepare==null)Button(enabled=editable&&confirmed&&w.period!=null&&w.inventoryChoices.any{it.id==inventory}&&
                        w.incomeChoices.any{it.id==income}&&inventory!=income&&settlementCanonicalAmount(amount)!=null&&
                        stocktakeShortageReferenceValid(valuation.trim())&&stocktakeShortageReferenceValid(treatment.trim()),onClick={
                        val period=w.period?:return@Button
                        save(StocktakeSurplusPrepareDto(newOperationId(),w.basis,period.id,amount,w.currency,inventory,income,
                            valuation.trim(),treatment.trim(),p.evidenceId,p.sha256))
                    }){Text(hiltechText("حفظ القيد للمراجعة","Save proposal for review"))}
                }
            }
            "PREPARED"->w.proposal?.let{p->if(pendingReview==null)OutlinedButton(enabled=editable,onClick={review(p,newOperationId())}){
                Text(hiltechText("طلب اعتماد مستقل","Request independent approval"))}}
            "PENDING"->Text(hiltechText("في انتظار قرار المراجع.","Awaiting reviewer decision."))
            "APPROVED"->Text(hiltechText("معتمد؛ لم يُرحّل بعد.","Approved; not yet posted."))
            "POSTED"->HiltechKeyValue(hiltechText("قيد الترحيل","Posted journal"),w.journalId.orEmpty())
            "BLOCKED"->Text(hiltechText("التقييم غير متاح لهذه التسوية أو الصلاحية أو الفترة.","Valuation is unavailable for this source, authority or period."))
            else->Text(hiltechText("يحتاج الطلب مراجعة وتصحيحًا قبل الترحيل.","The proposal needs reviewed correction before posting."))
        }
    }
    pendingPrepare?.let{i->OutlinedButton(enabled=!busy,onClick={save(i)}){Text(hiltechText("إعادة نفس طلب الحفظ غير المحسوم","Retry unconfirmed preparation"))}}
    pendingReview?.let{(p,op)->OutlinedButton(enabled=!busy,onClick={review(p,op)}){Text(hiltechText("إعادة نفس طلب المراجعة","Retry same review request"))}}
    if(busy)Text(hiltechText("جارٍ التحقق…","Checking source…"))
    if(error){
        Text(hiltechText("تعذر تأكيد المصدر أو المستند أو نتيجة الطلب.","Source, proof or outcome could not be confirmed."),color=MaterialTheme.colorScheme.error)
        TextButton(enabled=!busy,onClick=onReauthenticate){Text(hiltechText("تأكيد تسجيل الدخول","Confirm sign-in"))}
    }
}

@OptIn(ExperimentalEncodingApi::class)
@Composable
private fun StocktakeSurplusReviewSection(client:FinanceAccountingDeskApiClient,approvals:ApprovalApiClient,a:ApprovalRequestDto,
    installation:String,newOperationId:()->String,exportDocument:(suspend(String,String,ByteArray,String)->Boolean)?,
    onReauthenticate:()->Unit,onRecorded:(String)->Unit)=key(a.approvalRequestId,a.subjectVersion){
    val scope=rememberCoroutineScope()
    var detail by remember{mutableStateOf<StocktakeSurplusReviewDetailDto?>(null)}
    var saved by remember{mutableStateOf(false)}
    var checked by remember{mutableStateOf(false)}
    var note by remember{mutableStateOf("")}
    var pending by remember{mutableStateOf<ApprovalDecisionRequestDto?>(null)}
    var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf(false)}
    var revision by remember{mutableIntStateOf(0)}
    fun act(block:suspend()->Unit){
        if(busy)return
        busy=true;error=false
        scope.launch{try{block()}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){error=true}finally{busy=false}}
    }
    LaunchedEffect(a.state,revision){
        if(a.state!="PENDING")return@LaunchedEffect
        busy=true;error=false
        try{val fresh=client.stocktakeSurplusReview(a,installation);if(fresh!=detail){saved=false;checked=false};detail=fresh}
        catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){detail=null;error=true}finally{busy=false}
    }
    fun send(i:ApprovalDecisionRequestDto){pending=i;act{
        val r=approvals.decide(a.approvalRequestId,i,installation)
        check(r.approvalRequestId==a.approvalRequestId&&r.state==(if(i.decision=="APPROVE")"APPROVED" else "REJECTED"))
        pending=null;onRecorded(r.state)
    }}
    HiltechPanel(Modifier.fillMaxWidth()){
        Text(hiltechText("مراجعة قيمة زيادة الجرد","Stocktake surplus valuation review"),style=MaterialTheme.typography.titleLarge)
        if(a.state!="PENDING")Text(hiltechText("القرار مسجل؛ الترحيل منفصل.","Decision recorded; posting is separate."))
        else {
            detail?.let{d->
                SurplusBasis(d.proposal.basis);SurplusProposal(d.proposal)
                Text(hiltechText("راجع مستند التقييم والملكية والمعالجة. الموافقة لا ترحّل القيد ولا تغير المخزون أو النقد.",
                    "Review valuation proof, ownership and treatment. Approval does not post a journal or move stock or cash."))
                if(exportDocument!=null)OutlinedButton(enabled=!busy&&pending==null,onClick={act{
                    val fresh=client.stocktakeSurplusReview(a,installation);check(fresh==d)
                    val proof=client.stocktakeSurplusDocument(d,installation)
                    val bytes=Base64.Default.decode(proof.base64);check(bytes.size.toLong()==proof.sizeBytes)
                    val ext=when(proof.contentType){"application/pdf"->"pdf";"image/png"->"png";else->"jpg"}
                    saved=exportDocument("stocktake-valuation-"+d.approvalRequestId.take(8)+"."+ext,proof.contentType,bytes,proof.sha256);checked=false
                }}){Text(hiltechText("حفظ مستند التقييم الموثق للاطلاع","Save verified valuation for review"))}
                else Text(hiltechText("تسليم المستند غير متاح في هذه الجلسة؛ لا يمكن الاعتماد.","Document delivery unavailable in this session; approval is disabled."))
                if(saved)Row{
                    Checkbox(checked=checked,onCheckedChange={checked=it},enabled=!busy&&pending==null)
                    Text(hiltechText("اطلعت على المستند وطابقت القيمة والملكية والحسابات والفترة.","I reviewed the document and matched value, ownership, accounts and period."))
                }
                OutlinedTextField(note,{note=it.take(1000)},Modifier.fillMaxWidth(),enabled=!busy&&pending==null,
                    label={Text(hiltechText("ملاحظات المراجعة · سبب الرفض مطلوب","Review note · required for rejection"))})
                if(pending==null)Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Button(enabled=!busy&&saved&&checked,onClick={send(ApprovalDecisionRequestDto(newOperationId(),"APPROVE",note.trim().ifBlank{null}))}){
                        Text(hiltechText("اعتماد القيد","Approve journal"))}
                    OutlinedButton(enabled=!busy&&note.isNotBlank(),onClick={send(ApprovalDecisionRequestDto(newOperationId(),"REJECT",note.trim()))}){
                        Text(hiltechText("رفض","Reject"))}
                }
            }
            pending?.let{i->OutlinedButton(enabled=!busy,onClick={send(i)}){Text(hiltechText("إعادة نفس القرار غير المحسوم","Retry same unconfirmed decision"))}}
            if(busy)Text(hiltechText("جارٍ التحقق…","Checking source…"))
            if(error){
                Text(hiltechText("تعذر تأكيد نتيجة القرار أو الوصول للمستند.","Decision or document access could not be confirmed."),color=MaterialTheme.colorScheme.error)
                TextButton(enabled=!busy,onClick=onReauthenticate){Text(hiltechText("تأكيد تسجيل الدخول","Confirm sign-in"))}
                if(pending==null)TextButton(enabled=!busy,onClick={revision++}){Text(hiltechText("تحديث","Refresh"))}
            }
        }
    }
}

/** Resolve the exact source through its own authorized endpoint; never guess direction from the approval label. */
@Composable
fun StocktakeJournalReviewSection(client:FinanceAccountingDeskApiClient,approvals:ApprovalApiClient,a:ApprovalRequestDto,
    installation:String,newOperationId:()->String,exportDocument:(suspend(String,String,ByteArray,String)->Boolean)?,
    onReauthenticate:()->Unit,onRecorded:(String)->Unit)=key(a.approvalRequestId,a.subjectVersion){
    var kind by remember{mutableStateOf<String?>(null)}
    var failed by remember{mutableStateOf(false)}
    var revision by remember{mutableIntStateOf(0)}
    LaunchedEffect(a.state,revision){
        if(a.state!="PENDING")return@LaunchedEffect
        failed=false;kind=null
        try{
            try{client.stocktakeShortageReview(a,installation);kind="SHORTAGE"}
            catch(cancelled:CancellationException){throw cancelled}
            catch(e:HiltechApiException){if(e.httpStatus!=404)throw e;client.stocktakeSurplusReview(a,installation);kind="SURPLUS"}
        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){failed=true}
    }
    when {
        a.state!="PENDING"->Text(hiltechText("القرار مسجل؛ الترحيل منفصل.","Decision recorded; posting is separate."))
        kind=="SHORTAGE"->StocktakeShortageReviewSection(client,approvals,a,installation,newOperationId,onReauthenticate,onRecorded)
        kind=="SURPLUS"->StocktakeSurplusReviewSection(client,approvals,a,installation,newOperationId,exportDocument,onReauthenticate,onRecorded)
        failed->{Text(hiltechText("تعذر تأكيد نوع التسوية أو صلاحية المراجعة.","Adjustment type or review access could not be confirmed."))
            TextButton(onClick=onReauthenticate){Text(hiltechText("تأكيد تسجيل الدخول","Confirm sign-in"))}
            TextButton(onClick={revision++}){Text(hiltechText("تحديث","Refresh"))}}
        else->Text(hiltechText("جارٍ التحقق من تسوية الجرد…","Checking stocktake source…"))
    }
}
