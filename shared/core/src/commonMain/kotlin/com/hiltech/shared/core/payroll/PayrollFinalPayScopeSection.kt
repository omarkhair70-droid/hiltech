package com.hiltech.shared.core.payroll

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import com.hiltech.shared.core.design.hiltechDateText
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PayrollFinalPayScopeSection(
    client: Payroll9b9cApiClient, org: String, period: String, device: String,
    operationId: (() -> String)?, canReview: Boolean,
) {
    var page by remember(org, period, device) { mutableStateOf<PayrollFinalPayScopesDto?>(null) }
    var selected by remember(org, period, device) { mutableStateOf("") }
    var document by remember(selected) { mutableStateOf("") }
    var pending by remember(org, period, device) { mutableStateOf<PayrollFinalPayScopeRequestDto?>(null) }
    var attempt by remember(org, period, device) { mutableIntStateOf(0) }
    var busy by remember(org, period, device) { mutableStateOf(false) }
    var failure by remember(org, period, device) { mutableStateOf(false) }
    val jobs = rememberCoroutineScope()

    LaunchedEffect(client, org, period, device, attempt) {
        try {
            page = client.finalPayScopes(period, device).also { check(it.matches(org, period)) }
            failure = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            page = null
            failure = true
        }
    }
    fun submit(request: PayrollFinalPayScopeRequestDto) {
        if (busy) return
        pending = request
        busy = true
        failure = false
        jobs.launch {
            try {
                val response = client.requestFinalPayScope(period, request, device)
                check(response.matches(org, period) && response.cases.any {
                    it.caseId == request.caseId && it.caseVersion == request.caseVersion && it.state in setOf("PENDING", "APPROVED")
                })
                page = response
                pending = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val status = (error as? HiltechApiException)?.httpStatus
                if (status in setOf(400, 403, 404, 409, 422)) {
                    pending = null
                    attempt++
                }
                failure = true
            } finally {
                busy = false
            }
        }
    }
    HiltechPanel(Modifier.fillMaxWidth()) {
        Text(hiltechText("مستحقات نهاية الخدمة", "Final pay"), style = MaterialTheme.typography.titleMedium)
        if (failure) Text(hiltechText("تعذّر تأكيد الطلب أو قراءة مصدره.", "The request or source could not be confirmed."),
            color = MaterialTheme.colorScheme.error)
        if (busy) CircularProgressIndicator()
        OutlinedButton(enabled = !busy && pending == null, onClick = { attempt++ }) { Text(hiltechText("تحديث", "Refresh")) }
        val rows = page?.cases
        if (rows != null && rows.isEmpty()) Text(hiltechText("لا توجد حالات في مدخلات هذه الفترة.", "No offboarding cases in this period's inputs."))
        if (!rows.isNullOrEmpty()) HiltechRecordPicker(
            hiltechText("ملف خروج الموظف", "Employee offboarding case"), selected,
            rows.map { HiltechRecordChoice(it.caseId, it.employeeName, hiltechDateText(it.lastWorkingDate)) },
            { selected = it }, allowKnownReference = false, enabled = !busy && pending == null,
        )
        val row = rows?.singleOrNull { it.caseId == selected }
        if (row != null) {
            HiltechKeyValue(hiltechText("اعتماد النطاق", "Scope approval"), finalPayScopeState(row.state))
            if (row.documents.isNotEmpty() && row.state in setOf("NOT_PREPARED", "STALE", "REJECTED", "CANCELLED", "SUPERSEDED") && operationId != null) {
                HiltechRecordPicker(hiltechText("مستند الموارد البشرية المتحقق منه", "Verified People document"), document,
                    row.documents.map { HiltechRecordChoice(it.id, it.title.orEmpty().ifBlank { hiltechText("موافقة نهاية الخدمة", "Final pay authorization") }, hiltechDateText(it.issuedOn)) },
                    { document = it }, allowKnownReference = false, enabled = !busy && pending == null)
                OutlinedButton(enabled = !busy && pending == null && row.documents.any { it.id == document },
                    onClick = { submit(PayrollFinalPayScopeRequestDto(operationId(), row.caseId, row.caseVersion, document)) }) {
                    Text(hiltechText("إرسال النطاق للاعتماد", "Request scope approval"))
                }
            } else if (page?.canPrepare == true && !row.sourcesReady) {
                Text(hiltechText("اعتمد مصادر التعويضات والمالية والسياسة النظامية لهذه الفترة من تبويب المصادر.",
                    "Approve this period's compensation, Finance and statutory policy in Sources."))
            } else if (page?.canPrepare == true && row.documents.isEmpty()) {
                Text(hiltechText("أضف مستند موافقة نهاية الخدمة إلى ملف الموظف واطلب التحقق منه.",
                    "File a final pay authorization in the employee's documents and have it verified."))
            }
            if (canReview) FinalPayReadiness(client, row, device, attempt)
        }
        pending?.let { request ->
            if (!busy) OutlinedButton(onClick = { submit(request) }) { Text(hiltechText("إعادة نفس الطلب", "Retry the same request")) }
        }
    }
}

@Composable
private fun FinalPayReadiness(client: Payroll9b9cApiClient, row: PayrollFinalPayScopeCaseDto, device: String, scopeRefresh: Int) {
    var report by remember(row.caseId, row.caseVersion, device) { mutableStateOf<PayrollFinalPayReadinessDto?>(null) }
    var problem by remember(row.caseId, row.caseVersion, device) { mutableStateOf(false) }
    var loading by remember(row.caseId, row.caseVersion, device) { mutableStateOf(true) }
    var attempt by remember(row.caseId, row.caseVersion, device) { mutableIntStateOf(0) }
    LaunchedEffect(client, row.caseId, row.caseVersion, device, attempt, scopeRefresh) {
        loading = true
        try {
            report = client.finalPayReadiness(row.caseId, device).also { check(it.matches(row)) }
            problem = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            report = null
            problem = true
        } finally {
            loading = false
        }
    }
    if (problem) Text(hiltechText("تعذّرت قراءة نتيجة الصرف لهذا الملف.", "Payment evidence for this case could not be read."))
    PayrollFinalPayReviewSection(report, loading, null, null, { attempt++ }, hostOwnsVerticalScroll = true)
}

@Composable
internal fun PayrollFinalPayScopeReview(
    api: ApprovalApiClient, approval: ApprovalRequestDto, device: String, newOperationId: () -> String,
    onReauthenticate: () -> Unit, onRecorded: (String) -> Unit,
) {
    var source by remember(approval.approvalRequestId) { mutableStateOf<PayrollFinalPayScopeReviewDto?>(null) }
    var attempt by remember(approval.approvalRequestId) { mutableIntStateOf(0) }
    var busy by remember(approval.approvalRequestId) { mutableStateOf(false) }
    var failed by remember(approval.approvalRequestId) { mutableStateOf(false) }
    var comment by remember(approval.approvalRequestId) { mutableStateOf("") }
    var pending by remember(approval.approvalRequestId) { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    val jobs = rememberCoroutineScope()
    LaunchedEffect(api, approval.approvalRequestId, device, attempt) {
        try {
            source = api.finalPayScopeReview(approval.approvalRequestId, device).also {
                check(it.scopeId == approval.subjectId && it.caseVersion > 0 &&
                    Regex("^[a-f0-9]{64}$").matches(it.documentSha256) && finalPayUuid(it.caseId))
            }
            failed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            source = null
            failed = true
        }
    }
    fun decide(request: ApprovalDecisionRequestDto) {
        if (busy) return
        pending = request
        busy = true
        failed = false
        jobs.launch {
            try {
                val response = api.decide(approval.approvalRequestId, request, device)
                check(response.approvalRequestId == approval.approvalRequestId && response.state in setOf("APPROVED", "REJECTED"))
                pending = null
                onRecorded(response.state)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(hiltechText("مراجعة نطاق المستحقات", "Review final pay scope"), style = MaterialTheme.typography.titleMedium)
        val item = source
        if (item != null) {
            HiltechKeyValue(hiltechText("الموظف", "Employee"), item.employeeName)
            HiltechKeyValue(hiltechText("آخر يوم عمل", "Last working day"), hiltechDateText(item.lastWorkingDate))
            HiltechKeyValue(hiltechText("فترة الرواتب", "Payroll period"), hiltechDateText(item.periodStart) + " – " + hiltechDateText(item.periodEnd))
            HiltechKeyValue(hiltechText("مستند الموارد البشرية", "Verified People document"), listOfNotNull(item.documentTitle, hiltechDateText(item.documentIssuedOn)).joinToString(" · "))
            HiltechKeyValue(hiltechText("مرجع التعويضات", "Compensation reference"), item.compensationReference)
            HiltechKeyValue(hiltechText("مرجع التسوية المالية", "Finance reference"), item.financeReference)
            HiltechKeyValue(hiltechText("المرجع النظامي", "Statutory reference"), item.statutoryReference)
            OutlinedTextField(comment, { comment = it.take(500) }, Modifier.fillMaxWidth(), enabled = !busy && pending == null,
                label = { Text(hiltechText("سبب القرار", "Decision reason")) })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (decision in listOf("APPROVE", "REJECT")) OutlinedButton(enabled = !busy && pending == null && comment.trim().isNotEmpty(),
                    onClick = { decide(ApprovalDecisionRequestDto(newOperationId(), decision, comment.trim())) }) {
                    Text(if (decision == "APPROVE") hiltechText("اعتماد النطاق", "Approve scope") else hiltechText("رفض", "Reject"))
                }
            }
        }
        if (failed) {
            Text(hiltechText("تعذّر تأكيد المراجعة.", "The review could not be confirmed."))
            OutlinedButton(enabled = !busy, onClick = onReauthenticate) { Text(hiltechText("تأكيد تسجيل الدخول", "Confirm sign-in")) }
            OutlinedButton(enabled = !busy, onClick = { pending?.let(::decide) ?: run { attempt++ } }) {
                Text(hiltechText("إعادة المحاولة", "Retry"))
            }
        }
    }
}

@Composable
private fun finalPayScopeState(value: String) = when (value) {
    "PENDING" -> hiltechText("بانتظار الاعتماد", "Awaiting approval")
    "APPROVED" -> hiltechText("النطاق معتمد", "Scope approved")
    "REJECTED" -> hiltechText("النطاق مرفوض", "Scope rejected")
    "NOT_PREPARED" -> hiltechText("لم يُقدّم بعد", "Not requested")
    "STALE", "CANCELLED", "SUPERSEDED" -> hiltechText("يلزم تحديث النطاق", "Scope needs updating")
    else -> hiltechText("غير متاح", "Unavailable")
}
