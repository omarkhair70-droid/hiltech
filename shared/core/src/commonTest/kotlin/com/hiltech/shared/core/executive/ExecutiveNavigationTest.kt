package com.hiltech.shared.core.executive

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import com.hiltech.shared.core.projects.ProjectResponsibilityDto
import com.hiltech.shared.core.projects.ProjectSummaryDto
import com.hiltech.shared.core.work.ProjectHealthDto

class ExecutiveNavigationTest {
    private val id = "11111111-2222-4333-8444-555555555555"
    private val other = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"

    @Test
    fun projectDrillDownCannotCombineAnotherOrganizationOrStaleHealthVersion() {
        val timestamp = "2026-11-30T14:00:00Z"
        val project = ProjectSummaryDto(id, other, "P-1", "Authorized project", other, "Client", "INTERNAL",
            lifecycleState = "ACTIVE", currentResponsibility = ProjectResponsibilityDto(resolutionState = "ASSIGNED"),
            baselineVersion = 4, siteCount = 2, createdAt = timestamp, updatedAt = timestamp, version = 5)
        val health = ProjectHealthDto(id, 5, 4, "AT_RISK", asOf = timestamp)
        val target = ExecutiveDestination(ExecutiveDestinationKind.PROJECT_HEALTH, id)
        assertTrue(executiveProjectSourceMatches(project, health, target, other))
        assertFalse(executiveProjectSourceMatches(project, health, target, id))
        assertFalse(executiveProjectSourceMatches(project, health.copy(projectId = other), target, other))
        assertFalse(executiveProjectSourceMatches(project, health.copy(projectVersion = 4), target, other))
        assertFalse(executiveProjectSourceMatches(project, null, target, other))
        assertTrue(executiveProjectSourceMatches(project, null, target.copy(kind = ExecutiveDestinationKind.PROJECT_DETAIL), other))
    }

    @Test
    fun knownSourceDestinationsResolveWithoutInventingExecutiveCommands() {
        val scenarios = listOf(
            ExecutiveSourceReferenceDto("INBOX", "APPROVAL_REQUEST", id, 2, "/v1/approvals/$id")
                to ExecutiveDestination(ExecutiveDestinationKind.APPROVAL_DETAIL, id),
            ExecutiveSourceReferenceDto("INBOX", "APPROVAL_REQUEST", id, 2, "/v1/approvals/$id", inboxItemId = other)
                to ExecutiveDestination(ExecutiveDestinationKind.APPROVAL_DETAIL, id, inboxItemId = other),
            ExecutiveSourceReferenceDto("PROJECTS", "PROJECT", id, 8, "/v1/projects/$id")
                to ExecutiveDestination(ExecutiveDestinationKind.PROJECT_DETAIL, id),
            ExecutiveSourceReferenceDto("SERVICE_DELIVERY", "HANDOVER_PROJECT", id, 8, "/v1/projects/$id/service-delivery/status")
                to ExecutiveDestination(ExecutiveDestinationKind.HANDOVER_PROJECT, id),
            ExecutiveSourceReferenceDto("PROJECTS", "WORK_ORDER", id, 3, "/v1/projects/$other/health")
                to ExecutiveDestination(ExecutiveDestinationKind.PROJECT_HEALTH, other),
            ExecutiveSourceReferenceDto("PROJECTS", "MILESTONE", id, 3, "/v1/projects/$other/health")
                to ExecutiveDestination(ExecutiveDestinationKind.PROJECT_HEALTH, other),
            ExecutiveSourceReferenceDto("PROJECTS", "WORK_BLOCKER", id, 3, "/v1/projects/$other/health")
                to ExecutiveDestination(ExecutiveDestinationKind.PROJECT_HEALTH, other),
            ExecutiveSourceReferenceDto("WAREHOUSE", "ASSET", id, 4, "/v1/assets/$id/availability")
                to ExecutiveDestination(ExecutiveDestinationKind.ASSET_AVAILABILITY, id),
        )
        scenarios.forEach { (source, expected) ->
            assertEquals(expected, resolveExecutiveDestination(source))
        }
    }

    @Test
    fun aHealthSignalCannotDeepLinkIntoAnUnrelatedProject() {
        val signal = ExecutiveSourceReferenceDto(
            "PROJECTS", "WORK_ORDER", id, 3, "/v1/projects/$other/health",
        )
        // A signal's source UUID can be a work-order ID, but its navigable
        // health project UUID must match its actual enclosing project.
        assertEquals(
            ExecutiveDestination(ExecutiveDestinationKind.PROJECT_HEALTH, other, signalSourceId = id),
            resolveExecutiveProjectSignalDestination(signal, other),
        )
        assertNull(resolveExecutiveProjectSignalDestination(signal, id))
        assertNull(resolveExecutiveProjectSignalDestination(signal, "not-a-uuid"))
        assertNull(resolveExecutiveProjectSignalDestination(
            ExecutiveSourceReferenceDto("PROJECTS", "PROJECT", other, 1, "/v1/projects/$other"),
            other,
        ))
    }

    @Test
    fun rejectsMismatchedIdsUnknownDomainsAndExternalPaths() {
        listOf(
            ExecutiveSourceReferenceDto("INBOX", "APPROVAL_REQUEST", id, 2, "/v1/approvals/$other"),
            ExecutiveSourceReferenceDto("INBOX", "APPROVAL_REQUEST", id, 2, "/v1/approvals/$id", inboxItemId = "/v1/inbox/$other"),
            ExecutiveSourceReferenceDto("INBOX", "APPROVAL_REQUEST", id, 2, "https://evil.example/"),
            ExecutiveSourceReferenceDto("INBOX", "APPROVAL_REQUEST", id, 2, "//evil.example/v1/approvals/$id"),
            ExecutiveSourceReferenceDto("INBOX", "PAYROLL_RUN", id, 2, "/v1/approvals/$id"),
            ExecutiveSourceReferenceDto("FINANCE", "ASSET", id, 2, "/v1/assets/$id/availability"),
            ExecutiveSourceReferenceDto("WAREHOUSE", "ASSET", id, 2, "/v1/assets/$id/availability?admin=1"),
            ExecutiveSourceReferenceDto("PROJECTS", "PROJECT", "not-uuid", 3, "/v1/projects/not-uuid"),
            ExecutiveSourceReferenceDto("SERVICE_DELIVERY", "HANDOVER_PROJECT", id, 3, "/v1/projects/$other/service-delivery/status"),
            ExecutiveSourceReferenceDto("SERVICE_DELIVERY", "HANDOVER_PROJECT", id, 3, "/v1/projects/$id/service-delivery"),
            ExecutiveSourceReferenceDto("PROJECTS", "PAYROLL_RUN", id, 3, "/v1/projects/$other/health"),
            ExecutiveSourceReferenceDto("PROJECTS", "PAYROLL_RUN", id, 3, "/v1/projects/$other/health/../../payroll"),
            ExecutiveSourceReferenceDto("PROJECTS", "WORK_ORDER", "non-uuid", 3, "/v1/projects/$other/health"),
            ExecutiveSourceReferenceDto("PROJECTS", "WORK_ORDER", id, 3, "/v1/projects/$other/health/../../payroll"),
            ExecutiveSourceReferenceDto("PROJECTS", "WORK_ORDER", id, 3, "https://evil.example/v1/projects/$other/health"),
        ).forEach { assertNull(resolveExecutiveDestination(it)) }
    }
}
