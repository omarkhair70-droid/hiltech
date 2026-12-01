package com.hiltech.shared.core.inbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import com.hiltech.shared.core.design.HiltechKeyValue
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.service.ContractSlaTargetDto
import com.hiltech.shared.core.service.SlaTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val SLA_ESCALATION_SOURCE = "SERVICE_SLA_ESCALATION"

@Serializable
internal data class InboxSlaEscalationDto(
    val escalationId: String, val projectId: String, val projectName: String, val ticketId: String, val ticketTitle: String,
    val escalationKind: String, val escalatedAt: String, val acknowledgedAt: String? = null, val latestVersion: Int,
    val response: ContractSlaTargetDto, val resolution: ContractSlaTargetDto, val canAcknowledge: Boolean,
    val automaticDeadline: String? = null,
)

@Serializable
internal data class InboxSlaAcknowledgementDto(val operationId: String, val expectedVersion: Int, val reason: String)

private val inboxSlaUuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
internal fun inboxSlaId(value: String) = value.matches(inboxSlaUuid)

internal fun InboxSlaEscalationDto.matches(item: InboxItemDto): Boolean =
    item.sourceType == SLA_ESCALATION_SOURCE && item.actionKey == "ACKNOWLEDGE_SLA" && escalationId == item.sourceId &&
        inboxSlaId(projectId) && inboxSlaId(ticketId) && projectName.isNotBlank() && ticketTitle.isNotBlank() &&
        latestVersion.toLong() >= item.sourceVersion && item.sourceVersion >= 1 &&
        escalationKind in setOf("RESPONSE_ESCALATED", "RESOLUTION_ESCALATED") &&
        (!canAcknowledge || (acknowledgedAt == null && item.actionable && item.state == "OPEN"))

@Composable
internal fun InboxSlaEscalation(
    client: InboxApiClient, item: InboxItemDto, device: String, operationId: () -> String, onRecorded: () -> Unit,
) {
    var detail by remember(item.sourceId, device) { mutableStateOf<InboxSlaEscalationDto?>(null) }
    var reason by remember(item.sourceId, device) { mutableStateOf("") }
    var attempt by remember(item.sourceId, device) { mutableIntStateOf(0) }
    var pending by remember(item.sourceId, device) { mutableStateOf<InboxSlaAcknowledgementDto?>(null) }
    var failure by remember(item.sourceId, device) { mutableStateOf(false) }
    var working by remember(item.sourceId, device) { mutableStateOf(true) }
    val jobs = rememberCoroutineScope()
    LaunchedEffect(client, item.sourceId, item.sourceVersion, device, attempt) {
        working = true
        try {
            detail = client.slaEscalation(item.sourceId, device).also { check(it.matches(item)) }
            failure = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            detail = null
            failure = true
        } finally {
            working = false
        }
    }
    fun submit(request: InboxSlaAcknowledgementDto) {
        if (working) return
        working = true
        pending = request
        failure = false
        jobs.launch {
            try {
                val resolved = client.acknowledgeSla(item.sourceId, request, device)
                check(resolved.matches(item) && resolved.acknowledgedAt != null && !resolved.canAcknowledge)
                detail = resolved
                pending = null
                onRecorded()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if ((error as? HiltechApiException)?.httpStatus in setOf(400, 403, 404, 409, 422)) {
                    pending = null
                    attempt++
                }
                failure = true
            } finally {
                working = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (working) CircularProgressIndicator()
        if (failure) {
            Text(hiltechText("تعذّر تأكيد حالة التصعيد.", "The escalation status could not be confirmed."), color = MaterialTheme.colorScheme.error)
            OutlinedButton(enabled = !working, onClick = { pending?.let(::submit) ?: run { attempt++ } }) {
                Text(hiltechText("إعادة المحاولة", "Retry"))
            }
        }
        val source = detail
        if (source != null) {
            Text(source.ticketTitle, style = MaterialTheme.typography.titleMedium)
            HiltechKeyValue(hiltechText("المشروع", "Project"), source.projectName)
            HiltechKeyValue(hiltechText("وقت التصعيد", "Escalated at"), source.escalatedAt)
            source.automaticDeadline?.let {
                HiltechKeyValue(hiltechText("الموعد التعاقدي الفائت", "Missed contractual deadline"), it)
            }
            SlaTarget(hiltechText("الرد التعاقدي", "Contractual response"), source.response)
            SlaTarget(hiltechText("الحل التعاقدي", "Contractual resolution"), source.resolution)
            source.acknowledgedAt?.let { HiltechKeyValue(hiltechText("وقت تأكيد الاستلام", "Acknowledged at"), it) }
            if (source.canAcknowledge && item.actionable) {
                OutlinedTextField(reason, { reason = it.take(500) }, Modifier.fillMaxWidth(), enabled = !working && pending == null,
                    label = { Text(hiltechText("ملاحظة المتابعة", "Follow-up note")) })
                OutlinedButton(enabled = !working && pending == null && reason.isNotBlank(),
                    onClick = { submit(InboxSlaAcknowledgementDto(operationId(), source.latestVersion, reason.trim())) }) {
                    Text(hiltechText("تأكيد استلام التصعيد", "Acknowledge escalation"))
                }
            }
        }
    }
}
