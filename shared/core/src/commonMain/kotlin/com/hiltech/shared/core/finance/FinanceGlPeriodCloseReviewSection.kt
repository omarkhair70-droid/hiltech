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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.approval.ApprovalApiClient
import com.hiltech.shared.core.approval.ApprovalDecisionRequestDto
import com.hiltech.shared.core.approval.ApprovalRequestDto
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.hiltechText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun FinanceGlPeriodCloseReviewSection(
    client: FinanceGlPeriodCloseApiClient,
    approvals: ApprovalApiClient,
    approval: ApprovalRequestDto,
    installation: String,
    newOperationId: () -> String,
    onReauthenticate: () -> Unit,
    onRecorded: (String) -> Unit,
) = key(approval.approvalRequestId, approval.subjectVersion) {
    val jobs = rememberCoroutineScope()
    var detail by remember { mutableStateOf<FinanceGlPeriodCloseReviewDetailDto?>(null) }
    var reviewed by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<ApprovalDecisionRequestDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }

    LaunchedEffect(client, approval.state, revision) {
        if (approval.state != "PENDING") return@LaunchedEffect
        busy = true
        failed = false
        detail = null
        reviewed = false
        try {
            detail = client.review(approval, installation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }

    fun send(input: ApprovalDecisionRequestDto) {
        if (busy) return
        pending = input
        busy = true
        failed = false
        jobs.launch {
            try {
                val result = approvals.decide(approval.approvalRequestId, input, installation)
                val expected = if (input.decision == "APPROVE") "APPROVED" else "REJECTED"
                check(result.approvalRequestId == approval.approvalRequestId && result.state == expected)
                pending = null
                onRecorded(result.state)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }

    Text(hiltechText("مراجعة إقفال الفترة", "Period close review"), style = MaterialTheme.typography.titleLarge)
    if (approval.state != "PENDING") {
        Text(if (approval.state == "APPROVED")
            hiltechText("تم تسجيل الموافقة. يُنفّذ الإقفال من مكتب العمليات المالية.", "Approval recorded. Finance operators execute the close separately.")
        else hiltechText("تم تسجيل القرار", "Decision recorded"))
    } else {
        detail?.let { current ->
            HiltechKeyValue(hiltechText("الفترة المحاسبية", "Accounting period"), "${current.dateStart} – ${current.dateEnd}")
            HiltechKeyValue(hiltechText("عدد القيود المرحلة", "Posted journals"), current.snapshot.journalCount.toString())
            HiltechKeyValue(hiltechText("بصمة الدفتر", "Ledger fingerprint"), current.snapshot.ledgerSnapshotSha256)
            current.snapshot.companyCertificationId?.let {
                HiltechKeyValue(hiltechText("شهادة مطابقة الفترة", "Period reconciliation certificate"), it)
            }
            current.snapshot.checklistSha256?.let { digest ->
                HiltechKeyValue(hiltechText("بصمة قائمة الفحوصات", "Checklist fingerprint"), digest)
                FinancePeriodChecks(current.snapshot.checks)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(reviewed, { reviewed = it }, enabled = !busy && pending == null)
                Text(if (current.snapshot.checklistSha256 != null)
                    hiltechText("راجعت الفترة والدفتر ونتائج الفحوصات.", "I reviewed the period, ledger, and checklist results.")
                else hiltechText("راجعت الفترة ونسخة الدفتر المعروضة.", "I reviewed this period and ledger snapshot."))
            }
            OutlinedTextField(note, { note = it.take(1000) }, Modifier.fillMaxWidth(),
                enabled = !busy && pending == null,
                label = { Text(hiltechText("ملاحظة المراجع · سبب الرفض مطلوب", "Review note · required for rejection")) })
            if (pending == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy && reviewed, onClick = {
                        send(ApprovalDecisionRequestDto(newOperationId(), "APPROVE", note.trim().ifBlank { null }))
                    }) { Text(hiltechText("اعتماد طلب الإقفال", "Approve close request")) }
                    OutlinedButton(enabled = !busy && note.isNotBlank(), onClick = {
                        send(ApprovalDecisionRequestDto(newOperationId(), "REJECT", note.trim()))
                    }) { Text(hiltechText("رفض", "Reject")) }
                }
            }
        }
        if (busy) Text(hiltechText("جارٍ التحقق…", "Checking source…"))
        if (failed) {
            Text(hiltechText("تعذر تأكيد المراجعة أو تسجيل القرار.", "The review or decision could not be confirmed."),
                color = MaterialTheme.colorScheme.error)
            pending?.let { input ->
                OutlinedButton(enabled = !busy, onClick = { send(input) }) {
                    Text(hiltechText("إعادة نفس القرار", "Retry same decision"))
                }
            } ?: TextButton(enabled = !busy, onClick = { revision++ }) { Text(hiltechText("تحديث", "Refresh")) }
            TextButton(enabled = !busy, onClick = onReauthenticate) { Text(hiltechText("تأكيد تسجيل الدخول", "Confirm sign-in")) }
        }
    }
}
