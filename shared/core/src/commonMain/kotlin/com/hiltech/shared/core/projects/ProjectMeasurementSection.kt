package com.hiltech.shared.core.projects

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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.HiltechPanel
import com.hiltech.shared.core.design.HiltechRecordChoice
import com.hiltech.shared.core.design.HiltechRecordPicker
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
internal data class ProjectMeasurementLineDto(
    val lineId: String, val code: String, val description: String, val unit: String, val awarded: String, val measured: String,
)
@Serializable
internal data class ProjectMeasurementWorkDto(val id: String, val version: Long, val title: String)
@Serializable
internal data class ProjectMeasurementEventDto(
    val id: String, val lineId: String, val workOrderId: String, val quantityDelta: String,
    val correctionOf: String? = null, val corrected: Boolean, val reason: String, val recordedAt: String,
)
@Serializable
internal data class ProjectMeasurementPageDto(
    val projectId: String, val organizationId: String, val quoteId: String, val lines: List<ProjectMeasurementLineDto>,
    val acceptedWork: List<ProjectMeasurementWorkDto>, val events: List<ProjectMeasurementEventDto>,
)
@Serializable
internal data class ProjectMeasurementCommandDto(
    val operationId: String, val quoteId: String, val lineId: String, val workOrderId: String, val workVersion: Long,
    val quantity: String? = null, val correctionOf: String? = null, val reason: String,
)
@Serializable
internal data class ProjectMeasurementReceiptDto(val measurement: ProjectMeasurementEventDto, val replayed: Boolean)

@Composable
internal fun ProjectMeasurementSection(
    api: PlanningApiClient, organizationId: String, projectId: String, installationId: String, newOperationId: () -> String,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf<ProjectMeasurementPageDto?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var recorded by remember { mutableStateOf(false) }
    var lineId by remember { mutableStateOf("") }
    var workId by remember { mutableStateOf("") }
    var quantity by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    var correction by remember { mutableStateOf<ProjectMeasurementEventDto?>(null) }
    var pending by remember { mutableStateOf<ProjectMeasurementCommandDto?>(null) }

    val readFailure = hiltechText("سجل القياس غير متاح لهذا المشروع أو الحساب.", "Measurements are unavailable for this project or account.")
    val postFailure = hiltechText("تعذّر تسجيل القياس. راجع الكمية والمصدر وأعد المحاولة.", "Could not record the measurement. Review the quantity and source, then retry.")

    suspend fun read(): ProjectMeasurementPageDto = api.measurements(projectId, installationId).also {
        check(it.projectId.equals(projectId, true) && it.organizationId.equals(organizationId, true))
    }

    OutlinedButton(enabled = !busy, onClick = {
        busy = true
        error = null
        scope.launch {
            try {
                page = read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                page = null
                error = readFailure
            } finally {
                busy = false
            }
        }
    }) { Text(hiltechText("قياس بنود العرض المعتمد", "Measure awarded quote lines")) }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (recorded) Text(hiltechText("تم تسجيل القياس.", "Measurement recorded."))

    val current = page ?: return
    val work = current.acceptedWork.firstOrNull { it.id == workId }
    val line = current.lines.firstOrNull { it.lineId == lineId }
    val editable = !busy && pending == null
    HiltechPanel(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            HiltechRecordPicker(hiltechText("بند العرض", "Awarded quote line"), lineId,
                current.lines.map { HiltechRecordChoice(it.lineId, it.code + " · " + it.description) },
                onChange = { lineId = it; recorded = false }, enabled = editable && correction == null)
            line?.let {
                HiltechKeyValue(hiltechText("الكمية المعتمدة", "Awarded quantity"), it.awarded + " " + it.unit)
                HiltechKeyValue(hiltechText("الكمية المقاسة المتراكمة", "Cumulative measured quantity"), it.measured + " " + it.unit)
            }
            HiltechRecordPicker(hiltechText("أمر العمل المقبول", "Accepted work order"), workId,
                current.acceptedWork.map { HiltechRecordChoice(it.id, it.title) },
                onChange = { workId = it; recorded = false }, enabled = editable && correction == null)
            if (correction == null) {
                OutlinedTextField(quantity, { quantity = it.trim(); recorded = false },
                    label = { Text(hiltechText("الكمية المقاسة", "Measured quantity")) }, enabled = editable)
            } else {
                Text(hiltechText("عكس قياس سابق", "Reverse a recorded measurement"))
                OutlinedButton(onClick = { correction = null }, enabled = editable) {
                    Text(hiltechText("إلغاء العكس", "Cancel reversal"))
                }
            }
            OutlinedTextField(reason, { reason = it; recorded = false },
                label = { Text(hiltechText("سبب أو مرجع القياس", "Measurement reason or reference")) }, enabled = editable)
            val valid = line != null && work != null && reason.trim().length in 1..500 &&
                (correction != null || (measurementQuantity.matches(quantity) && quantity.any { it in '1'..'9' }))
            OutlinedButton(enabled = !busy && (valid || pending != null), onClick = {
                val command = pending ?: run {
                    val selectedLine = line ?: return@OutlinedButton
                    val selectedWork = work ?: return@OutlinedButton
                    ProjectMeasurementCommandDto(newOperationId(), current.quoteId, selectedLine.lineId,
                        selectedWork.id, selectedWork.version, quantity.takeIf { correction == null }, correction?.id, reason.trim())
                }
                pending = command
                busy = true
                error = null
                recorded = false
                scope.launch {
                    try {
                        val result = api.recordMeasurement(projectId, command, installationId)
                        check(result.measurement.lineId == command.lineId && result.measurement.workOrderId == command.workOrderId &&
                            result.measurement.correctionOf == command.correctionOf)
                        pending = null
                        recorded = true
                        quantity = ""
                        reason = ""
                        correction = null
                        page = null
                        page = read()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if ((failure as? HiltechApiException)?.httpStatus in setOf(400, 401, 403, 404, 409, 422)) pending = null
                        error = if (recorded) readFailure else postFailure
                    } finally {
                        busy = false
                    }
                }
            }) {
                Text(if (pending != null) hiltechText("إعادة محاولة التسجيل", "Retry recording")
                    else if (correction == null) hiltechText("تسجيل القياس", "Record measurement")
                    else hiltechText("تسجيل العكس", "Record reversal"))
            }
            if (current.events.isNotEmpty()) Text(hiltechText("آخر القياسات", "Recent measurements"),
                style = MaterialTheme.typography.titleSmall)
            current.events.forEach { event ->
                val capturedLine = current.lines.firstOrNull { it.lineId == event.lineId }
                Text(listOfNotNull(capturedLine?.code, event.quantityDelta, capturedLine?.unit, event.reason).joinToString(" · "))
                if (!event.corrected && event.correctionOf == null && current.acceptedWork.any { it.id == event.workOrderId }) {
                    OutlinedButton(enabled = editable, onClick = {
                        lineId = event.lineId
                        workId = event.workOrderId
                        reason = ""
                        correction = event
                        recorded = false
                    }) { Text(hiltechText("عكس هذا القياس", "Reverse this measurement")) }
                }
            }
        }
    }
}

private val measurementQuantity = Regex("[0-9]{1,16}(\\.[0-9]{1,4})?")
