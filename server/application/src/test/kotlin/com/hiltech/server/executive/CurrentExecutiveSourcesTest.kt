package com.hiltech.server.executive

import com.hiltech.server.finance.FinanceAccountingDeskService
import com.hiltech.server.finance.FinanceDeskExposure
import com.hiltech.server.finance.FinanceDeskExposureTotal
import com.hiltech.server.finance.FinancePayrollBatchView
import com.hiltech.server.finance.FinancePayrollDisbursementService
import com.hiltech.server.inbox.InboxService
import com.hiltech.server.inbox.InboxItemResponse
import com.hiltech.server.inbox.InboxPageResponse
import com.hiltech.server.projects.ProjectsService
import com.hiltech.server.projects.ProjectLifecycleState
import com.hiltech.server.projects.ProjectSnapshot
import com.hiltech.server.projects.ProjectSourceType
import com.hiltech.server.platform.ProductApiException
import com.hiltech.server.service.InternalSupportTicketDto
import com.hiltech.server.service.MaintenanceAgendaService
import com.hiltech.server.service.ServiceDeliveryService
import com.hiltech.server.service.ServiceDeliveryStatus
import com.hiltech.server.service.SupportDeskService
import com.hiltech.server.warehouse.AssetAvailabilityView
import com.hiltech.server.warehouse.AssetService
import com.hiltech.server.warehouse.AssetServiceQueueEntry
import com.hiltech.server.warehouse.WarehouseReadService
import com.hiltech.server.warehouse.WarehouseSnapshot
import com.hiltech.server.work.ReviewProgressHealthService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class CurrentExecutiveSourcesTest {
    private val actor = UUID.fromString("11111111-2222-4333-8444-555555555555")
    private val organization = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")

    private val inbox = Mockito.mock(InboxService::class.java)
    private val projects = Mockito.mock(ProjectsService::class.java)
    private val health = Mockito.mock(ReviewProgressHealthService::class.java)
    private val warehouses = Mockito.mock(WarehouseReadService::class.java)
    private val assets = Mockito.mock(AssetService::class.java)

    private fun warehouse(code: String, organizationId: UUID = organization) = WarehouseSnapshot(
        warehouseId = UUID.nameUUIDFromBytes(code.toByteArray()),
        organizationId = organizationId,
        code = code,
        name = "Warehouse $code",
        facilityRef = null,
        active = true,
        version = 1,
    )

    private fun queue(size: Int) = (1..size).map { index ->
        AssetServiceQueueEntry(
            id = UUID.nameUUIDFromBytes(("asset-$index").toByteArray()),
            assetCode = "A-$index",
            name = "Asset $index",
            availability = AssetAvailabilityView(
                state = "BLOCKED",
                assetVersion = 3,
                evaluatedAt = "2026-11-23T00:00:00Z",
                reasons = emptyList(),
                calibrationStatus = "DUE",
                calibrationDueAt = null,
                certificateOnFile = false,
                maintenanceStatus = "NONE",
                maintenanceDueAt = null,
            ),
        )
    }

    private fun subject() = CurrentExecutiveSources(inbox, projects, health, warehouses, assets)

    @Test
    fun executiveDecisionCarriesOnlyTheExactActionableInboxAssignment() {
        val at = "2026-12-01T06:00:00Z"
        val inboxId = UUID.randomUUID().toString()
        val approval = UUID.randomUUID().toString()
        val exact = InboxItemResponse(inboxId, "APPROVAL_REQUEST", approval, 4, "DECIDE_APPROVAL", "ACTION_REQUIRED",
            "OPEN", false, true, "APPROVAL_DECISION_REQUIRED", null, at, at, null)
        val other = exact.copy(inboxItemId = UUID.randomUUID().toString(), actionable = false)
        Mockito.`when`(inbox.workQueue(actor, null, 20, "test")).thenReturn(InboxPageResponse(listOf(exact, other), null, at, "test"))
        val row = subject().needsYou(actor, "test").items.single()
        assertEquals(inboxId, row.reference.inboxItemId)
        assertEquals("/v1/approvals/$approval", row.reference.readPath)
        assertEquals(approval, row.reference.sourceId)
    }

    @Test
    fun obligationsUseBothAuthorizedFinanceSourceTotalsWithoutMergingCurrencies() {
        val finance = Mockito.mock(FinanceAccountingDeskService::class.java)
        fun exposure(kind: String, currency: String, exceptions: Long) = FinanceDeskExposure(
            organization, kind, "2026-11-23", 0, true,
            listOf(FinanceDeskExposureTotal(currency, "1200.00", "42.00", 2, exceptions, 100)), emptyList(),
        )
        Mockito.`when`(finance.exposure(actor, organization, "AP", 0)).thenReturn(exposure("AP", "EGP", 0))
        Mockito.`when`(finance.exposure(actor, organization, "AR", 0)).thenReturn(exposure("AR", "USD", 1))
        val result = checkNotNull(CurrentExecutiveSources(inbox, projects, health, warehouses, assets, finance)
            .recordedObligations(actor, organization))
        assertEquals("PARTIAL", result.status)
        assertEquals(listOf("AP" to "EGP", "AR" to "USD"), result.items.map { it.kind to it.currency })
        assertEquals("1200.00", result.items.first().knownOutstanding)
        assertEquals(2L, result.items.first().openWithoutDueDate)
    }

    @Test
    fun supportWindowUsesProjectManagerAuthorizationAndSkipsForeignProjects() {
        val now = Instant.parse("2026-12-01T05:00:00Z")
        fun project(code: String, scope: UUID = organization) = ProjectSnapshot(
            UUID.nameUUIDFromBytes(code.toByteArray()), scope, code, code, UUID.randomUUID(), "Client",
            ProjectSourceType.INTERNAL, null, ProjectLifecycleState.ACTIVE, null, null, null,
            1, 1, now, now, 1,
        )
        val allowed = project("ALLOWED")
        val denied = project("DENIED")
        val foreign = project("FOREIGN", UUID.randomUUID())
        val support = Mockito.mock(SupportDeskService::class.java)
        val maintenance = Mockito.mock(MaintenanceAgendaService::class.java)
        Mockito.`when`(projects.myProjects(actor, organization, 8)).thenReturn(listOf(allowed, denied, foreign))
        Mockito.`when`(support.tickets(allowed.projectId, actor, 5)).thenReturn(listOf(InternalSupportTicketDto(
            UUID.randomUUID().toString(), allowed.projectId.toString(), allowed.clientOrganizationId.toString(),
            "Approved ticket", "Private description", "CRITICAL", "HIGH", "OPEN",
            coverageState = "NOT_EVALUATED", slaState = "NOT_CONFIGURED", clientVisibility = "INTERNAL_ONLY",
            openedByUserId = actor.toString(), createdAt = now.toString(), duplicateReplay = false,
        )))
        Mockito.`when`(support.tickets(denied.projectId, actor, 5)).thenThrow(
            ProductApiException("SUPPORT_PROJECT_NOT_FOUND", "Unavailable", HttpStatus.NOT_FOUND),
        )
        val result = checkNotNull(ExecutiveServiceWorkSources(
            projects, support, maintenance, MockEnvironment().withProperty("hiltech.phase11.support.enabled", "true"),
            Clock.fixed(now, ZoneOffset.UTC), Mockito.mock(ServiceDeliveryService::class.java),
        ).support(actor, organization))
        assertEquals("PARTIAL", result.status)
        assertEquals("SOME_PROJECT_QUEUES_UNAVAILABLE", result.unavailableReason)
        assertEquals("Approved ticket", result.items.single().title)
        assertEquals(allowed.projectId.toString(), result.items.single().projectReference.sourceId)
        verify(support, never()).tickets(foreign.projectId, actor, 5)
    }

    @Test
    fun handoverProjectsKeepTheAuthorizedSourceAndExcludeUndisclosedProjects() {
        val now = Instant.parse("2026-12-01T06:00:00Z")
        fun project(code: String, scope: UUID = organization) = ProjectSnapshot(
            UUID.nameUUIDFromBytes(code.toByteArray()), scope, code, code, UUID.randomUUID(), "Client",
            ProjectSourceType.INTERNAL, null, ProjectLifecycleState.ACTIVE, null, null, null, 7, 1, now, now, 1,
        )
        val allowed = project("ALLOWED")
        val denied = project("DENIED")
        val foreign = project("FOREIGN", UUID.randomUUID())
        val service = Mockito.mock(ServiceDeliveryService::class.java)
        Mockito.`when`(projects.myProjects(actor, organization, 8)).thenReturn(listOf(allowed, denied, foreign))
        Mockito.`when`(service.status(actor, allowed.projectId)).thenReturn(ServiceDeliveryStatus(
            organization.toString(), allowed.projectId.toString(), allowed.name, allowed.version,
            "CLIENT_ACCEPTED_WITH_RESERVATIONS", 2, now.toString(), 1, now.minusSeconds(3600).toString(), 3, 9, 1,
        ))
        Mockito.`when`(service.status(actor, denied.projectId)).thenThrow(
            ProductApiException("SERVICE_DELIVERY_NOT_FOUND", "Unavailable", HttpStatus.NOT_FOUND),
        )
        val source = ExecutiveServiceWorkSources(projects, Mockito.mock(SupportDeskService::class.java),
            Mockito.mock(MaintenanceAgendaService::class.java), MockEnvironment(), Clock.fixed(now, ZoneOffset.UTC), service)
        val result = checkNotNull(source.handover(actor, organization))
        assertEquals("PARTIAL", result.status)
        assertEquals("SOME_PROJECT_QUEUES_UNAVAILABLE", result.unavailableReason)
        assertEquals("CLIENT_ACCEPTED_WITH_RESERVATIONS", result.items.single().state)
        assertEquals("/v1/projects/${allowed.projectId}/service-delivery/status", result.items.single().projectReference.readPath)
        verify(service, never()).status(actor, foreign.projectId)
    }

    @Test
    fun payrollWindowOnlyProjectsPreparationStatusFromAuthorizedBatchSource() {
        val payroll = Mockito.mock(FinancePayrollDisbursementService::class.java)
        val periodStart = LocalDate.parse("2026-11-01")
        val periodEnd = LocalDate.parse("2026-11-30")
        val batch = FinancePayrollBatchView(UUID.randomUUID(), UUID.randomUUID(), periodStart, periodEnd,
            1, "EGP", "98765.00", 18, 14, true, "private source")
        Mockito.`when`(payroll.batches(actor, organization)).thenReturn(listOf(batch))
        val subject = CurrentExecutiveSources(inbox, projects, health, warehouses, assets, payroll = payroll)
        val result = checkNotNull(subject.payrollWork(actor, organization))
        assertEquals("PARTIAL", result.status)
        assertEquals(ExecutiveStatusRow(batch.reviewBatchId.toString(), "2026-11-01 – 2026-11-30",
            "INSTRUCTIONS_PREPARED", "2026-11-30"), result.items.single())
        verify(payroll).batches(actor, organization)
    }

    @Test
    fun hardWindowStopsAdditionalWarehouseQueriesAndDeclaresPartial() {
        val w1 = warehouse("A")
        val w2 = warehouse("B")
        Mockito.`when`(warehouses.warehouses(actor, organization)).thenReturn(listOf(w2, w1))
        Mockito.`when`(assets.queue(actor, w1.warehouseId, null)).thenReturn(queue(31))

        val response = subject().assetExceptions(actor, organization)

        assertEquals("PARTIAL", response.status)
        assertTrue(response.partial)
        assertEquals(30, response.items.size)
        assertEquals(w1.warehouseId.toString(), response.items.first().warehouseId)
        verify(assets, times(1)).queue(actor, w1.warehouseId, null)
        verify(assets, never()).queue(actor, w2.warehouseId, null)
    }

    @Test
    fun sourceQueueExactlyAtPageLimitNeverClaimsCompleteness() {
        val w = warehouse("A")
        Mockito.`when`(warehouses.warehouses(actor, organization)).thenReturn(listOf(w))
        Mockito.`when`(assets.queue(actor, w.warehouseId, null)).thenReturn(queue(100))

        val response = subject().assetExceptions(actor, organization)

        assertEquals(30, response.items.size)
        assertEquals("PARTIAL", response.status)
        assertTrue(response.partial)
    }

    @Test
    fun deniedWarehouseQueueIsPartialNotZeroOrCurrent() {
        val w = warehouse("A")
        Mockito.`when`(warehouses.warehouses(actor, organization)).thenReturn(listOf(w))
        Mockito.`when`(assets.queue(actor, w.warehouseId, null)).thenThrow(
            ProductApiException(
                code = "ASSET_UNAVAILABLE",
                message = "Queue unavailable.",
                status = HttpStatus.NOT_FOUND,
            ),
        )

        val response = subject().assetExceptions(actor, organization)

        assertEquals("PARTIAL", response.status)
        assertTrue(response.items.isEmpty())
        assertTrue(response.partial)
        assertEquals("SOME_WAREHOUSE_QUEUES_UNAVAILABLE", response.unavailableReason)
    }

    @Test
    fun filtersMismatchedOrganizationBeforeAnyAssetRead() {
        val foreign = warehouse("X", UUID.randomUUID())
        Mockito.`when`(warehouses.warehouses(actor, organization)).thenReturn(listOf(foreign))

        val response = subject().assetExceptions(actor, organization)

        assertEquals("CURRENT", response.status)
        assertTrue(response.items.isEmpty())
        verify(assets, never()).queue(actor, foreign.warehouseId, null)
    }
}
