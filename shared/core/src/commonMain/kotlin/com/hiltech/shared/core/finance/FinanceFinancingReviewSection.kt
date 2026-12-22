package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalDecisionRequestDto
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
@Composable
fun FinanceFinancingReviewSection(client:FinanceFinancingReviewApiClient,approvals:ApprovalApiClient,a:ApprovalRequestDto,
    installation:String,newOperationId:()->String,exportDocument:suspend(String,String,ByteArray,String)->Boolean,
    onReauthenticate:()->Unit,onRecorded:(String)->Unit)=key(a.approvalRequestId,a.subjectVersion){
    val scope=rememberCoroutineScope()
    var detail by remember{mutableStateOf<FinancingReviewDetailDto?>(null)}
    var saved by remember{mutableStateOf(false)}
    var acknowledged by remember{mutableStateOf(false)}
    var reason by remember{mutableStateOf("")}
    var pending by remember{mutableStateOf<ApprovalDecisionRequestDto?>(null)}
    var busy by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf(false)}
    var revision by remember{mutableIntStateOf(0)}
    fun act(block:suspend()->Unit){
        if(busy)return
        busy=true;error=false
        scope.launch{try{block()}catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){error=true}finally{busy=false}}
    }
    LaunchedEffect(a.state,revision){
        if(a.state!="PENDING")return@LaunchedEffect
        busy=true;error=false
        try{
            val fresh=client.detail(a,installation)
            if(fresh!=detail){saved=false;acknowledged=false}
            detail=fresh
        }catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){detail=null;error=true}finally{busy=false}
    }
    fun send(request:ApprovalDecisionRequestDto){
        pending=request
        act{
            val result=approvals.decide(a.approvalRequestId,request,installation)
            val expected=if(request.decision=="APPROVE")"APPROVED" else "REJECTED"
            check(result.approvalRequestId==a.approvalRequestId&&result.state==expected)
            pending=null;onRecorded(result.state)
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()){
        Text(hiltechText("مراجعة حركة التمويل","Financing movement review"),style=MaterialTheme.typography.titleLarge)
        if(a.state!="PENDING"){
            Text(if(a.state=="APPROVED")hiltechText("تم تسجيل الموافقة","Approval recorded")
                else if(a.state=="REJECTED")hiltechText("تم تسجيل الرفض","Rejection recorded")else a.state)
        }else{
            detail?.let{d->
                val source=d.draft
                Text(if(source.movementKind=="PRINCIPAL_REPAY")hiltechText("سداد أصل قرض","Principal repayment")else hiltechText("استلام تمويل","Receipt"),style=MaterialTheme.typography.titleMedium)
                Text(source.funderReference.orEmpty(),style=MaterialTheme.typography.titleMedium)
                Text(source.amount+" "+source.currency,style=MaterialTheme.typography.headlineSmall)
                HiltechKeyValue(hiltechText("مرجع الاتفاق","Agreement"),source.agreementReference.orEmpty())
                HiltechKeyValue(hiltechText("نوع التمويل","Financing type"),when(source.financingKind){
                    "OWNER_CAPITAL"->hiltechText("رأس مال","Capital contribution")
                    "OWNER_LOAN"->hiltechText("قرض المالك","Owner loan")
                    "EXTERNAL_LOAN"->hiltechText("قرض خارجي","External loan")
                    else->source.financingKind.orEmpty()
                })
                HiltechKeyValue(hiltechText("المبلغ المعتمد","Authorized amount"),d.authorizedAmount+" "+source.currency)
                HiltechKeyValue(hiltechText("الحركة البنكية","Bank movement"),source.bankReference.orEmpty()+" · "+source.bookedOn.orEmpty())
                HiltechKeyValue(hiltechText("إجمالي الحركة","Bank movement total"),d.bankAmount+" "+source.currency)
                Text(hiltechText("الموافقة لا تعني تنفيذ تحويل أو ترحيل قيد. راجع مستند الحركة قبل القرار.",
                    "Approval does not transfer money or post a journal. Review the movement proof before deciding."))
                OutlinedButton(enabled=!busy&&pending==null,onClick={act{
                    val fresh=client.detail(a,installation);check(fresh==d)
                    val proof=client.document(d,installation)
                    val bytes=Base64.Default.decode(proof.base64)
                    check(bytes.size.toLong()==proof.sizeBytes)
                    val ext=when(proof.contentType){"application/pdf"->"pdf";"image/png"->"png";else->"jpg"}
                    saved=exportDocument("financing-receipt-"+d.approvalRequestId.take(8)+"."+ext,proof.contentType,bytes,proof.sha256)
                    acknowledged=false
                }}){Text(if(saved)hiltechText("حفظ نسخة أخرى من المستند","Save another copy of proof")
                    else hiltechText("حفظ المستند الموثّق للاطلاع","Save verified proof for review"))}
                if(saved)Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(checked=acknowledged,onCheckedChange={acknowledged=it},enabled=!busy&&pending==null)
                    Text(hiltechText("اطلعت على المستند وطابقت الاتفاق والمبلغ والحركة.","I reviewed the proof, agreement, amount and bank movement."))
                }
                OutlinedTextField(reason,{reason=it.take(1000)},Modifier.fillMaxWidth(),enabled=!busy&&pending==null,
                    label={Text(hiltechText("ملاحظات المراجعة · سبب الرفض مطلوب","Review note · required for rejection"))})
                if(pending==null){
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        Button(enabled=!busy&&saved&&acknowledged,onClick={
                            send(ApprovalDecisionRequestDto(newOperationId(),"APPROVE",reason.trim().ifBlank{null}))
                        }){Text(hiltechText("اعتماد الحركة","Approve movement"))}
                        OutlinedButton(enabled=!busy&&reason.isNotBlank(),onClick={
                            send(ApprovalDecisionRequestDto(newOperationId(),"REJECT",reason.trim()))
                        }){Text(hiltechText("رفض","Reject"))}
                    }
                }
            }
            pending?.let{request->
                Text(hiltechText("نتيجة القرار غير محسومة. تحقق من السجل أو أعد نفس الطلب.",
                    "Decision outcome is unconfirmed. Check the record or retry the same request."))
                OutlinedButton(enabled=!busy,onClick={act{
                    val receipt=client.completed(a.approvalRequestId,installation)
                    check(receipt.subjectId==a.subjectId&&receipt.subjectVersion==a.subjectVersion&&
                        receipt.state==if(request.decision=="APPROVE")"APPROVED" else "REJECTED")
                    pending=null;onRecorded(receipt.state)
                }}){Text(hiltechText("تحقق من القرار المسجل","Check recorded decision"))}
                OutlinedButton(enabled=!busy,onClick={send(request)}){Text(hiltechText("إعادة نفس القرار","Retry same decision"))}
            }
            if(busy)Text(hiltechText("جارٍ التحقق من المصدر…","Checking source…"))
            if(error){
                Text(hiltechText("تعذر تأكيد النتيجة أو صلاحية الطلب الحالي.","The result or current review access could not be confirmed."),
                    color=MaterialTheme.colorScheme.error)
                TextButton(enabled=!busy,onClick=onReauthenticate){Text(hiltechText("تأكيد تسجيل الدخول","Confirm sign-in"))}
                if(pending==null)TextButton(enabled=!busy,onClick={revision++}){Text(hiltechText("تحديث","Refresh"))}
            }
        }
    }
}
