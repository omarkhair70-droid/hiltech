package com.hiltech.shared.core.finance

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.evidence.EvidenceMetadataDto
import com.hiltech.shared.core.evidence.FinalizeEvidenceRequestDto
import com.hiltech.shared.core.evidence.ReserveEvidenceUploadRequestDto
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.procurement.ServiceSelectedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class FinanceArPdfTarget {
    FINANCE_CLIENT_BILLING_MILESTONE,
    FINANCE_AR_ISSUED_INVOICE,
    FINANCE_CONTRACT_TERMINATION,
    FINANCE_SUPPLIER_CREDIT_NOTE_PDF,
}

private data class FinanceArPdfAttempt(
    val file: ServiceSelectedFile, val reserveId: String, val finalizeId: String,
    val reservedEvidence: EvidenceMetadataDto? = null,
)

@Composable
internal fun FinanceArPdfUpload(
    api: EvidenceApiClient?,
    pickDocument: (suspend () -> ServiceSelectedFile?)?,
    type: FinanceArPdfTarget,
    targetId: String,
    installationId: String,
    enabled: Boolean,
    newOperationId: () -> String,
    onReady: (String) -> Unit,
) {
    if (api == null || pickDocument == null || !financeLookupIdIsUuid(targetId)) return
    val chooseLabel = hiltechText("اختيار ملف PDF وإرفاقه", "Choose and attach PDF")
    val retryLabel = hiltechText("إعادة محاولة إرفاق نفس الملف", "Retry attaching this file")
    val busyLabel = hiltechText("جارٍ التحقق من الملف…", "Verifying document…")
    val wrongFile = hiltechText("اختر مستند PDF بحجم يصل إلى 16 ميجابايت.", "Choose a PDF document up to 16 MiB.")
    val uploadFailure = hiltechText("تعذر إرفاق المستند بهذا السجل. راجع صلاحيتك أو أعد المحاولة.",
        "Could not attach this document to the record. Check your access or try again.")
    key(type, targetId, installationId) {
        val scope = rememberCoroutineScope()
        var attempt by remember { mutableStateOf<FinanceArPdfAttempt?>(null) }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }

        fun upload(retry: Boolean) {
            busy = true
            message = null
            scope.launch {
                try {
                    if (!retry) {
                        val file = pickDocument() ?: return@launch
                        if (file.contentType != "application/pdf" || file.bytes.size !in 1..16_777_216 ||
                            !Regex("^[a-f0-9]{64}$").matches(file.sha256)) {
                            message = wrongFile
                            return@launch
                        }
                        attempt = FinanceArPdfAttempt(file, newOperationId(), newOperationId())
                    }
                    val upload = checkNotNull(attempt)
                    val file = upload.file
                    fun checkEvidence(value: EvidenceMetadataDto) {
                        check(value.targetType == type.name && value.targetId.equals(targetId, true) &&
                            value.evidenceRequirementKey == type.name && value.evidenceTypeCode == type.name &&
                            value.classificationCode == "HIGHLY_RESTRICTED" && value.clientVisibilityMode == "INTERNAL_ONLY" &&
                            value.contentType == "application/pdf" && value.sha256 == file.sha256 &&
                            value.sizeBytes == file.bytes.size.toLong())
                        upload.reservedEvidence?.let {
                            check(value.evidenceId == it.evidenceId && value.uploadSessionId == it.uploadSessionId)
                        }
                    }
                    val known = upload.reservedEvidence?.let { api.metadata(it.evidenceId, installationId) }
                    if (known != null) {
                        checkEvidence(known)
                        if (known.storageState == "READY") {
                            onReady(known.evidenceId)
                            attempt = null
                            return@launch
                        }
                    }
                    val reserved = api.reserve(ReserveEvidenceUploadRequestDto(
                        operationId = upload.reserveId, targetType = type.name, targetId = targetId,
                        evidenceRequirementKey = type.name, evidenceTypeCode = type.name,
                        contentType = file.contentType, originalFileName = file.originalFileName,
                        sizeBytes = file.bytes.size.toLong(), expectedSha256 = file.sha256, capturedAt = file.capturedAt,
                    ), installationId)
                    checkEvidence(reserved.evidence)
                    attempt = upload.copy(reservedEvidence = reserved.evidence)
                    check(reserved.upload.expectedSizeBytes == reserved.evidence.sizeBytes)
                    val ready = if (reserved.evidence.storageState == "READY") reserved.evidence else {
                        api.uploadBytes(reserved.upload, file.contentType, file.bytes)
                        api.finalize(reserved.evidence.evidenceId, FinalizeEvidenceRequestDto(
                            upload.finalizeId, reserved.evidence.uploadSessionId, file.sha256,
                            file.bytes.size.toLong(),
                        ), installationId).evidence
                    }
                    checkEvidence(ready)
                    check(ready.evidenceId == reserved.evidence.evidenceId &&
                        ready.uploadSessionId == reserved.evidence.uploadSessionId && ready.storageState == "READY")
                    onReady(ready.evidenceId)
                    attempt = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    message = uploadFailure
                } finally {
                    busy = false
                }
            }
        }

        OutlinedButton(enabled = enabled && !busy, onClick = { upload(false) }) {
            Text(if (busy) busyLabel else chooseLabel)
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (message != null && attempt != null) {
            OutlinedButton(enabled = enabled && !busy, onClick = { upload(true) }) { Text(retryLabel) }
        }
    }
}
