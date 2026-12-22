package com.hiltech.shared.core

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.field.FieldExecutionIntent
import com.hiltech.shared.core.field.FieldQueuedIntent
import com.hiltech.shared.core.local.PendingCommandStates
import com.hiltech.shared.core.work.TechnicianJobBundleDto

@Composable
internal fun FieldExecutionControls(
    bundle: TechnicianJobBundleDto,
    enabled: Boolean,
    pending: FieldQueuedIntent?,
    feedback: String?,
    onQueue: (FieldExecutionIntent, String?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(hiltechText("تنفيذ العمل", "Field execution"), style = MaterialTheme.typography.titleMedium)
        pending?.let { intent ->
            val action = when (intent.commandType) {
                "StartWork" -> hiltechText("بدء العمل", "Start work")
                "BlockWork" -> hiltechText("إيقاف العمل", "Block work")
                "ResumeWork" -> hiltechText("استئناف العمل", "Resume work")
                "SubmitWorkCompletion" -> hiltechText("تسليم العمل", "Submit work")
                else -> hiltechText("عملية ميدانية", "Field operation")
            }
            Text(action, style = MaterialTheme.typography.titleSmall)
            Text(fieldQueueAttention(intent.state, intent.lastResultCode)
                ?: hiltechText("محفوظة على الجهاز بانتظار تأكيد الخادم.", "Saved on this device and awaiting server confirmation."))
        }
        feedback?.let { Text(it) }
        if (!enabled) {
            Text(hiltechText("نسخة للقراءة فقط. اتصل بالإنترنت للتحقق من التكليف قبل تسجيل عملية جديدة.", "Read-only copy. Connect and verify the assignment before recording a new operation."))
        } else if (pending == null) {
            val action = when {
                bundle.lifecycleState == "ASSIGNED" &&
                    bundle.executionCapabilities.startOffline -> FieldExecutionIntent.START
                bundle.lifecycleState == "IN_PROGRESS" &&
                    bundle.executionCapabilities.blockOffline -> FieldExecutionIntent.BLOCK
                bundle.lifecycleState == "BLOCKED" &&
                    bundle.executionCapabilities.resumeOffline -> FieldExecutionIntent.RESUME
                else -> null
            }
            if (action == null) {
                Text(hiltechText("لا توجد عملية تنفيذ متاحة في الحالة الحالية.", "No field action is available in the current state."))
            } else {
                var explanation by remember(bundle.workOrderId, action) { mutableStateOf("") }
                if (action != FieldExecutionIntent.START) {
                    OutlinedTextField(
                        value = explanation,
                        onValueChange = { explanation = it.take(2000) },
                        label = {
                            Text(if (action == FieldExecutionIntent.BLOCK) {
                                hiltechText("سبب إيقاف العمل", "Reason for blocking work")
                            } else {
                                hiltechText("كيف تمت إزالة العائق؟", "How was the blocker resolved?")
                            })
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedButton(
                    onClick = { onQueue(action, explanation.takeIf { it.isNotBlank() }) },
                    enabled = action == FieldExecutionIntent.START || explanation.isNotBlank(),
                ) {
                    Text(when (action) {
                        FieldExecutionIntent.START -> hiltechText("حفظ بدء العمل", "Save start request")
                        FieldExecutionIntent.BLOCK -> hiltechText("حفظ إيقاف العمل", "Save block request")
                        FieldExecutionIntent.RESUME -> hiltechText("حفظ استئناف العمل", "Save resume request")
                    })
                }
                Text(hiltechText("يُحفظ الطلب على الجهاز أولًا. يطبق الخادم التغيير بعد التحقق.", "This saves the request on the device. The server applies it after verification."))
            }
        }
    }
}

@Composable
internal fun fieldQueueAttention(state: String, resultCode: String?): String? = when {
    state == PendingCommandStates.BLOCKED_BY_CONFLICT -> hiltechText(
        "توقفت المزامنة بسبب تعارض في عملية سابقة. راجعها مع المشرف. الطلب محفوظ على الجهاز.",
        "An earlier operation has a conflict. Review it with your supervisor. This request is saved on the device.",
    )
    resultCode == "DEPENDENCY_REJECTED" || resultCode == "DEPENDENCY_UNAVAILABLE" -> hiltechText(
        "تعذر إرسال الطلب بسبب عملية سابقة مرفوضة أو غير متاحة. راجعها مع المشرف. الطلب محفوظ على الجهاز.",
        "A required operation was rejected or is unavailable. Review it with your supervisor. This request is saved on the device.",
    )
    state == PendingCommandStates.CONFLICT -> hiltechText(
        "تغيرت بيانات العمل على الخادم. حدّث تفاصيل العمل وراجع الطلب مع المشرف. الطلب محفوظ على الجهاز.",
        "Work details changed on the server. Refresh them and review the request with your supervisor. This request is saved on the device.",
    )
    state == PendingCommandStates.FAILED_TERMINAL -> hiltechText(
        "لم يتم تطبيق الطلب. راجع حالة العمل مع المشرف. الطلب محفوظ على الجهاز.",
        "The request could not be applied. Review the work status with your supervisor. This request is saved on the device.",
    )
    resultCode == "REAUTH_REQUIRED" -> hiltechText(
        "سجّل الدخول لاستئناف المزامنة. الطلب محفوظ على الجهاز.",
        "Sign in to resume synchronization. This request is saved on the device.",
    )
    else -> null
}
