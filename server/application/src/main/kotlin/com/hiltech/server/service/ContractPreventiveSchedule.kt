package com.hiltech.server.service

import com.hiltech.server.approval.ApprovalDecisionConstraint
import com.hiltech.server.approval.ApprovalDecisionContext
import com.hiltech.server.approval.ApprovalDecisionType
import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalPolicyMode
import com.hiltech.server.approval.ApprovalReadService
import com.hiltech.server.approval.ApprovalRequestState
import com.hiltech.server.approval.ApprovalSubjectRef
import com.hiltech.server.approval.ApprovalSubjectVersionSource
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.IdempotencyKeyContract
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.IdempotentCommandOutcome
import com.hiltech.server.platform.IdempotentCommandSpec
import com.hiltech.server.platform.ProductApiException
import com.hiltech.server.projects.ProjectSnapshot
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

const val PREVENTIVE_SCHEDULE_SUBJECT = "SERVICE_PREVENTIVE_SCHEDULE"
private const val PREVENTIVE_POLICY = "SERVICE_PREVENTIVE_SCHEDULE_REVIEW"
private const val PREVENTIVE_REVIEWER = "SERVICE_PREVENTIVE_SCHEDULE_REVIEWER"

data class PreventiveScheduleInput(
    val operationId: UUID, val siteId: UUID, val termsReference: String, val zone: String,
    val firstDue: LocalDate, val lastDue: LocalDate, val minute: Int, val cadence: String, val every: Int,
)
data class PreventiveActivation(val operationId: UUID)
data class PreventiveVisitInput(
    val operationId: UUID, val workOrderId: UUID, val workVersion: Long, val fieldDate: Instant?, val reason: String?,
)
data class PreventiveSiteDto(val id: UUID, val name: String)
data class PreventiveDueDto(
    val date: String, val due: String, val status: String, val fieldVisitId: UUID?, val fieldDate: String?,
    val workTitle: String?, val reason: String?,
)
data class PreventiveScheduleDto(
    val id: UUID, val siteId: UUID, val siteName: String, val termsReference: String, val zone: String,
    val firstDue: String, val lastDue: String, val minute: Int, val cadence: String,
    val every: Int, val state: String, val plannedCount: Int, val due: List<PreventiveDueDto>,
)
data class PreventiveProjectDto(
    val canPrepare: Boolean, val sites: List<PreventiveSiteDto>, val schedules: List<PreventiveScheduleDto>,
)

internal fun preventiveDates(first: LocalDate, last: LocalDate, cadence: String, every: Int): List<LocalDate> {
    require(cadence in setOf("WEEK", "MONTH") && every in 1..12 && last >= first && last <= first.plusYears(5))
    return generateSequence(0L) { it + 1 }.map { sequence ->
        if (cadence == "WEEK") first.plusWeeks(sequence * every) else first.plusMonths(sequence * every)
    }.takeWhile { it <= last }.toList()
}

internal data class PreventiveSource(
    val subject: ApprovalSubjectRef, val project: UUID, val contract: UUID, val proof: UUID,
    val input: PreventiveScheduleInput, val author: UUID, val siteName: String, val policy: Int,
    val binding: UUID, val bindingVersion: Long,
)

@Component
class PreventiveScheduleReviewSource(
    private val jdbc: JdbcTemplate,
    private val projects: ContractSlaSource,
    private val approvals: ApprovalPersistencePort,
    private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun reviewer(org: UUID, author: UUID): Triple<Int, UUID, Long>? {
        val now = clock.instant()
        val policy = approvals.loadActivePolicy(org, PREVENTIVE_POLICY, now)?.takeIf {
            it.organizationId == org && it.mode == ApprovalPolicyMode.SINGLE && it.approvalRequired && it.authorityKey == PREVENTIVE_REVIEWER
        } ?: return null
        val binding = approvals.resolveCurrentAuthority(org, PREVENTIVE_REVIEWER, now)?.takeIf {
            it.organizationId == org && it.authorityKey == PREVENTIVE_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != author && projects.member(org, it.principalId)
        } ?: return null
        return Triple(policy.versionNumber, binding.id, binding.version)
    }

    internal fun sites(org: UUID, project: UUID) = jdbc.query("""
        SELECT s.id,s.name FROM project_site p JOIN site s ON s.id=p.site_id AND s.organization_id=p.organization_id
        WHERE p.organization_id=? AND p.project_id=? AND p.lifecycle_state IN ('ACTIVE','PLANNED') AND s.status='ACTIVE'
        ORDER BY s.name,s.id
    """.trimIndent(), { r, _ -> PreventiveSiteDto(r.preventionId("id"), r.getString("name")) }, org, project)

    internal fun rows(org: UUID, project: UUID) = jdbc.query("""
        SELECT p.*,s.name FROM service_preventive_schedule p JOIN site s ON s.id=p.site_id
        WHERE p.organization_id=? AND p.project_id=? ORDER BY p.prepared_at DESC,p.id LIMIT 50
    """.trimIndent(), { r, _ -> row(r) }, org, project)

    internal fun one(org: UUID, id: UUID) = jdbc.query("""
        SELECT p.*,s.name FROM service_preventive_schedule p JOIN site s ON s.id=p.site_id
        WHERE p.organization_id=? AND p.id=?
    """.trimIndent(), { r, _ -> row(r) }, org, id).singleOrNull()

    override fun supports(subjectType: String) = subjectType == PREVENTIVE_SCHEDULE_SUBJECT

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val p = one(subject.organizationId, subject.subjectId)?.takeIf { it.subject == subject } ?: return false
        val project = projects.project(p.project) ?: return false
        return hasTerms(p) && projects.manages(p.author, project) &&
            reviewer(subject.organizationId, p.author) == Triple(p.policy, p.binding, p.bindingVersion)
    }

    internal fun hasTerms(p: PreventiveSource): Boolean {
        val c = projects.contract(p.subject.organizationId, p.project) ?: return false
        return c.id == p.contract && c.evidence == p.proof &&
            sites(p.subject.organizationId, p.project).any { it.id == p.input.siteId } &&
            c.start?.let { p.input.firstDue >= it } != false && c.end?.let { p.input.lastDue <= it } != false
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor != context.requesterUserId && context.policyKey == PREVENTIVE_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))

    private fun row(r: ResultSet): PreventiveSource {
        val id = r.preventionId("id")
        val input = PreventiveScheduleInput(id, r.preventionId("site_id"), r.getString("terms_reference"),
            r.getString("time_zone"), r.getObject("first_due", LocalDate::class.java), r.getObject("last_due", LocalDate::class.java),
            r.getInt("due_minute"), r.getString("cadence"), r.getInt("cadence_count"))
        return PreventiveSource(ApprovalSubjectRef(r.preventionId("organization_id"), PREVENTIVE_SCHEDULE_SUBJECT, id, r.getLong("review_version")),
            r.preventionId("project_id"), r.preventionId("contract_id"), r.preventionId("agreement_evidence_id"), input,
            r.preventionId("prepared_by"), r.getString("name"), r.getInt("approval_policy_version"),
            r.preventionId("approval_binding_id"), r.getLong("approval_binding_version"))
    }
}

@Service
class ContractPreventiveScheduleService(
    private val jdbc: JdbcTemplate,
    private val projects: ContractSlaSource,
    private val source: PreventiveScheduleReviewSource,
    private val maintenance: MaintenanceVisitService,
    private val approvals: ApprovalEngineService,
    private val approvalStore: ApprovalPersistencePort,
    private val approvalReads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun read(actor: UUID, project: UUID): PreventiveProjectDto {
        val org = manageable(actor, project).organizationId
        val sites = source.sites(org, project)
        val canPrepare = sites.isNotEmpty() && projects.contract(org, project) != null && source.reviewer(org, actor) != null
        return PreventiveProjectDto(canPrepare, sites, source.rows(org, project).map { view(it, includeDue = false) })
    }

    @Transactional(readOnly = true)
    fun schedule(actor: UUID, project: UUID, id: UUID): PreventiveScheduleDto = view(current(actor, project, id), includeDue = true)

    @Transactional(readOnly = true)
    fun review(actor: UUID, id: UUID): PreventiveScheduleDto {
        val a = approvalStore.loadPendingAssignedRequest(id)?.takeIf {
            it.subjectType == PREVENTIVE_SCHEDULE_SUBJECT && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: preventiveUnavailable()
        approvalReads.one(actor, id)
        val p = source.one(a.organizationId, a.subjectId)?.takeIf {
            it.subject.subjectVersion == a.subjectVersion && source.isCurrent(it.subject)
        } ?: preventiveStale()
        return view(p, includeDue = false)
    }

    @Transactional
    fun prepare(actor: UUID, project: UUID, input: PreventiveScheduleInput, correlation: String): PreventiveScheduleDto {
        val org = manageable(actor, project).organizationId
        val id = nameId("preventive:${input.operationId}")
        val reference = input.termsReference.trim()
        if (reference.length !in 1..180 || input.zone !in ZoneId.getAvailableZoneIds() || input.minute !in 0..1439 ||
            input.cadence !in setOf("WEEK", "MONTH") || input.every !in 1..12 ||
            input.lastDue < input.firstDue || input.lastDue > input.firstDue.plusYears(5)
        ) preventiveInvalid()
        write(actor, id, input.operationId, "SERVICE_PREVENTIVE_PREPARED", "$project|$input", correlation) {
            lockProject(org, project)
            manageable(actor, project)
            val contract = projects.contract(org, project) ?: preventiveUnavailable()
            if (source.sites(org, project).none { it.id == input.siteId } || contract.start?.let { input.firstDue < it } == true ||
                contract.end?.let { input.lastDue > it } == true
            ) preventiveInvalid()
            val review = source.reviewer(org, actor) ?: preventiveUnavailable()
            val digest = MessageDigest.getInstance("SHA-256").digest("$input|${contract.id}|${contract.evidence}|$review".encodeToByteArray())
            val version = ByteBuffer.wrap(digest).long.and(Long.MAX_VALUE).coerceAtLeast(1)
            jdbc.update("""
                INSERT INTO service_preventive_schedule(id,organization_id,project_id,site_id,contract_id,agreement_evidence_id,
                    terms_reference,time_zone,first_due,last_due,due_minute,cadence,cadence_count,prepared_by,prepared_at,
                    review_version,approval_policy_version,approval_binding_id,approval_binding_version)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), id, org, project, input.siteId, contract.id, contract.evidence, reference, input.zone,
                input.firstDue, input.lastDue, input.minute, input.cadence, input.every, actor, clock.instant().atOffset(ZoneOffset.UTC),
                version, review.first, review.second, review.third)
            val result = approvals.requestException(actor, nameId("preventive-review:$id"),
                ApprovalSubjectRef(org, PREVENTIVE_SCHEDULE_SUBJECT, id, version), PREVENTIVE_POLICY,
                "SERVICE_PREVENTIVE_SCHEDULE_REVIEW", null, correlation, allowAuthorityBypass = false)
            if (result.state != ApprovalRequestState.PENDING || result.approvalRequestId == null || result.policyVersion != review.first)
                preventiveStale()
        }
        return view(current(actor, project, id), includeDue = false)
    }

    @Transactional
    fun activate(actor: UUID, project: UUID, id: UUID, input: PreventiveActivation, correlation: String): PreventiveScheduleDto {
        val before = current(actor, project, id)
        write(actor, id, input.operationId, "SERVICE_PREVENTIVE_ACTIVATED", "$project|$id", correlation) {
            lockProject(before.subject.organizationId, project)
            val p = current(actor, project, id)
            if (!source.hasTerms(p) || approvals.subjectStatus(p.subject, PREVENTIVE_POLICY)?.state != ApprovalRequestState.APPROVED)
                preventiveStale()
            val d = p.input
            val dates = preventiveDates(d.firstDue, d.lastDue, d.cadence, d.every)
            val at = clock.instant().atOffset(ZoneOffset.UTC)
            jdbc.batchUpdate("""
                INSERT INTO service_preventive_occurrence(schedule_id,organization_id,project_id,site_id,due_local_date,due_at,activated_by,activated_at)
                VALUES (?,?,?,?,?,((CAST(? AS date)::timestamp+make_interval(mins=>?)) AT TIME ZONE ?),?,?)
                ON CONFLICT (schedule_id,due_local_date) DO NOTHING
            """.trimIndent(), dates.map { date -> arrayOf<Any>(id, p.subject.organizationId, project, d.siteId, date, date, d.minute, d.zone, actor, at) })
        }
        return view(current(actor, project, id), includeDue = true)
    }

    @Transactional
    fun attach(actor: UUID, project: UUID, id: UUID, date: LocalDate, input: PreventiveVisitInput, correlation: String): PreventiveScheduleDto {
        val before = current(actor, project, id)
        val reason = input.reason?.trim()?.takeIf { it.isNotEmpty() }
        if (reason != null && reason.length > 500) preventiveInvalid()
        write(actor, id, input.operationId, "SERVICE_PREVENTIVE_WORK_LINKED", "$project|$date|$input", correlation) {
            lockProject(before.subject.organizationId, project)
            val p = current(actor, project, id)
            if (!source.hasTerms(p)) preventiveStale()
            val due = jdbc.query("""
                SELECT o.due_at FROM service_preventive_occurrence o
                WHERE o.schedule_id=? AND o.due_local_date=? AND NOT EXISTS (
                    SELECT 1 FROM service_preventive_visit_assignment a WHERE a.schedule_id=o.schedule_id AND a.due_local_date=o.due_local_date
                ) FOR UPDATE OF o
            """.trimIndent(), { r, _ -> r.getObject(1, OffsetDateTime::class.java).toInstant() }, id, date).singleOrNull() ?: preventiveStale()
            val planned = input.fieldDate ?: due
            if ((planned != due) != (reason != null)) preventiveInvalid()
            val at = clock.instant()
            if (planned <= at) preventiveInvalid()
            val choice = maintenance.workChoices(project, actor).singleOrNull {
                it.workOrderId == input.workOrderId.toString() && it.siteId == p.input.siteId.toString() && it.version == input.workVersion
            } ?: preventiveStale()
            val visit = maintenance.draft(project, actor, nameId("preventive-field:${input.operationId}"),
                UUID.fromString(choice.workOrderId), input.workVersion, planned, correlation)
            jdbc.update("""
                INSERT INTO service_preventive_visit_assignment(schedule_id,due_local_date,visit_id,work_order_id,attached_by,attached_at,reschedule_reason)
                VALUES(?,?,?,?,?,?,?)
            """.trimIndent(), id, date, UUID.fromString(visit.visitId), input.workOrderId, actor, at.atOffset(ZoneOffset.UTC), reason)
        }
        return view(current(actor, project, id), includeDue = true)
    }

    private fun current(actor: UUID, project: UUID, id: UUID): PreventiveSource {
        val scope = manageable(actor, project)
        return source.one(scope.organizationId, id)?.takeIf { it.project == project } ?: preventiveUnavailable()
    }

    private fun view(p: PreventiveSource, includeDue: Boolean): PreventiveScheduleDto {
        val id = p.subject.subjectId
        val state = approvals.subjectStatus(p.subject, PREVENTIVE_POLICY)?.state?.name ?: "UNAVAILABLE"
        val d = p.input
        val at = clock.instant().atOffset(ZoneOffset.UTC)
        val due = if (!includeDue) emptyList() else jdbc.query("""
            SELECT o.due_local_date,o.due_at,a.visit_id,v.planned_for,w.title,a.reschedule_reason,
                CASE WHEN r.resulting_state='COMPLETED_INTERNAL' THEN 'VISIT_COMPLETED_INTERNAL'
                    WHEN a.visit_id IS NOT NULL AND o.due_at<? THEN 'FIELD_VISIT_OVERDUE'
                    WHEN a.visit_id IS NOT NULL THEN 'FIELD_VISIT_PLANNED'
                    WHEN o.due_at<? THEN 'UNASSIGNED_OVERDUE' ELSE 'UNASSIGNED' END AS status
            FROM service_preventive_occurrence o
            LEFT JOIN service_preventive_visit_assignment a ON a.schedule_id=o.schedule_id AND a.due_local_date=o.due_local_date
            LEFT JOIN service_maintenance_visit_plan v ON v.id=a.visit_id
            LEFT JOIN work_order w ON w.id=a.work_order_id
            LEFT JOIN LATERAL (SELECT resulting_state FROM service_maintenance_review_event e
                WHERE e.visit_id=a.visit_id ORDER BY e.event_number DESC LIMIT 1) r ON TRUE
            WHERE o.schedule_id=? ORDER BY o.due_local_date
        """.trimIndent(), { r, _ ->
            PreventiveDueDto(r.getString("due_local_date"), r.getObject("due_at", OffsetDateTime::class.java).toInstant().toString(),
                r.getString("status"), r.getObject("visit_id", UUID::class.java),
                r.getObject("planned_for", OffsetDateTime::class.java)?.toInstant()?.toString(), r.getString("title"), r.getString("reschedule_reason"))
        }, at, at, id)
        val count = jdbc.queryForObject("SELECT count(*) FROM service_preventive_occurrence WHERE schedule_id=?", Int::class.java, id) ?: 0
        return PreventiveScheduleDto(id, d.siteId, p.siteName, d.termsReference, d.zone, d.firstDue.toString(), d.lastDue.toString(),
            d.minute, d.cadence, d.every, if (count > 0) "ACTIVE" else state, count, due)
    }

    private fun manageable(actor: UUID, id: UUID): ProjectSnapshot =
        projects.project(id)?.takeIf { projects.manages(actor, it) } ?: preventiveUnavailable()

    private fun lockProject(org: UUID, project: UUID) {
        jdbc.queryForObject("SELECT id FROM project WHERE organization_id=? AND id=? FOR UPDATE", UUID::class.java, org, project)
    }

    private fun write(actor: UUID, target: UUID, op: UUID, action: String, stamp: String, correlation: String, block: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(op, actor, action, PREVENTIVE_SCHEDULE_SUBJECT, target,
                IdempotencyKeyContract.fingerprint(stamp), correlation)) {
                block()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = PREVENTIVE_SCHEDULE_SUBJECT,
                    targetId = target, occurredAt = clock.instant(), correlationId = correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            preventiveStale()
        }
    }
}

@RestController
class ContractPreventiveScheduleController(private val service: ContractPreventiveScheduleService) {
    @GetMapping("/v1/projects/{project}/preventive-schedules")
    fun read(http: HttpServletRequest, @PathVariable project: UUID) = noStore(service.read(actor(http), project))
    @GetMapping("/v1/projects/{project}/preventive-schedules/{id}")
    fun schedule(http: HttpServletRequest, @PathVariable project: UUID, @PathVariable id: UUID) =
        noStore(service.schedule(actor(http), project, id))
    @GetMapping("/v1/preventive-schedule-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(actor(http), approval))
    @PostMapping("/v1/projects/{project}/preventive-schedules")
    fun prepare(http: HttpServletRequest, @PathVariable project: UUID, @RequestBody input: PreventiveScheduleInput) =
        noStore(service.prepare(actor(http), project, input, context(http, input.operationId)))
    @PostMapping("/v1/projects/{project}/preventive-schedules/{id}/activate")
    fun activate(http: HttpServletRequest, @PathVariable project: UUID, @PathVariable id: UUID, @RequestBody input: PreventiveActivation) =
        noStore(service.activate(actor(http), project, id, input, context(http, input.operationId)))
    @PostMapping("/v1/projects/{project}/preventive-schedules/{id}/occurrences/{date}/visit")
    fun attach(http: HttpServletRequest, @PathVariable project: UUID, @PathVariable id: UUID, @PathVariable date: LocalDate,
               @RequestBody input: PreventiveVisitInput) = noStore(service.attach(actor(http), project, id, date, input, context(http, input.operationId)))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED", "Sign in first.", HttpStatus.UNAUTHORIZED)
    private fun context(http: HttpServletRequest, id: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey, id)
    }.correlationId
    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun nameId(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun ResultSet.preventionId(column: String): UUID = getObject(column, UUID::class.java)
private fun preventiveUnavailable(): Nothing = throw ProductApiException("PREVENTIVE_UNAVAILABLE", "Authorized maintenance schedule required.", HttpStatus.NOT_FOUND)
private fun preventiveInvalid(): Nothing = throw ProductApiException("PREVENTIVE_INVALID", "Check the contractual recurrence or field visit dates.", HttpStatus.UNPROCESSABLE_ENTITY)
private fun preventiveStale(): Nothing = throw ProductApiException("PREVENTIVE_STALE", "Reload the maintenance schedule or available site work.", HttpStatus.CONFLICT)
