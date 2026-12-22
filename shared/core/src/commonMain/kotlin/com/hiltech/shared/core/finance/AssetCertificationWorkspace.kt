package com.hiltech.shared.core.finance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import com.hiltech.shared.core.design.HiltechStateTag
import com.hiltech.shared.core.design.HiltechStateTone
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val ASSET_CERTIFICATION_REVIEW = "FINANCE_ASSET_CERTIFICATION"

@Serializable
internal data class AssetCertificationAmountDto(
    val account: String,val currency: String,val kind: String,val registerAmount: String,val ledgerAmount: String,
)
@Serializable
internal data class AssetCertificationTotalDto(
    val currency: String,val gross: String,val accumulated: String,val net: String,
)
@Serializable
internal data class AssetCertificationDto(
    val organizationId: String,val periodId: String,val dateStart: String,val dateEnd: String,
    val snapshot: String,val balanced: Boolean,val canRequest: Boolean,val state: String,
    val rows: List<AssetCertificationAmountDto>,val totals: List<AssetCertificationTotalDto>,
    val approvalId: String? = null,val approvalSubjectId: String? = null,
)
@Serializable
internal data class AssetCertificationRequestDto(val operationId: String,val snapshot: String)

@Composable
internal fun AssetCertificationRegister(
    api: FinancePaymentPreflightApiClient,org: String,device: String,periods: List<FinanceDeskPeriodDto>,
    newOperation: () -> String,reauthenticate: () -> Unit,
) = key(api,org,device) {
    val scope=rememberCoroutineScope()
    var periodId by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<AssetCertificationDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<AssetCertificationRequestDto?>(null) }
    val period=periods.singleOrNull { it.id==periodId }
    LaunchedEffect(period?.id,reload) {
        report=null
        failure=false
        if(period==null) return@LaunchedEffect
        busy=true
        try {
            report=api.assetCertification(org,period.id,device)
        } catch(e: CancellationException) {
            throw e
        } catch(e: HiltechApiException) {
            if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
            failure=true
        } catch(_: Exception) {
            failure=true
        } finally {
            busy=false
        }
    }
    fun submit(input: AssetCertificationRequestDto) {
        val selected=period?.id ?: return
        pending=input
        busy=true
        failure=false
        scope.launch {
            try {
                report=api.assetCertification(org,selected,device,input)
                pending=null
            } catch(e: CancellationException) {
                throw e
            } catch(e: HiltechApiException) {
                if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
                if(e.httpStatus in setOf(400,403,404,409,422)) {
                    pending=null
                    report=null
                }
                failure=true
            } catch(_: Exception) {
                failure=true
            } finally {
                busy=false
            }
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement=Arrangement.spacedBy(9.dp)) {
            Text(hiltechText("مطابقة سجل الأصول","Asset register reconciliation"),style=MaterialTheme.typography.titleMedium)
            HiltechRecordPicker(hiltechText("الفترة المحاسبية","Accounting period"),periodId,
                periods.map { HiltechRecordChoice(it.id,"${it.dateStart} — ${it.dateEnd}") },
                {periodId=it},allowKnownReference=false,enabled=!busy && pending==null)
            val current=report?.takeIf { it.periodId==periodId && it.organizationId==org }
            current?.let { result ->
                AssetCertificationFacts(result)
                if(result.canRequest && pending==null) OutlinedButton(enabled=!busy,onClick={
                    submit(AssetCertificationRequestDto(newOperation(),result.snapshot))
                }) { Text(hiltechText("طلب اعتماد المطابقة","Request reconciliation approval")) }
            }
            if(busy) Text(hiltechText("جارٍ قراءة المطابقة…","Loading reconciliation…"))
            if(failure) Text(hiltechText("تعذر إتمام الطلب. راجع الرصيد الحالي قبل تقديم طلب جديد.",
                "The request could not finish. Review the current balances before submitting a new request."),
                color=MaterialTheme.colorScheme.error)
            val retry=pending
            if(retry!=null) OutlinedButton(enabled=!busy,onClick={submit(retry)}) {
                Text(hiltechText("إعادة نفس الطلب","Retry this request"))
            } else if(period!=null) OutlinedButton(enabled=!busy,onClick={reload++}) {
                Text(hiltechText("تحديث المطابقة","Refresh reconciliation"))
            }
        }
    }
}

@Composable
internal fun AssetCertificationReview(
    api: ApprovalApiClient,approval: ApprovalRequestDto,device: String,newOperation: () -> String,
    reauthenticate: () -> Unit,recorded: (String) -> Unit,
) = key(api,approval.approvalRequestId,device) {
    val scope=rememberCoroutineScope()
    var report by remember { mutableStateOf<AssetCertificationDto?>(null) }
    var reason by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    LaunchedEffect(reload) {
        busy=true
        report=null
        failure=false
        try {
            report=api.assetCertificationReview(approval.approvalRequestId,device).also {
                check(it.approvalSubjectId==approval.subjectId && it.balanced)
            }
        } catch(e: CancellationException) {
            throw e
        } catch(e: HiltechApiException) {
            if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
            failure=true
        } catch(_: Exception) {
            failure=true
        } finally {
            busy=false
        }
    }
    fun decide(input: ApprovalDecisionRequestDto) {
        pending=input
        busy=true
        failure=false
        scope.launch {
            try {
                val result=api.decide(approval.approvalRequestId,input,device)
                check(result.approvalRequestId==approval.approvalRequestId)
                pending=null
                recorded(result.state)
            } catch(e: CancellationException) {
                throw e
            } catch(e: HiltechApiException) {
                if(e.httpStatus==401 || e.code=="REAUTH_REQUIRED") reauthenticate()
                if(e.httpStatus in setOf(400,403,404,409,422)) {
                    pending=null
                    report=null
                }
                failure=true
            } catch(_: Exception) {
                failure=true
            } finally {
                busy=false
            }
        }
    }
    report?.let {
        AssetCertificationFacts(it)
        OutlinedTextField(reason,{reason=it.take(500)},label={Text(hiltechText("سبب القرار","Decision reason"))},
            enabled=!busy && pending==null,modifier=Modifier.fillMaxWidth())
        if(pending==null) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled=!busy && reason.isNotBlank(),onClick={decide(ApprovalDecisionRequestDto(newOperation(),"APPROVE",reason.trim()))}) {
                Text(hiltechText("اعتماد المطابقة","Approve reconciliation"))
            }
            OutlinedButton(enabled=!busy && reason.isNotBlank(),onClick={decide(ApprovalDecisionRequestDto(newOperation(),"REJECT",reason.trim()))}) {
                Text(hiltechText("رفض","Reject"))
            }
        }
    }
    val retry=pending
    if(retry!=null) OutlinedButton(enabled=!busy,onClick={decide(retry)}) { Text(hiltechText("إعادة نفس القرار","Retry this decision")) }
    else if (failure) OutlinedButton(enabled=!busy,onClick={reload++}) { Text(hiltechText("تحديث أساس القرار","Refresh the review basis")) }
}

@Composable
private fun AssetCertificationFacts(view: AssetCertificationDto) {
    val label=when(view.state) {
        "CERTIFIED" -> hiltechText("مطابقة معتمدة","Reconciliation approved")
        "PENDING" -> hiltechText("بانتظار المراجع المستقل","Awaiting independent reviewer")
        "RECONCILED" -> hiltechText("الأرصدة متطابقة","Balances match")
        else -> hiltechText("المطابقة تحتاج مراجعة","Reconciliation needs review")
    }
    HiltechStateTag(label,if(view.state in setOf("CERTIFIED","RECONCILED")) HiltechStateTone.CURRENT else HiltechStateTone.ATTENTION)
    Text("${view.dateStart} — ${view.dateEnd}",style=MaterialTheme.typography.bodySmall)
    view.totals.forEach { row ->
        Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(row.currency,style=MaterialTheme.typography.titleSmall)
            HiltechKeyValue(hiltechText("إجمالي تكلفة الأصول","Gross asset cost"),row.gross)
            HiltechKeyValue(hiltechText("مجمع الإهلاك","Accumulated depreciation"),row.accumulated)
            HiltechKeyValue(hiltechText("صافي القيمة الدفترية","Net carrying value"),row.net)
        }
    }
    view.rows.forEach { row ->
        Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text("${row.account} · ${row.currency}",style=MaterialTheme.typography.titleSmall)
            HiltechKeyValue(hiltechText("رصيد سجل الأصول","Asset register balance"),row.registerAmount)
            HiltechKeyValue(hiltechText("رصيد الأستاذ العام","General ledger balance"),row.ledgerAmount)
        }
    }
}
