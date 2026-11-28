package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.evidence.EvidenceMetadataDto
import com.hiltech.shared.core.procurement.ServiceSelectedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable private fun financingTypeLabel(kind:String?)=when(kind){
    "OWNER_CAPITAL"->hiltechText("مساهمة رأس مال","Capital contribution")
    "OWNER_LOAN"->hiltechText("قرض من المالك","Owner loan")
    "EXTERNAL_LOAN"->hiltechText("قرض خارجي","External loan")
    else->hiltechText("مصدر تمويل","Financing source")
}
@Composable private fun financingStateLabel(state:String)=when(state){
    "DRAFT"->hiltechText("مسودة · المستند مطلوب","Draft · proof required")
    "PROPOSED"->hiltechText("جاهز لطلب المراجعة","Ready to request review")
    "PENDING"->hiltechText("بانتظار الاعتماد","Awaiting approval")
    "APPROVED"->hiltechText("معتمد · ينتظر التسجيل","Approved · awaiting recording")
    "RECORDED"->hiltechText("مسجل · الترحيل منفصل","Recorded · posting is separate")
    "REJECTED"->hiltechText("مرفوض","Rejected")
    else->hiltechText("يحتاج مراجعة المصدر","Needs source review")
}
@Composable internal fun FinanceFinancingReceiptSection(identity:String,org:String,installation:String,
    api:FinanceFinancingReceiptApiClient,evidence:EvidenceApiClient,pickDocument:suspend()->ServiceSelectedFile?,
    newOperationId:()->String){
    val scope=rememberCoroutineScope()
    var sources by remember(identity,org,installation){mutableStateOf<FinancingSourcePageDto?>(null)}
    var banks by remember(identity,org,installation){mutableStateOf<FinancingBankPageDto?>(null)}
    var recent by remember(identity,org,installation){mutableStateOf<List<FinancingReceiptStatusDto>>(emptyList())}
    var movement by remember(identity,org,installation){mutableStateOf("RECEIPT")}
    var sourceId by remember(identity,org,installation){mutableStateOf("")}
    var bankId by remember(identity,org,installation){mutableStateOf("")}
    var amount by remember(identity,org,installation){mutableStateOf("")}
    var current by remember(identity,org,installation){mutableStateOf<FinancingReceiptStatusDto?>(null)}
    var file by remember(identity,org,installation){mutableStateOf<ServiceSelectedFile?>(null)}
    var proof by remember(identity,org,installation){mutableStateOf<EvidenceMetadataDto?>(null)}
    var pendingBegin by remember(identity,org,installation){mutableStateOf<FinancingReceiptBeginDto?>(null)}
    var reserveOp by remember(identity,org,installation){mutableStateOf<String?>(null)}
    var finalizeOp by remember(identity,org,installation){mutableStateOf<String?>(null)}
    var prepareOp by remember(identity,org,installation){mutableStateOf<String?>(null)}
    var reviewOp by remember(identity,org,installation){mutableStateOf<String?>(null)}
    var busy by remember(identity,org,installation){mutableStateOf(false)}
    var failed by remember(identity,org,installation){mutableStateOf(false)}
    fun act(block:suspend()->Unit){
        if(busy)return
        busy=true;failed=false
        scope.launch{try{block()}catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){failed=true}finally{busy=false}}
    }
    suspend fun refresh(){
        sources=api.sources(org,0,installation,movement)
        recent=api.mine(org,installation)
        check(recent.all{it.draft.preparedBy.equals(identity,true)})
    }
    fun clearAttachment(){file=null;proof=null;reserveOp=null;finalizeOp=null;prepareOp=null;reviewOp=null}
    LaunchedEffect(identity,org,installation){
        busy=true;failed=false
        try{refresh()}catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){failed=true}
        finally{busy=false}
    }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)){
        Text(hiltechText("حركات التمويل","Financing movements"),style=MaterialTheme.typography.titleLarge)
        Text(hiltechText("اختر اتفاق التمويل وحركة بنك مؤكدة. الاستلام والسداد يسجلان أثرًا مثبتًا ولا ينفذان تحويلًا.",
            "Select a financing agreement and confirmed bank movement. Receipt and repayment record confirmed facts, never initiate transfers."))
        val active=current
        if(active==null){
            HiltechPanel(Modifier.fillMaxWidth()){
                Text(hiltechText("متابعة العمليات المحفوظة","Resume saved receipts"),style=MaterialTheme.typography.titleMedium)
                if(recent.isEmpty())Text(hiltechText("لا توجد مسودات محفوظة في القائمة المحملة.","No saved receipts in the loaded list."))
                recent.take(100).forEach{s->
                    OutlinedButton(enabled=!busy&&pendingBegin==null,modifier=Modifier.fillMaxWidth(),onClick={act{
                        val loaded=api.status(org,s.draft.id,installation)
                        check(loaded.draft.preparedBy.equals(identity,true));clearAttachment();current=loaded
                    }}){Column(Modifier.fillMaxWidth()){Text(s.draft.funderReference.orEmpty()+" · "+s.draft.amount+" "+s.draft.currency)
                        Text((if(s.draft.movementKind=="PRINCIPAL_REPAY")hiltechText("سداد أصل قرض","Principal repayment")else hiltechText("استلام تمويل","Receipt"))+" · "+s.draft.agreementReference.orEmpty()+" · "+financingStateLabel(s.state),style=MaterialTheme.typography.bodySmall)}}
                }
                TextButton(enabled=!busy&&pendingBegin==null,onClick={act{refresh();sourceId="";bankId="";banks=null}}){
                    Text(hiltechText("تحديث السجلات","Refresh records"))}
            }
            HiltechPanel(Modifier.fillMaxWidth()){
                Text(hiltechText("تجهيز حركة جديدة","Prepare a financing movement"),style=MaterialTheme.typography.titleMedium)
                val editable=!busy&&pendingBegin==null
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    listOf("RECEIPT","PRINCIPAL_REPAY").forEach{kind->
                        OutlinedButton(enabled=editable&&movement!=kind,onClick={
                            movement=kind;sourceId="";bankId="";amount="";banks=null;sources=null
                            act{sources=api.sources(org,0,installation,kind)}
                        }){Text(if(kind=="RECEIPT")hiltechText("استلام","Receipt")else hiltechText("سداد أصل قرض","Repay principal"))}
                    }
                }
                val page=sources?.takeIf{it.movementKind==movement}
                HiltechRecordPicker(hiltechText("اتفاق التمويل","Financing agreement"),sourceId,
                    page?.records.orEmpty().map{HiltechRecordChoice(it.id,it.funderReference,it.agreementReference+" · "+it.remainingAmount+" "+it.currency)},
                    onChange={id->sourceId=id;bankId="";banks=null;amount="";act{banks=api.banks(org,id,0,installation,movement)}},
                    allowKnownReference=false,allowClear=false,enabled=editable)
                if(page!=null&&(page.hasMore||page.offset>0)){
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        TextButton(enabled=editable&&page.offset>0,onClick={act{sources=api.sources(org,(page.offset-50).coerceAtLeast(0),installation,movement);sourceId="";bankId="";banks=null}}){Text(hiltechText("السابق","Previous"))}
                        TextButton(enabled=editable&&page.hasMore,onClick={act{sources=api.sources(org,page.offset+50,installation,movement);sourceId="";bankId="";banks=null}}){Text(hiltechText("التالي","Next"))}
                    }
                }
                val source=page?.records?.singleOrNull{it.id==sourceId}
                source?.let{s->
                    HiltechKeyValue(hiltechText("نوع التمويل","Financing type"),financingTypeLabel(s.financingKind))
                    HiltechKeyValue(if(movement=="RECEIPT")hiltechText("المتبقي من الاتفاق","Agreement remaining")else hiltechText("الأصل المتاح للسداد","Repayable principal"),s.remainingAmount+" "+s.currency)
                    val bankPage=banks?.takeIf{it.sourceId==sourceId&&it.movementKind==movement}
                    HiltechRecordPicker(if(movement=="RECEIPT")hiltechText("الحركة البنكية الواردة","Incoming bank movement")else hiltechText("الحركة البنكية الصادرة","Outgoing bank movement"),bankId,
                        bankPage?.records.orEmpty().filter{it.currency==s.currency}.map{HiltechRecordChoice(it.id,it.bankName+" · "+it.bookedOn,it.reference+" · "+it.availableAmount+" "+it.currency)},
                        onChange={bankId=it;amount=""},allowKnownReference=false,allowClear=false,enabled=editable)
                    if(bankPage==null||bankPage.records.isEmpty())Text(hiltechText("لا توجد حركة مؤكدة متاحة في الصفحة الحالية.","No eligible confirmed movement in this page."))
                    if(bankPage!=null&&(bankPage.hasMore||bankPage.offset>0)){
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                            TextButton(enabled=editable&&bankPage.offset>0,onClick={act{banks=api.banks(org,s.id,(bankPage.offset-50).coerceAtLeast(0),installation,movement);bankId=""}}){Text(hiltechText("السابق","Previous"))}
                            TextButton(enabled=editable&&bankPage.hasMore,onClick={act{banks=api.banks(org,s.id,bankPage.offset+50,installation,movement);bankId=""}}){Text(hiltechText("التالي","Next"))}
                        }
                    }
                    bankPage?.records?.singleOrNull{it.id==bankId}?.let{b->
                        HiltechKeyValue(hiltechText("المتاح من الحركة","Available movement amount"),b.availableAmount+" "+b.currency)
                    }
                }
                OutlinedTextField(amount,{amount=it.take(25)},Modifier.fillMaxWidth(),enabled=editable,singleLine=true,
                    label={Text(if(movement=="RECEIPT")hiltechText("المبلغ المستلم","Receipt amount")else hiltechText("أصل القرض المسدد دون فوائد","Principal paid, excluding interest"))})
                if(pendingBegin!=null)Text(hiltechText("نتيجة تجهيز المسودة غير محسومة؛ أعد نفس الطلب.","Draft result not confirmed; retry the same request."))
                val ready=source!=null&&banks?.records?.any{it.id==bankId&&it.currency==source.currency}==true&&settlementCanonicalAmount(amount)!=null
                Button(enabled=!busy&&(ready||pendingBegin!=null),onClick={
                    val input=pendingBegin?:FinancingReceiptBeginDto(newOperationId(),sourceId,bankId,amount,movement).also{pendingBegin=it}
                    act{val d=api.begin(org,input,installation);check(d.preparedBy.equals(identity,true))
                        current=api.status(org,d.id,installation);pendingBegin=null;clearAttachment()}
                }){Text(if(pendingBegin==null)hiltechText("حفظ مسودة الحركة","Save movement draft") else hiltechText("إعادة نفس الطلب","Retry same request"))}
            }
        } else {
            val d=active.draft
            HiltechPanel(Modifier.fillMaxWidth()){
                Text(d.funderReference.orEmpty(),style=MaterialTheme.typography.titleMedium)
                Text(d.amount+" "+d.currency,style=MaterialTheme.typography.headlineSmall)
                HiltechKeyValue(hiltechText("نوع الحركة","Movement"),if(d.movementKind=="PRINCIPAL_REPAY")hiltechText("سداد أصل قرض","Principal repayment")else hiltechText("استلام تمويل","Receipt"))
                HiltechKeyValue(hiltechText("الحالة","Status"),financingStateLabel(active.state))
                HiltechKeyValue(hiltechText("الاتفاق","Agreement"),d.agreementReference.orEmpty())
                HiltechKeyValue(hiltechText("الحركة البنكية","Bank reference"),d.bankReference.orEmpty()+" · "+d.bookedOn.orEmpty())
                active.approvalRequestId?.let{HiltechKeyValue(hiltechText("مرجع الموافقة","Approval reference"),it)}
                active.recordId?.let{HiltechKeyValue(hiltechText("مرجع التسجيل","Recorded reference"),it)}
                if(active.state=="DRAFT"){
                    OutlinedButton(enabled=!busy&&reserveOp==null,onClick={act{
                        val picked=pickDocument()
                        if(picked!=null){check(financingFileValid(picked));file=picked;proof=null}
                    }}){Text(hiltechText("اختيار مستند الحركة","Choose movement proof"))}
                    file?.let{f->
                        Text(f.originalFileName+" · "+f.bytes.size+" B")
                        if(proof==null)Button(enabled=!busy,onClick={
                            val reserve=reserveOp?:newOperationId().also{reserveOp=it}
                            val finalize=finalizeOp?:newOperationId().also{finalizeOp=it}
                            act{proof=uploadFinancingProof(evidence,d,f,reserve,finalize,installation)}
                        }){Text(hiltechText("رفع المستند والتحقق","Upload and verify proof"))}
                    }
                    proof?.let{p->
                        Text(hiltechText("المستند محفوظ ومؤكد","Proof stored and verified"),color=MaterialTheme.colorScheme.primary)
                        Button(enabled=!busy,onClick={
                            val op=prepareOp?:newOperationId().also{prepareOp=it}
                            act{current=api.prepare(org,d,FinancingReceiptPrepareDto(op,p.evidenceId,p.sha256),installation)}
                        }){Text(hiltechText("تجهيز الطلب للمراجعة","Prepare request for review"))}
                    }
                }
                if(active.state=="PROPOSED"){
                    Button(enabled=!busy,onClick={val op=reviewOp?:newOperationId().also{reviewOp=it}
                        act{current=api.review(org,d.id,op,installation)}
                    }){Text(hiltechText("إرسال للمراجعة المستقلة","Request independent review"))}
                }
                if(active.state=="APPROVED")Text(hiltechText("متاح للمسؤول المخول في إتمام العمليات المالية.","Available to the authorized operator in the completion desk."))
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    TextButton(enabled=!busy,onClick={act{current=api.status(org,d.id,installation)}}){Text(hiltechText("تحديث الحالة","Refresh status"))}
                    TextButton(enabled=!busy,onClick={act{refresh();current=null;clearAttachment();sourceId="";bankId="";amount="";banks=null}}){Text(hiltechText("العودة للسجلات","Back to receipts"))}
                }
            }
        }
        if(busy)Text(hiltechText("جارٍ التحقق من المصدر…","Checking source…"))
        if(failed)Text(hiltechText("لم يؤكد المصدر نتيجة الطلب. تحقق من السجل أو أعد نفس الطلب.","The source did not confirm the result. Check the record or retry the same request."),color=MaterialTheme.colorScheme.error)
    }
}
