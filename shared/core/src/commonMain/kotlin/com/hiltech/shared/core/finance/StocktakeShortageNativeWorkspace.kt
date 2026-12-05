package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalDecisionRequestDto
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun ShortageBasis(b:StocktakeShortageBasisDto){
    Text(b.itemName,style=MaterialTheme.typography.titleMedium)
    HiltechKeyValue(hiltechText("الصنف","Item"),b.itemCode)
    HiltechKeyValue(hiltechText("الكمية الدفترية","Expected quantity"),b.expectedQuantity+" "+b.unit)
    HiltechKeyValue(hiltechText("الكمية المعدودة","Counted quantity"),b.countedQuantity+" "+b.unit)
    HiltechKeyValue(hiltechText("النقص المعتمد","Approved shortage"),b.deltaQuantity+" "+b.unit)
    HiltechKeyValue(hiltechText("تكلفة النقص","Shortage carrying cost"),b.amount+" "+b.currency)
    HiltechKeyValue(hiltechText("تاريخ التسوية","Adjustment date"),b.occurredOn)
    HiltechKeyValue(hiltechText("مرجع موقع المخزون","Storage location reference"),b.storageLocationId)
    HiltechKeyValue(hiltechText("مرجع تسوية الجرد","Stocktake adjustment"),b.adjustmentId)
    HiltechKeyValue(hiltechText("اعتماد التسوية المخزنية","Physical adjustment approval"),b.physicalApprovalId)
    HiltechKeyValue(hiltechText("حساب المخزون الدائن","Inventory credit"),b.inventoryAccountName)
    HiltechKeyValue(hiltechText("مرجع اعتماد التكلفة","Cost source authorization"),b.sourceReference)
    HiltechKeyValue(hiltechText("قيد المصدر الأصلي","Original cost journal"),b.rootJournalId)
}
@Composable
private fun ShortageProposal(p:StocktakeShortageProposalDto){
    HiltechKeyValue(hiltechText("حساب المصروف المدين","Expense debit"),p.expenseAccountName)
    HiltechKeyValue(hiltechText("مرجع المعالجة المعتمدة","Approved treatment reference"),p.treatmentReference)
    HiltechKeyValue(hiltechText("مرجع الفترة المحاسبية","Accounting period reference"),p.periodId)
}
@Composable
internal fun StocktakeShortagePreparation(client:FinanceAccountingDeskApiClient,org:String,installation:String,
    row:FinanceStockCostCoverageRowDto,newOperationId:()->String,onReauthenticate:()->Unit){
    val adjustment=row.adjustmentId?:return
    val scope=rememberCoroutineScope()
    var work by remember{mutableStateOf<StocktakeShortageWorkDto?>(null)}
    var expense by remember{mutableStateOf("")}
    var reference by remember{mutableStateOf("")}
    var confirmed by remember{mutableStateOf(false)}
    var pendingPrepare by remember{mutableStateOf<StocktakeShortagePrepareDto?>(null)}
    var pendingReview by remember{mutableStateOf<Pair<StocktakeShortageProposalDto,String>?>(null)}
    var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf(false)}
    fun act(block:suspend()->Unit){
        if(busy)return
        busy=true;error=false
        scope.launch{try{block()}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){error=true}finally{busy=false}}
    }
    fun matches(w:StocktakeShortageWorkDto)=stocktakeShortageRowMatches(w.basis,org,row)
    fun refresh(){act{val w=client.stocktakeShortageWork(org,adjustment,installation);check(matches(w));work=w;confirmed=false;expense="";reference=""}}
    fun prepare(input:StocktakeShortagePrepareDto){
        pendingPrepare=input
        act{val w=client.prepareStocktakeShortage(org,input,installation);check(matches(w));work=w;pendingPrepare=null}
    }
    fun request(p:StocktakeShortageProposalDto,op:String){
        pendingReview=p to op
        act{val w=client.requestStocktakeShortageReview(org,p,op,installation);check(matches(w));work=w;pendingReview=null}
    }
    OutlinedButton(enabled=!busy&&pendingPrepare==null&&pendingReview==null,onClick={refresh()}){
        Text(if(work==null)hiltechText("تجهيز قيد نقص الجرد","Prepare shortage journal")else hiltechText("تحديث حالة القيد","Refresh journal status"))
    }
    work?.let{w->
        ShortageBasis(w.basis)
        w.period?.let{HiltechKeyValue(hiltechText("الفترة المفتوحة","Open period"),it.dateStart+" — "+it.dateEnd)}
        w.proposal?.let{ShortageProposal(it)}
        when(w.state){
            "AVAILABLE"->{
                HiltechRecordPicker(hiltechText("حساب المصروف المعتمد","Approved expense account"),expense,
                    w.expenseChoices.map{HiltechRecordChoice(it.id,it.name,it.code)},onChange={expense=it},allowKnownReference=false,
                    enabled=!busy&&pendingPrepare==null&&pendingReview==null)
                if(w.expenseChoices.isEmpty())Text(hiltechText("لا يوجد حساب مصروف معتمد مطابق.","No matching approved expense account."))
                if(w.hasMoreExpenseChoices)Text(hiltechText("تظهر أول 100 حساب.","Showing first 100 accounts."))
                OutlinedTextField(reference,{reference=it.take(240)},Modifier.fillMaxWidth(),enabled=!busy&&pendingPrepare==null,
                    label={Text(hiltechText("مرجع المعالجة المحاسبية","Accounting treatment reference"))})
                Row{
                    Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=!busy&&pendingPrepare==null)
                    Text(hiltechText("تحققت من أن النقص المثبت يمثل مصروف فروق جرد غير مرحّل سابقًا، وليس تصحيحًا تاريخيًا أو معالجة أخرى.",
                        "I verified this is an unposted stocktake shortage expense, not a historical correction or another treatment."))
                }
                if(pendingPrepare==null)OutlinedButton(enabled=!busy&&confirmed&&w.period!=null&&
                    w.expenseChoices.any{it.id==expense}&&stocktakeShortageReferenceValid(reference.trim()),onClick={
                    val period=w.period?:return@OutlinedButton
                    prepare(StocktakeShortagePrepareDto(newOperationId(),w.basis,period.id,expense,reference.trim()))
                }){Text(hiltechText("حفظ القيد للمراجعة","Save proposal for review"))}
            }
            "PREPARED"->w.proposal?.let{p->
                if(pendingReview==null)OutlinedButton(enabled=!busy,onClick={request(p,newOperationId())}){Text(hiltechText("طلب اعتماد مستقل","Request independent approval"))}
            }
            "PENDING"->Text(hiltechText("في انتظار قرار المراجع.","Awaiting reviewer decision."))
            "APPROVED"->Text(hiltechText("معتمد؛ لم يُرحّل بعد. الترحيل يتطلب مسارًا مستقلاً وصلاحية معتمدة.","Approved; not yet posted. Posting requires the independent authorized route."))
            "POSTED"->HiltechKeyValue(hiltechText("تم الترحيل","Posted journal"),w.journalId.orEmpty())
            "BLOCKED"->Text(hiltechText("لا توجد فترة أو سياسة مراجعة مؤهلة.","No eligible period or configured review policy."))
            else->Text(hiltechText("الطلب يحتاج تصحيحًا قبل الترحيل.","The proposal needs correction before posting."))
        }
    }
    pendingPrepare?.let{input->
        Text(hiltechText("نتيجة حفظ القيد غير محسومة.","Proposal outcome unconfirmed."))
        OutlinedButton(enabled=!busy,onClick={prepare(input)}){Text(hiltechText("إعادة نفس طلب الحفظ","Retry same preparation"))}
    }
    pendingReview?.let{(p,op)->
        Text(hiltechText("نتيجة طلب المراجعة غير محسومة.","Review request outcome unconfirmed."))
        OutlinedButton(enabled=!busy,onClick={request(p,op)}){Text(hiltechText("إعادة نفس طلب المراجعة","Retry same review request"))}
    }
    if(busy)Text(hiltechText("جارٍ التحقق…","Checking source…"))
    if(error){
        Text(hiltechText("تعذر تأكيد المصدر أو الصلاحية أو نتيجة الطلب.","Source, authority or outcome could not be confirmed."),color=MaterialTheme.colorScheme.error)
        TextButton(enabled=!busy,onClick=onReauthenticate){Text(hiltechText("تأكيد تسجيل الدخول","Confirm sign-in"))}
    }
}

@Composable
fun StocktakeShortageReviewSection(client:FinanceAccountingDeskApiClient,approvals:ApprovalApiClient,a:ApprovalRequestDto,
    installation:String,newOperationId:()->String,onReauthenticate:()->Unit,onRecorded:(String)->Unit)=key(a.approvalRequestId,a.subjectVersion){
    val scope=rememberCoroutineScope()
    var detail by remember{mutableStateOf<StocktakeShortageReviewDetailDto?>(null)}
    var checked by remember{mutableStateOf(false)}
    var note by remember{mutableStateOf("")}
    var pending by remember{mutableStateOf<ApprovalDecisionRequestDto?>(null)}
    var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf(false)}
    var revision by remember{mutableIntStateOf(0)}
    fun send(input:ApprovalDecisionRequestDto){
        if(busy)return
        pending=input;busy=true;error=false
        scope.launch{try{
            val result=approvals.decide(a.approvalRequestId,input,installation)
            val expected=if(input.decision=="APPROVE")"APPROVED" else "REJECTED"
            check(result.approvalRequestId==a.approvalRequestId&&result.state==expected)
            pending=null;onRecorded(result.state)
        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){error=true}finally{busy=false}}
    }
    LaunchedEffect(a.state,revision){
        if(a.state!="PENDING")return@LaunchedEffect
        busy=true;error=false
        try{detail=client.stocktakeShortageReview(a,installation);checked=false}
        catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){detail=null;error=true}finally{busy=false}
    }
    Text(hiltechText("مراجعة قيد نقص الجرد","Stocktake shortage journal review"),style=MaterialTheme.typography.titleLarge)
    if(a.state!="PENDING")Text(if(a.state=="APPROVED")hiltechText("الموافقة مسجلة؛ لم يتم الترحيل هنا.","Approval recorded; no posting here.")
        else hiltechText("القرار مسجل","Decision recorded"))
    else{
        detail?.let{d->
            ShortageBasis(d.proposal.basis);ShortageProposal(d.proposal)
            Text(hiltechText("الموافقة لا ترحّل القيد ولا تنفذ حركة مخزون أو نقد.",
                "Approval does not post the journal or move stock or cash."))
            Row{
                Checkbox(checked=checked,onCheckedChange={checked=it},enabled=!busy&&pending==null)
                Text(hiltechText("راجعت الجرد المعتمد والكمية والتكلفة والحسابين والفترة والمعالجة.","I reviewed the approved count, quantity, cost, accounts, period and treatment."))
            }
            OutlinedTextField(note,{note=it.take(1000)},Modifier.fillMaxWidth(),enabled=!busy&&pending==null,
                label={Text(hiltechText("ملاحظة المراجع — سبب الرفض مطلوب","Review note — rejection reason required"))})
            if(pending==null)Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                OutlinedButton(enabled=!busy&&checked,onClick={send(ApprovalDecisionRequestDto(newOperationId(),"APPROVE",note.trim().ifBlank{null}))}){
                    Text(hiltechText("اعتماد القيد","Approve journal"))
                }
                OutlinedButton(enabled=!busy&&note.isNotBlank(),onClick={send(ApprovalDecisionRequestDto(newOperationId(),"REJECT",note.trim()))}){
                    Text(hiltechText("رفض","Reject"))
                }
            }
        }
        pending?.let{input->
            Text(hiltechText("نتيجة القرار غير مؤكدة.","Decision outcome unconfirmed."))
            OutlinedButton(enabled=!busy,onClick={send(input)}){Text(hiltechText("إعادة نفس القرار","Retry same decision"))}
        }
        if(busy)Text(hiltechText("جارٍ التحقق…","Checking source…"))
        if(error){
            Text(hiltechText("لم يتأكد القرار أو الوصول للمراجعة.","Decision or current review access could not be confirmed."),color=MaterialTheme.colorScheme.error)
            TextButton(enabled=!busy,onClick=onReauthenticate){Text(hiltechText("تأكيد تسجيل الدخول","Confirm sign-in"))}
            if(pending==null)TextButton(enabled=!busy,onClick={revision++}){Text(hiltechText("تحديث","Refresh"))}
        }
    }
}
