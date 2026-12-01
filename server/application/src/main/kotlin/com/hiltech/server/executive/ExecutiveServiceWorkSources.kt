package com.hiltech.server.executive

import com.hiltech.server.platform.ProductApiException
import com.hiltech.server.projects.ProjectSnapshot
import com.hiltech.server.projects.ProjectsService
import com.hiltech.server.service.MaintenanceAgendaService
import com.hiltech.server.service.SupportDeskService
import com.hiltech.server.service.ServiceDeliveryService
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

const val EXECUTIVE_SUPPORT_SOURCE = "INTERNAL_SUPPORT_TICKETS"
const val EXECUTIVE_MAINTENANCE_SOURCE = "INTERNAL_MAINTENANCE_AGENDA"
const val EXECUTIVE_HANDOVER_SOURCE = "PROJECT_SERVICE_DELIVERY"

data class ExecutiveServiceWorkItem(
    val id: String,
    val projectId: String,
    val projectCode: String,
    val title: String,
    val state: String,
    val observedEventAt: String,
    val projectReference: ExecutiveSourceReference,
)

@Component
class ExecutiveServiceWorkSources(
    private val projects: ProjectsService,
    private val support: SupportDeskService,
    private val maintenance: MaintenanceAgendaService,
    private val environment: Environment,
    private val clock: Clock,
    private val delivery: ServiceDeliveryService? = null,
) {
    fun support(actor: UUID, org: UUID): ExecutiveSection<ExecutiveServiceWorkItem>? {
        if (!enabled("support")) return null
        return window(actor, org, EXECUTIVE_SUPPORT_SOURCE) { project ->
            support.tickets(project.projectId, actor, 5)
                .filter { it.projectId == project.projectId.toString() && it.clientVisibility == "INTERNAL_ONLY" }
                .map { item(project, it.ticketId, it.title, it.internalCaseState, it.createdAt) }
        }
    }

    fun maintenance(actor: UUID, org: UUID): ExecutiveSection<ExecutiveServiceWorkItem>? {
        if (!enabled("maintenance")) return null
        val from = clock.instant()
        val to = from.plus(7, ChronoUnit.DAYS)
        return window(actor, org, EXECUTIVE_MAINTENANCE_SOURCE) { project ->
            val page = maintenance.read(project.projectId, actor, from, to, 5)
            check(page.projectId == project.projectId.toString() && page.clientVisibility == "INTERNAL_ONLY")
            page.items.map { item(project, it.visitId, it.workOrderTitle, it.reviewState, it.plannedFor) }
        }
    }

    fun handover(actor: UUID, org: UUID): ExecutiveSection<ExecutiveServiceWorkItem>? {
        val source = delivery ?: return null
        if (!environment.getProperty("hiltech.service.delivery.enabled", Boolean::class.java, true)) return null
        return window(actor, org, EXECUTIVE_HANDOVER_SOURCE) { project ->
            val status = source.status(actor, project.projectId)
            check(status.organizationId == org.toString() && status.projectId == project.projectId.toString())
            val timestamp = status.eventRecordedAt ?: status.packageCreatedAt
            if (timestamp == null) emptyList() else listOf(
                ExecutiveServiceWorkItem(status.projectId, status.projectId, project.projectCode, status.projectName,
                    status.deliveryState, timestamp, ExecutiveSourceReference("SERVICE_DELIVERY", "HANDOVER_PROJECT",
                        status.projectId, status.projectVersion, "/v1/projects/${status.projectId}/service-delivery/status"))
            )
        }
    }

    private fun enabled(domain: String): Boolean =
        environment.getProperty("hiltech.phase11.$domain.enabled", Boolean::class.java, false)

    private fun window(
        actor: UUID, org: UUID, source: String, read: (ProjectSnapshot) -> List<ExecutiveServiceWorkItem>,
    ): ExecutiveSection<ExecutiveServiceWorkItem> {
        val items = mutableListOf<ExecutiveServiceWorkItem>()
        var sourceWasAccessible = false
        var sourceWasDenied = false
        val projectWindow = projects.myProjects(actor, org, 8).filter { it.organizationId == org }
        for (project in projectWindow) {
            try {
                items += read(project)
                sourceWasAccessible = true
            } catch (_: ProductApiException) {
                sourceWasDenied = true
            }
        }
        if (!sourceWasAccessible) return ExecutiveSection(
            "UNAVAILABLE", emptyList(), source, null, false,
            unavailableReason = "SOURCE_READ_FAILED_OR_NOT_AUTHORIZED",
        )
        // The Projects query bounds visibility before evaluating this window.
        // A sample of company work can never certify a complete count.
        val ordered = if (source != EXECUTIVE_MAINTENANCE_SOURCE) items.sortedByDescending { it.observedEventAt }
            else items.sortedBy { it.observedEventAt }
        return ExecutiveSection(
            "PARTIAL", ordered.take(12), source, clock.instant().toString(), true,
            unavailableReason = if (sourceWasDenied) "SOME_PROJECT_QUEUES_UNAVAILABLE" else null,
        )
    }

    private fun item(project: ProjectSnapshot, id: String, title: String, state: String, at: String) =
        ExecutiveServiceWorkItem(
            id, project.projectId.toString(), project.projectCode, title, state, at,
            ExecutiveSourceReference("PROJECTS", "PROJECT", project.projectId.toString(),
                project.version, "/v1/projects/${project.projectId}"),
        )
}
