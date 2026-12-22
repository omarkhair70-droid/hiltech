package com.hiltech.server.work

import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.IdempotencyKeyContract
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.IdempotentCommandOutcome
import com.hiltech.server.platform.IdempotentCommandSpec
import com.hiltech.server.platform.ProductApiException
import com.hiltech.server.projects.ProjectAuthorizationPort
import com.hiltech.server.projects.ProjectSnapshot
import com.hiltech.server.projects.ProjectsPersistencePort
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

data class ProjectMeasurementLine(
    val lineId: UUID, val code: String, val description: String, val unit: String,
    val awarded: String, val measured: String,
)
data class ProjectMeasurementWork(val id: UUID, val version: Long, val title: String)
data class ProjectMeasurementEvent(
    val id: UUID, val lineId: UUID, val workOrderId: UUID, val quantityDelta: String,
    val correctionOf: UUID?, val corrected: Boolean, val reason: String, val recordedAt: String,
)
data class ProjectMeasurementPage(
    val projectId: UUID, val organizationId: UUID, val quoteId: UUID, val lines: List<ProjectMeasurementLine>,
    val acceptedWork: List<ProjectMeasurementWork>, val events: List<ProjectMeasurementEvent>,
)
data class ProjectMeasurementCommand(
    val operationId: UUID, val quoteId: UUID, val lineId: UUID, val workOrderId: UUID, val workVersion: Long,
    val quantity: String?, val correctionOf: UUID?, val reason: String,
)
data class ProjectMeasurementReceipt(val measurement: ProjectMeasurementEvent, val replayed: Boolean)

@Service
class ProjectMeasurementService(
    private val jdbc: JdbcTemplate,
    private val projects: ProjectsPersistencePort,
    private val authorization: ProjectAuthorizationPort,
    private val work: WorkPersistencePort,
    private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,
    private val clock: Clock,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun page(actor: UUID, id: UUID): ProjectMeasurementPage {
        val project = managedProject(actor, id)
        val quote = awardedQuote(project)
        val lines = jdbc.query("""
            SELECT l.id,l.line_code,l.description,l.unit,l.quantity,COALESCE(sum(m.quantity_delta),0) AS measured
            FROM commercial_quote_line l LEFT JOIN project_awarded_quantity_measurement m
                ON m.organization_id=? AND m.project_id=? AND m.quote_line_id=l.id
            WHERE l.quote_version_id=? GROUP BY l.id ORDER BY l.line_code,l.id
        """.trimIndent(), { row, _ ->
            ProjectMeasurementLine(row.getObject(1, UUID::class.java), row.getString(2), row.getString(3),
                row.getString(4), row.getBigDecimal(5).display(), row.getBigDecimal(6).display())
        }, project.organizationId, id, quote)
        val jobs = work.workOrders(id).filter {
            it.organizationId == project.organizationId && it.projectId == id && it.lifecycleState in acceptedStates
        }.map { ProjectMeasurementWork(it.workOrderId, it.version, it.title) }
        return ProjectMeasurementPage(id, project.organizationId, quote, lines, jobs, events(project))
    }

    fun record(actor: UUID, id: UUID, request: ProjectMeasurementCommand, correlation: String): ProjectMeasurementReceipt {
        val project = managedProject(actor, id)
        val reason = request.reason.trim().takeIf { it.length in 1..500 } ?: invalid()
        val entered = if (request.correctionOf == null) {
            request.quantity?.trim()?.takeIf { it.matches(quantityPattern) }?.toBigDecimal()
                ?.takeIf { it.signum() > 0 } ?: invalid()
        } else {
            if (request.quantity != null) invalid()
            null
        }
        val measurementId = UUID.nameUUIDFromBytes("hiltech:project-quantity:${request.operationId}".toByteArray(Charsets.UTF_8))
        val result = try {
            commands.execute(IdempotentCommandSpec(
                request.operationId, actor, "PROJECT_MEASUREMENT_RECORDED", "PROJECT", id,
                IdempotencyKeyContract.fingerprint(listOf(request.quoteId, request.lineId, request.workOrderId,
                    request.workVersion, entered?.display(), request.correctionOf, reason).joinToString("|")), correlation,
            )) {
                if (managedProject(actor, id).organizationId != project.organizationId ||
                    awardedQuote(project) != request.quoteId) conflict()
                val source = work.workOrder(request.workOrderId)
                if (source == null || source.projectId != id || source.organizationId != project.organizationId ||
                    source.version != request.workVersion || source.lifecycleState !in acceptedStates) conflict()
                val quantity = entered ?: request.correctionOf?.let { original ->
                    events(project, original).singleOrNull()?.takeIf {
                        it.correctionOf == null && !it.corrected && it.lineId == request.lineId && it.workOrderId == request.workOrderId
                    }?.quantityDelta?.toBigDecimal()?.negate()
                } ?: conflict()
                val at = clock.instant()
                jdbc.update("""
                    INSERT INTO project_awarded_quantity_measurement(
                        id,organization_id,project_id,quote_line_id,work_order_id,work_version,quantity_delta,
                        correction_of,reason,recorded_by,recorded_at
                    ) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(), measurementId, project.organizationId, id, request.lineId, request.workOrderId,
                    request.workVersion, quantity, request.correctionOf, reason, actor, at.atOffset(ZoneOffset.UTC))
                audit.append(AuditEventRecord(actorUserId = actor,
                    action = if (request.correctionOf == null) "PROJECT_MEASUREMENT_RECORDED" else "PROJECT_MEASUREMENT_REVERSED",
                    targetType = "PROJECT_MEASUREMENT", targetId = measurementId, occurredAt = at, correlationId = correlation,
                    newStateRef = id.toString()))
                IdempotentCommandOutcome("PROJECT_MEASUREMENT_RECORDED")
            }
        } catch (_: DataIntegrityViolationException) {
            conflict()
        }
        return ProjectMeasurementReceipt(events(project, measurementId).singleOrNull() ?: missing(), result.replayed)
    }

    private fun events(project: ProjectSnapshot, event: UUID? = null): List<ProjectMeasurementEvent> =
        jdbc.query("""
            SELECT m.id,m.quote_line_id,m.work_order_id,m.quantity_delta,m.correction_of,m.reason,m.recorded_at,
                EXISTS (SELECT 1 FROM project_awarded_quantity_measurement c WHERE c.correction_of=m.id) AS corrected
            FROM project_awarded_quantity_measurement m WHERE m.organization_id=? AND m.project_id=?
                AND (CAST(? AS uuid) IS NULL OR m.id=?)
            ORDER BY m.recorded_at DESC,m.id DESC LIMIT 25
        """.trimIndent(), { row, _ ->
            ProjectMeasurementEvent(row.getObject(1, UUID::class.java), row.getObject(2, UUID::class.java),
                row.getObject(3, UUID::class.java), row.getBigDecimal(4).display(), row.getObject(5, UUID::class.java),
                row.getBoolean("corrected"), row.getString(6), row.getObject(7, OffsetDateTime::class.java).toInstant().toString())
        }, project.organizationId, project.projectId, event, event)

    private fun managedProject(actor: UUID, id: UUID): ProjectSnapshot =
        projects.project(id, clock.instant())?.takeIf { authorization.canManageProject(actor, it) } ?: missing()

    private fun awardedQuote(project: ProjectSnapshot): UUID = jdbc.query("""
        SELECT quote_version_id FROM commercial_finance_award_source WHERE organization_id=? AND project_id=?
    """.trimIndent(), { row, _ -> row.getObject(1, UUID::class.java) }, project.organizationId, project.projectId)
        .singleOrNull() ?: missing()

    private fun BigDecimal.display() = stripTrailingZeros().toPlainString()

    private companion object {
        val quantityPattern = Regex("[0-9]{1,16}(\\.[0-9]{1,4})?")
        val acceptedStates = setOf(WorkOrderLifecycle.ACCEPTED, WorkOrderLifecycle.CLOSED)
        fun missing(): Nothing = throw ProductApiException("PROJECT_MEASUREMENT_UNAVAILABLE", "Awarded project measurements are unavailable.", HttpStatus.NOT_FOUND)
        fun invalid(): Nothing = throw ProductApiException("PROJECT_MEASUREMENT_INVALID", "A quantity and reason are required.", HttpStatus.BAD_REQUEST)
        fun conflict(): Nothing = throw ProductApiException("PROJECT_MEASUREMENT_SOURCE_CONFLICT", "Reload the awarded quantity and accepted work.", HttpStatus.CONFLICT)
    }
}

@RestController
@RequestMapping("/v1/projects/{projectId}/measured-quantities")
class ProjectMeasurementController(private val measurements: ProjectMeasurementService) {
    @GetMapping
    fun page(http: HttpServletRequest, @PathVariable projectId: UUID) =
        org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
            .body(measurements.page(actor(http), projectId))

    @PostMapping
    fun record(
        http: HttpServletRequest, @PathVariable projectId: UUID, @RequestHeader("Idempotency-Key") key: String,
        @RequestBody body: ProjectMeasurementCommand,
    ): ProjectMeasurementReceipt {
        IdempotencyKeyContract.requireMatches(key, body.operationId)
        return measurements.record(actor(http), projectId, body, HiltechRequestContext.current(http).correlationId)
    }

    private fun actor(http: HttpServletRequest): UUID = HiltechRequestContext.current(http).identityId
        ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: throw ProductApiException("UNAUTHENTICATED", "Authentication required.", HttpStatus.UNAUTHORIZED)
}
