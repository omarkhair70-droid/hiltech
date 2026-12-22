package com.hiltech.server.executive

import com.hiltech.server.commercial.CommercialService
import com.hiltech.server.finance.FinanceAccountingDeskService
import com.hiltech.server.finance.FinancePayrollDisbursementService
import com.hiltech.server.inbox.InboxService
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.ProductApiException
import com.hiltech.server.projects.ProjectsService
import com.hiltech.server.security.RoleTeamAuthorizationService
import com.hiltech.server.warehouse.AssetService
import com.hiltech.server.warehouse.WarehouseReadService
import com.hiltech.server.work.ReviewProgressHealthService
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.util.UUID

/**
 * Phase 13A: a read-only aggregation of source-owned, permission-filtered views.
 * This endpoint cannot grant authority or execute source-domain commands.
 */
data class ExecutiveSourceReference(
    val module: String,
    val sourceType: String,
    val sourceId: String,
    val sourceVersion: Long?,
    val readPath: String,
    val inboxItemId: String? = null,
)

data class ExecutiveDecision(
    val safeTitleCode: String,
    val safeSummary: String?,
    val attentionClass: String,
    val updatedAt: String,
    val reference: ExecutiveSourceReference,
)

data class ExecutiveHealthSignal(
    val code: String,
    val severity: String,
    val summary: String,
    val lastObservedAt: String,
    val reference: ExecutiveSourceReference,
)

data class ExecutiveProject(
    val projectId: String,
    val projectCode: String,
    val name: String,
    val lifecycleState: String,
    val projectVersion: Long,
    val projectUpdatedAt: String,
    val healthState: String,
    val healthAsOf: String?,
    val healthPolicyRevision: Int?,
    val reasonCodes: List<String>,
    val signals: List<ExecutiveHealthSignal>,
    val reference: ExecutiveSourceReference,
)

data class ExecutiveAssetException(
    val warehouseId: String,
    val assetId: String,
    val assetCode: String,
    val name: String?,
    val availabilityState: String,
    val calibrationStatus: String,
    val maintenanceStatus: String,
    val reasonCodes: List<String>,
    val evaluatedAt: String,
    val reference: ExecutiveSourceReference,
)

data class ExecutiveSection<T>(
    val status: String,
    val items: List<T>,
    val source: String,
    val sourceAsOf: String?,
    val partial: Boolean,
    val nextCursor: String? = null,
    val unavailableReason: String? = null,
)

data class ExecutivePendingDomain(
    val domain: String,
    val status: String = "AWAITING_AUTHORIZED_SOURCE_CONTRACT",
)

data class ExecutiveFinanceObligation(
    val kind: String,
    val currency: String,
    val knownOutstanding: String,
    val knownOverdue: String,
    val exceptionCount: Long,
    val openWithoutDueDate: Long,
)
data class ExecutiveStatusRow(val id: String, val label: String, val state: String, val date: String?)

private const val EXECUTIVE_PAYROLL_SOURCE = "FINANCE_PAYROLL_BATCHES"
private const val EXECUTIVE_COMMERCIAL_SOURCE = "COMMERCIAL_OPPORTUNITIES"

data class ExecutiveHomeResponse(
    val viewerIdentityId: String,
    val organizationId: String,
    val asOf: String,
    val correlationId: String,
    val needsYouScope: String,
    val needsYou: ExecutiveSection<ExecutiveDecision>,
    val projects: ExecutiveSection<ExecutiveProject>,
    val assetExceptions: ExecutiveSection<ExecutiveAssetException>,
    val pendingDomains: List<ExecutivePendingDomain>,
    val recordedObligations: ExecutiveSection<ExecutiveFinanceObligation>? = null,
    val supportWork: ExecutiveSection<ExecutiveServiceWorkItem>? = null,
    val maintenanceWork: ExecutiveSection<ExecutiveServiceWorkItem>? = null,
    val payrollWork: ExecutiveSection<ExecutiveStatusRow>? = null,
    val commercialWork: ExecutiveSection<ExecutiveStatusRow>? = null,
    val handoverWork: ExecutiveSection<ExecutiveServiceWorkItem>? = null,
)

/** Port is a test seam; production implementation MUST reuse current domain ACL. */
interface ExecutiveSources {
    fun needsYou(actor: UUID, correlationId: String): ExecutiveSection<ExecutiveDecision>
    fun projects(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveProject>
    fun assetExceptions(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveAssetException>
    fun recordedObligations(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveFinanceObligation>? = null
    fun supportWork(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveServiceWorkItem>? = null
    fun handoverWork(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveServiceWorkItem>? = null
    fun maintenanceWork(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveServiceWorkItem>? = null
    fun payrollWork(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveStatusRow>? = null
    fun commercialWork(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveStatusRow>? = null
}

/**
 * The executive read surface cannot widen organization membership. This is
 * not a Mohamed-name or executive-role permission: source modules still decide
 * whether the actor may see each individual request, project or warehouse.
 */
interface ExecutiveOrganizationAccess {
    fun isCurrentMember(actor: UUID, organizationId: UUID): Boolean
}

@Component
class SourceExecutiveOrganizationAccess(
    private val roleTeamAuthorization: RoleTeamAuthorizationService,
) : ExecutiveOrganizationAccess {
    override fun isCurrentMember(actor: UUID, organizationId: UUID): Boolean =
        roleTeamAuthorization.isOrganizationMember(actor, organizationId)
}

@Component
class CurrentExecutiveSources @Autowired constructor(
    private val inbox: InboxService,
    private val projectService: ProjectsService,
    private val projectHealth: ReviewProgressHealthService,
    private val warehouses: WarehouseReadService,
    private val assetService: AssetService,
    private val finance: FinanceAccountingDeskService? = null,
    private val serviceWork: ExecutiveServiceWorkSources? = null,
    private val payroll: FinancePayrollDisbursementService? = null,
    private val commercial: CommercialService? = null,
) : ExecutiveSources {
    override fun supportWork(actor: UUID, organizationId: UUID) = serviceWork?.support(actor, organizationId)

    override fun handoverWork(actor: UUID, organizationId: UUID) = serviceWork?.handover(actor, organizationId)

    override fun maintenanceWork(actor: UUID, organizationId: UUID) = serviceWork?.maintenance(actor, organizationId)

    override fun payrollWork(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveStatusRow>? =
        payroll?.batches(actor, organizationId)?.take(12)?.map { batch ->
            ExecutiveStatusRow(batch.reviewBatchId.toString(), batch.periodStart.toString() + " – " + batch.periodEnd,
                when {
                    batch.prepared -> "INSTRUCTIONS_PREPARED"
                    batch.differential && !batch.differentialReady -> "DIFFERENTIAL_REVIEW_PENDING"
                    else -> "AWAITING_INSTRUCTIONS"
                }, batch.periodEnd.toString())
        }?.let { ExecutiveSection("PARTIAL", it, EXECUTIVE_PAYROLL_SOURCE, null, true) }

    override fun commercialWork(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveStatusRow>? =
        commercial?.listOpportunities(organizationId, actor, 12)?.mapNotNull { row ->
            if (row["organization_id"] as? UUID != organizationId) return@mapNotNull null
            val id = row["id"] as? UUID ?: return@mapNotNull null
            val label = row["title"] as? String ?: return@mapNotNull null
            val state = row["state"] as? String ?: return@mapNotNull null
            ExecutiveStatusRow(id.toString(), label, state, row["expected_decision_date"]?.toString())
        }?.let { ExecutiveSection("PARTIAL", it, EXECUTIVE_COMMERCIAL_SOURCE, null, true) }

    override fun recordedObligations(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveFinanceObligation>? {
        val desk = finance ?: return null
        val payables = desk.exposure(actor, organizationId, "AP", 0)
        val receivables = desk.exposure(actor, organizationId, "AR", 0)
        check(payables.organizationId == organizationId && receivables.organizationId == organizationId &&
            payables.kind == "AP" && receivables.kind == "AR" && payables.asOfDate == receivables.asOfDate &&
            !payables.isBankBalance && !receivables.isBankBalance)
        val rows = listOf(payables, receivables).flatMap { exposure ->
            exposure.totals.map { total ->
                ExecutiveFinanceObligation(exposure.kind, total.currency, total.knownOutstanding, total.knownOverdue,
                    total.exceptionCount, total.openWithoutDueDate)
            }
        }
        val partial = rows.any { it.exceptionCount > 0 }
        return ExecutiveSection(if (partial) "PARTIAL" else "CURRENT", rows,
            "FINANCE_RECORDED_OBLIGATIONS", payables.asOfDate, partial)
    }

    override fun needsYou(actor: UUID, correlationId: String): ExecutiveSection<ExecutiveDecision> {
        // WorkQueue revalidates current approval authority and ability to decide.
        val page = inbox.workQueue(actor, null, 20, correlationId)
        return ExecutiveSection(
            status = if (page.nextCursor != null) "PARTIAL" else "CURRENT",
            source = "INBOX_WORK_QUEUE",
            sourceAsOf = page.asOf,
            partial = page.nextCursor != null,
            nextCursor = page.nextCursor,
            items = page.items.filter { it.actionable && it.state == "OPEN" }.map { item ->
                val readPath = when (item.sourceType to item.actionKey) {
                    "APPROVAL_REQUEST" to "DECIDE_APPROVAL" -> "/v1/approvals/" + item.sourceId
                    else -> "/v1/inbox/" + item.inboxItemId
                }
                ExecutiveDecision(
                    safeTitleCode = item.safeTitleCode,
                    safeSummary = item.safeSummary,
                    attentionClass = item.attentionClass,
                    updatedAt = item.updatedAt,
                    reference = ExecutiveSourceReference(
                        module = "INBOX",
                        sourceType = item.sourceType,
                        sourceId = item.sourceId,
                        sourceVersion = item.sourceVersion,
                        readPath = readPath,
                        inboxItemId = item.inboxItemId.takeIf { item.sourceType == "APPROVAL_REQUEST" && item.actionKey == "DECIDE_APPROVAL" },
                    ),
                )
            },
        )
    }

    override fun projects(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveProject> {
        // ProjectService and ProjectHealth independently enforce current read access.
        val window = projectService.myProjects(actor, organizationId, 31)
            .filter { it.organizationId == organizationId }
        var someHealthUnavailable = false
        val items = window.take(30).map { project ->
            val health = try {
                projectHealth.health(actor, project.projectId)
            } catch (_: ProductApiException) {
                someHealthUnavailable = true
                null
            }
            ExecutiveProject(
                projectId = project.projectId.toString(),
                projectCode = project.projectCode,
                name = project.name,
                lifecycleState = project.lifecycleState.name,
                projectVersion = project.version,
                projectUpdatedAt = project.updatedAt.toString(),
                healthState = health?.state?.name ?: "UNAVAILABLE",
                healthAsOf = health?.asOf?.toString(),
                healthPolicyRevision = health?.healthPolicyRevision,
                reasonCodes = health?.reasonCodes.orEmpty(),
                signals = health?.signals.orEmpty().filter { it.current }.map { signal ->
                    ExecutiveHealthSignal(
                        code = signal.signalCode.name,
                        severity = signal.severity.name,
                        summary = signal.summary,
                        lastObservedAt = signal.lastObservedAt.toString(),
                        reference = ExecutiveSourceReference(
                            module = "PROJECTS",
                            sourceType = signal.sourceType,
                            sourceId = signal.sourceId.toString(),
                            sourceVersion = signal.sourceVersion,
                            readPath = "/v1/projects/" + project.projectId + "/health",
                        ),
                    )
                },
                reference = ExecutiveSourceReference(
                    module = "PROJECTS",
                    sourceType = "PROJECT",
                    sourceId = project.projectId.toString(),
                    sourceVersion = project.version,
                    readPath = "/v1/projects/" + project.projectId,
                ),
            )
        }
        // The source bounds its persistence query BEFORE visibility filtering;
        // fewer than 30 visible projects cannot prove portfolio completeness.
        return ExecutiveSection(
            status = "PARTIAL",
            items = items,
            source = "PROJECTS_AND_PROJECT_HEALTH",
            sourceAsOf = null, // Each record has its own real updatedAt/healthAsOf.
            partial = true,
            unavailableReason = if (someHealthUnavailable) "SOME_PROJECT_HEALTH_UNAVAILABLE" else null,
        )
    }

    override fun assetExceptions(actor: UUID, organizationId: UUID): ExecutiveSection<ExecutiveAssetException> {
        val allowed = warehouses.warehouses(actor, organizationId)
            .filter { it.organizationId == organizationId }
            .sortedWith(compareBy({ it.code }, { it.warehouseId.toString() }))
        val warehouseWindow = allowed.take(8)
        var capped = allowed.size > warehouseWindow.size
        var inaccessibleQueue = false
        val items = mutableListOf<ExecutiveAssetException>()
        for (warehouse in warehouseWindow) {
            // Never run additional warehouse queries once the bounded response
            // is full. An unread warehouse means PARTIAL, never zero.
            if (items.size >= 30) {
                capped = true
                break
            }
            val queue = try {
                // AssetService checks the actor's warehouse access again at read time.
                assetService.queue(actor, warehouse.warehouseId, null)
            } catch (_: ProductApiException) {
                inaccessibleQueue = true
                emptyList()
            }
            if (queue.size >= 100) capped = true // Source's own page cap.
            for (asset in queue) {
                if (items.size >= 30) {
                    capped = true
                    break
                }
                items.add(
                        ExecutiveAssetException(
                            warehouseId = warehouse.warehouseId.toString(),
                            assetId = asset.id.toString(),
                            assetCode = asset.assetCode,
                            name = asset.name,
                            availabilityState = asset.availability.state,
                            calibrationStatus = asset.availability.calibrationStatus,
                            maintenanceStatus = asset.availability.maintenanceStatus,
                            reasonCodes = asset.availability.reasons.map { it.code },
                            evaluatedAt = asset.availability.evaluatedAt,
                            reference = ExecutiveSourceReference(
                                module = "WAREHOUSE",
                                sourceType = "ASSET",
                                sourceId = asset.id.toString(),
                                sourceVersion = asset.availability.assetVersion,
                                readPath = "/v1/assets/" + asset.id + "/availability",
                            ),
                        ),
                    )
            }
        }
        return ExecutiveSection(
            status = if (capped || inaccessibleQueue) "PARTIAL" else "CURRENT",
            items = items,
            source = "ASSET_SERVICE_QUEUE",
            sourceAsOf = null, // Each asset includes actual source evaluation time.
            partial = capped || inaccessibleQueue,
            unavailableReason = if (inaccessibleQueue) "SOME_WAREHOUSE_QUEUES_UNAVAILABLE" else null,
        )
    }
}

@Service
class ExecutiveHomeService(
    private val sources: ExecutiveSources,
    private val access: ExecutiveOrganizationAccess,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun home(actor: UUID, organizationId: UUID, correlationId: String): ExecutiveHomeResponse {
        // Reject a foreign or revoked org BEFORE evaluating any actor-wide Inbox
        // data; a guessed organization ID cannot reveal another membership.
        requireCurrentOrganizationAccess(actor, organizationId)
        val decisions = safely("INBOX_WORK_QUEUE") { sources.needsYou(actor, correlationId) }
        val projectHealth = safely("PROJECTS_AND_PROJECT_HEALTH") { sources.projects(actor, organizationId) }
        val assetQueue = safely("ASSET_SERVICE_QUEUE") { sources.assetExceptions(actor, organizationId) }
        val obligations = safely("FINANCE_RECORDED_OBLIGATIONS") {
            sources.recordedObligations(actor, organizationId) ?: ExecutiveSection(
                "UNAVAILABLE", emptyList(), "FINANCE_RECORDED_OBLIGATIONS", null, false,
                unavailableReason = "SOURCE_READ_FAILED_OR_NOT_AUTHORIZED",
            )
        }
        val supportWork = optionalWindow(EXECUTIVE_SUPPORT_SOURCE) { sources.supportWork(actor, organizationId) }
        val maintenanceWork = optionalWindow(EXECUTIVE_MAINTENANCE_SOURCE) { sources.maintenanceWork(actor, organizationId) }
        val handoverWork = optionalWindow(EXECUTIVE_HANDOVER_SOURCE) { sources.handoverWork(actor, organizationId) }
        val payrollWork = optionalWindow(EXECUTIVE_PAYROLL_SOURCE) { sources.payrollWork(actor, organizationId) }
        val commercialWork = optionalWindow(EXECUTIVE_COMMERCIAL_SOURCE) { sources.commercialWork(actor, organizationId) }

        // A membership may be revoked while the source queries run. Never
        // deliver a successful cross-domain snapshot if that has happened.
        // The source modules independently reauthorize each individual read.
        requireCurrentOrganizationAccess(actor, organizationId)

        return ExecutiveHomeResponse(
            viewerIdentityId = actor.toString(),
            organizationId = organizationId.toString(),
            // Composition timestamp belongs AFTER its source reads.
            asOf = clock.instant().toString(),
            correlationId = correlationId,
            needsYouScope = "CURRENT_ACTOR_ACROSS_AUTHORIZED_MEMBERSHIPS",
            needsYou = decisions,
            projects = projectHealth,
            assetExceptions = assetQueue,
            pendingDomains = buildList {
                if (payrollWork.status == "UNAVAILABLE") add(ExecutivePendingDomain("PAYROLL"))
                if (commercialWork.status == "UNAVAILABLE") add(ExecutivePendingDomain("SALES"))
                if (handoverWork.status == "UNAVAILABLE") add(ExecutivePendingDomain("HANDOVER"))
                add(ExecutivePendingDomain("SECURITY_HARDWARE"))
            },
            recordedObligations = obligations,
            supportWork = supportWork,
            maintenanceWork = maintenanceWork,
            payrollWork = payrollWork,
            commercialWork = commercialWork,
            handoverWork = handoverWork,
        )
    }

    private fun <T> optionalWindow(source: String, read: () -> ExecutiveSection<T>?) =
        safely(source) {
            read() ?: ExecutiveSection(
                "UNAVAILABLE", emptyList(), source, null, false,
                unavailableReason = "SOURCE_DISABLED_OR_NOT_AUTHORIZED",
            )
        }

    private fun requireCurrentOrganizationAccess(actor: UUID, organizationId: UUID) {
        if (!access.isCurrentMember(actor, organizationId)) {
            throw ProductApiException(
                code = "EXECUTIVE_HOME_NOT_FOUND",
                message = "The executive home is unavailable.",
                status = HttpStatus.NOT_FOUND,
            )
        }
    }

    private inline fun <T> safely(source: String, block: () -> ExecutiveSection<T>): ExecutiveSection<T> =
        try {
            block()
        } catch (error: Exception) {
            log.warn("Executive source {} unavailable; fail-closed", source, error)
            ExecutiveSection(
                status = "UNAVAILABLE",
                items = emptyList(),
                source = source,
                sourceAsOf = null,
                partial = false,
                unavailableReason = "SOURCE_READ_FAILED_OR_NOT_AUTHORIZED",
            )
        }
}

@RestController
class ExecutiveHomeController(
    private val service: ExecutiveHomeService,
    @Value("\${hiltech.executive.home-enabled:false}") private val enabled: Boolean,
) {
    @GetMapping("/v1/executive/home")
    fun home(request: HttpServletRequest, @RequestParam organizationId: String): ResponseEntity<ExecutiveHomeResponse> {
        if (!enabled) {
            throw ProductApiException(
                code = "EXECUTIVE_HOME_DISABLED",
                message = "Executive Home is not enabled for this deployment.",
                status = HttpStatus.SERVICE_UNAVAILABLE,
            )
        }
        val context = HiltechRequestContext.current(request)
        val actor = context.identityId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: throw ProductApiException(
                code = "UNAUTHENTICATED",
                message = "Authentication is required.",
                status = HttpStatus.UNAUTHORIZED,
            )
        val org = try {
            UUID.fromString(organizationId)
        } catch (_: IllegalArgumentException) {
            throw ProductApiException(
                code = "INVALID_ORGANIZATION_ID",
                message = "A valid organization ID is required.",
                status = HttpStatus.BAD_REQUEST,
            )
        }
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(service.home(actor, org, context.correlationId))
    }
}
