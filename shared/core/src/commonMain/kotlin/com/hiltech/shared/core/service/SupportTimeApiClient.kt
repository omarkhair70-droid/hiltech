package com.hiltech.shared.core.service

import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
data class RecordSupportTimeDto(
    val operationId: String,
    val expectedLatestEventNumber: Int,
    val eventType: String,
    val reason: String,
)

@Serializable
data class SupportTimeEventDto(
    val eventId: String,
    val ticketId: String,
    val eventNumber: Int,
    val eventType: String,
    val reason: String,
    val recordedAt: String,
    val visibility: String,
    val duplicateReplay: Boolean,
)

@Serializable
data class SupportTimeObservationDto(
    val ticketId: String,
    val openedAt: String,
    val observedAt: String,
    val caseState: String,
    val latestEventNumber: Int,
    val firstInternalAttentionAt: String? = null,
    val firstInternalAttentionElapsedSeconds: Long? = null,
    val elapsedWallSeconds: Long,
    val notedInternalHoldSeconds: Long,
    val internalHoldActive: Boolean,
    val internalHoldStartedAt: String? = null,
    val contractualResponseDeadline: String? = null,
    val contractualResolutionDeadline: String? = null,
    val contractualSlaState: String = "NOT_CONFIGURED",
    val holdSlaPauseApprovalState: String = "NOT_APPROVED",
    val customerResponseConfirmed: Boolean = false,
    val clientVisibility: String = "INTERNAL_ONLY",
)

/**
 * Authentic internal observation. There are NO contractual SLA pause, breach,
 * deadline, warranty, client-response, or calendar claims.
 */
class SupportTimeApiClient(
    private val api: HiltechApiClient,
    private val json: Json = Json { ignoreUnknownKeys = true; explicitNulls = false },
) {
    internal suspend fun preventiveSchedules(project: String, installation: String): PreventiveProjectDto {
        requireId(project)
        return api.request(HttpMethod.Get, "/v1/projects/$project/preventive-schedules",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(PreventiveProjectDto.serializer(), it) })
    }

    internal suspend fun preventiveSchedule(project: String, id: String, installation: String): PreventiveScheduleDto {
        requireId(project); requireId(id)
        return api.request(HttpMethod.Get, "/v1/projects/$project/preventive-schedules/$id",
            options = HiltechRequestOptions(installationId = installation),
            decode = { json.decodeFromString(PreventiveScheduleDto.serializer(), it) })
    }

    internal suspend fun preparePreventive(project: String, input: PreventivePrepareDto, installation: String): PreventiveScheduleDto =
        preventiveCommand(project, "", input.operationId, json.encodeToString(PreventivePrepareDto.serializer(), input), installation)

    internal suspend fun activatePreventive(project: String, id: String, input: PreventiveActivateDto, installation: String): PreventiveScheduleDto {
        requireId(id)
        return preventiveCommand(project, "/$id/activate", input.operationId, json.encodeToString(PreventiveActivateDto.serializer(), input), installation)
    }

    internal suspend fun requestPreventiveCancellation(project: String, id: String, input: PreventiveCancellationInput,
                                                        installation: String): PreventiveScheduleDto {
        requireId(id); requireId(input.evidenceId)
        return preventiveCommand(project, "/$id/cancellation", input.operationId,
            json.encodeToString(PreventiveCancellationInput.serializer(), input), installation)
    }

    internal suspend fun applyPreventiveCancellation(project: String, id: String, change: String, input: PreventiveActivateDto,
                                                      installation: String): PreventiveScheduleDto {
        requireId(id); requireId(change)
        return preventiveCommand(project, "/$id/cancellation/$change/apply", input.operationId,
            json.encodeToString(PreventiveActivateDto.serializer(), input), installation)
    }

    internal suspend fun attachPreventive(project: String, id: String, date: String, input: PreventiveAttachDto, installation: String): PreventiveScheduleDto {
        requireId(id)
        require(Regex("""\d{4}-\d{2}-\d{2}""").matches(date))
        return preventiveCommand(project, "/$id/occurrences/$date/visit", input.operationId,
            json.encodeToString(PreventiveAttachDto.serializer(), input), installation)
    }

    private suspend fun preventiveCommand(project: String, suffix: String, operation: String, body: String, installation: String): PreventiveScheduleDto {
        requireId(project); requireId(operation)
        return api.request(HttpMethod.Post, "/v1/projects/$project/preventive-schedules$suffix",
            options = HiltechRequestOptions(installationId = installation, idempotencyKey = operation), requestBody = body,
            decode = { json.decodeFromString(PreventiveScheduleDto.serializer(), it) })
    }

    internal suspend fun slaProject(project:String,installation:String):ContractSlaProjectPageDto {
        requireId(project)
        return api.request(HttpMethod.Get,"/v1/projects/$project/contract-sla",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(ContractSlaProjectPageDto.serializer(),it)})
    }

    internal suspend fun slaPrepare(project:String,input:ContractSlaPrepareDto,installation:String):ContractSlaPolicyDto {
        requireId(project);requireId(input.operationId)
        return api.request(HttpMethod.Post,"/v1/projects/$project/contract-sla",
            options=HiltechRequestOptions(installationId=installation,idempotencyKey=input.operationId),
            requestBody=json.encodeToString(ContractSlaPrepareDto.serializer(),input),
            decode={json.decodeFromString(ContractSlaPolicyDto.serializer(),it)})
    }

    internal suspend fun slaTicket(project:String,ticket:String,installation:String):ContractSlaTicketDto {
        requireId(project);requireId(ticket)
        return api.request(HttpMethod.Get,"/v1/projects/$project/support-tickets/$ticket/contract-sla",
            options=HiltechRequestOptions(installationId=installation),
            decode={json.decodeFromString(ContractSlaTicketDto.serializer(),it)})
    }

    internal suspend fun slaRecord(project:String,ticket:String,input:ContractSlaEventDto,installation:String):ContractSlaTicketDto {
        requireId(project);requireId(ticket);requireId(input.operationId)
        return api.request(HttpMethod.Post,"/v1/projects/$project/support-tickets/$ticket/contract-sla",
            options=HiltechRequestOptions(installationId=installation,idempotencyKey=input.operationId),
            requestBody=json.encodeToString(ContractSlaEventDto.serializer(),input),
            decode={json.decodeFromString(ContractSlaTicketDto.serializer(),it)})
    }
    suspend fun observation(projectId: String, ticketId: String, installationId: String):
        SupportTimeObservationDto {
        requireId(projectId); requireId(ticketId)
        return api.request(
            method = HttpMethod.Get,
            path = path(projectId, ticketId),
            options = HiltechRequestOptions(installationId = installationId),
            decode = { json.decodeFromString(SupportTimeObservationDto.serializer(), it) },
        )
    }

    suspend fun events(projectId: String, ticketId: String, installationId: String):
        List<SupportTimeEventDto> {
        requireId(projectId); requireId(ticketId)
        return api.request(
            method = HttpMethod.Get,
            path = path(projectId, ticketId) + "/events",
            options = HiltechRequestOptions(installationId = installationId),
            decode = { json.decodeFromString(ListSerializer(SupportTimeEventDto.serializer()), it) },
        )
    }

    suspend fun record(
        projectId: String, ticketId: String,
        command: RecordSupportTimeDto, installationId: String,
    ): SupportTimeEventDto {
        requireId(projectId); requireId(ticketId); requireId(command.operationId)
        require(command.expectedLatestEventNumber >= 0)
        require(command.reason.isNotBlank() && command.reason.length <= 4000)
        require(command.eventType in setOf(
            "INTERNAL_ATTENTION_RECORDED","INTERNAL_HOLD_STARTED","INTERNAL_HOLD_ENDED",
        ))
        return api.request(
            method = HttpMethod.Post,
            path = path(projectId, ticketId) + "/events",
            options = HiltechRequestOptions(
                installationId = installationId, idempotencyKey = command.operationId,
            ),
            requestBody = json.encodeToString(RecordSupportTimeDto.serializer(), command),
            decode = { json.decodeFromString(SupportTimeEventDto.serializer(), it) },
        )
    }

    private fun path(projectId: String, ticketId: String) =
        "/v1/projects/" + projectId + "/support-tickets/" + ticketId + "/internal-time"

    private fun requireId(input: String) {
        require(Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
            .matches(input)) { "A canonical UUID is required." }
    }
}
