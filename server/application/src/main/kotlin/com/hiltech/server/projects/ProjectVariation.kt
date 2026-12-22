package com.hiltech.server.projects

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
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.ApplicationEventPublisher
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
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID

const val PROJECT_VARIATION_SUBJECT = "PROJECT_CONTRACT_VARIATION"
private const val VARIATION_POLICY = "PROJECT_CONTRACT_VARIATION_REVIEW"
private const val VARIATION_REVIEWER = "PROJECT_CONTRACT_VARIATION_REVIEWER"
private val amendableProjects = setOf(ProjectLifecycleState.PLANNING, ProjectLifecycleState.READY,
    ProjectLifecycleState.ACTIVE, ProjectLifecycleState.ON_HOLD)

data class PrepareVariationRequest(
    val operationId: UUID, val workPackageId: UUID, val workPackageVersion: Long,
    val reference: String, val issue: String, val technical: String, val schedule: String, val cost: String,
    val scope: String, val proposedEnd: LocalDate?, val valueChange: String, val revisesId: UUID? = null,
)
data class RecordVariationDecision(
    val operationId: UUID, val evidenceId: UUID, val clientReference: String, val result: String,
)
data class VariationWorkPackage(val id: UUID, val title: String, val version: Long, val plannedEnd: String?)
data class VariationEvidence(val id: UUID, val title: String)
data class ProjectVariationDto(
    val id: UUID, val reference: String, val workPackageId: UUID, val workPackageTitle: String,
    val issues: String, val technical: String, val schedule: String, val cost: String, val priorScope: String?,
    val updatedScope: String, val priorEnd: String?, val proposedEnd: String?, val currency: String,
    val valueChange: String, val state: String, val revisesId: UUID?, val clientReference: String?, val canRecordClientDecision: Boolean,
)
data class ProjectVariationsPage(
    val projectId: UUID, val canPrepare: Boolean, val currency: String?, val packages: List<VariationWorkPackage>,
    val evidence: List<VariationEvidence>, val rows: List<ProjectVariationDto>,
)
internal data class VariationContract(val id: UUID, val proof: UUID, val currency: String)
internal data class VariationSnapshot(
    val subject: ApprovalSubjectRef, val projectId: UUID, val contract: VariationContract, val baseline: Int,
    val author: UUID, val policy: Int, val binding: UUID, val bindingVersion: Long, val packageVersion: Long, val display: ProjectVariationDto,
)

internal fun variationAmount(raw: String): BigDecimal? {
    if (!Regex("""[+-]?\d{1,16}(\.\d{1,4})?""").matches(raw.trim())) return null
    return raw.trim().toBigDecimalOrNull()?.setScale(4, RoundingMode.UNNECESSARY)
}

@Component
class ProjectVariationSource(
    private val jdbc: JdbcTemplate, private val projects: ProjectsPersistencePort, private val planning: PlanningPersistencePort,
    private val auth: ProjectAuthorizationPort, private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun project(id: UUID) = projects.project(id, clock.instant())
    internal fun manages(actor: UUID, p: ProjectSnapshot) = auth.canManageProject(actor, p)
    internal fun workPackage(id: UUID) = planning.workPackage(id)

    internal fun contract(p: ProjectSnapshot): VariationContract? = jdbc.query("""
        SELECT c.id,c.signed_evidence_id,q.currency FROM commercial_support_contract_source s
        JOIN commercial_contract c ON c.id=s.contract_id AND c.organization_id=s.organization_id
        JOIN commercial_quote_version q ON q.id=c.quote_version_id AND q.organization_id=s.organization_id
        JOIN evidence e ON e.id=c.signed_evidence_id AND e.organization_id=s.organization_id
        JOIN evidence_upload_session u ON u.evidence_id=e.id
        WHERE s.organization_id=? AND s.project_id=? AND e.storage_state='READY' AND u.state='READY'
            AND e.object_key_ref IS NOT NULL AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
            AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
    """.trimIndent(), { r, _ -> VariationContract(r.vid("id"), r.vid("signed_evidence_id"), r.getString("currency")) },
        p.organizationId, p.projectId).singleOrNull()

    internal fun reviewer(org: UUID, preparer: UUID): Triple<Int, UUID, Long>? {
        val at = clock.instant()
        val p = approvals.loadActivePolicy(org, VARIATION_POLICY, at)?.takeIf {
            it.mode == ApprovalPolicyMode.SINGLE && it.approvalRequired && it.authorityKey == VARIATION_REVIEWER && it.organizationId == org
        } ?: return null
        val a = approvals.resolveCurrentAuthority(org, VARIATION_REVIEWER, at)?.takeIf {
            it.organizationId == org && it.authorityKey == VARIATION_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != preparer && approvals.isActiveOrganizationMember(org, it.principalId, at)
        } ?: return null
        return Triple(p.versionNumber, a.id, a.version)
    }

    internal fun evidence(p: ProjectSnapshot): List<VariationEvidence> = jdbc.query("""
        SELECT e.id,s.title FROM service_delivery_document_slot s
        JOIN evidence e ON e.target_id=s.id AND e.organization_id=s.organization_id
        JOIN evidence_upload_session u ON u.evidence_id=e.id
        WHERE s.organization_id=? AND s.project_id=? AND s.purpose='CLIENT_RESPONSE'
            AND e.target_type='SERVICE_DELIVERY_DOCUMENT' AND e.evidence_type_code='SERVICE_DELIVERY_CLIENT_RESPONSE'
            AND e.client_visibility_mode='INTERNAL_ONLY' AND e.storage_state='READY' AND u.state='READY'
            AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL AND e.sha256=u.expected_sha256
            AND e.size_bytes=u.expected_size_bytes AND e.object_key_ref IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM project_contract_variation_outcome o WHERE o.client_evidence_id=e.id
            )
        ORDER BY e.finalized_at DESC,e.id LIMIT 100
    """.trimIndent(), { r, _ -> VariationEvidence(r.vid("id"), r.getString("title")) }, p.organizationId, p.projectId)

    internal fun scopeIsCurrent(v: VariationSnapshot, p: ProjectSnapshot): Boolean {
        val w = workPackage(v.display.workPackageId) ?: return false
        return p.lifecycleState in amendableProjects && p.organizationId == v.subject.organizationId && p.projectId == v.projectId &&
            p.baselineVersion == v.baseline && w.projectId == v.projectId && w.organizationId == p.organizationId &&
            w.baselineVersion == v.baseline && w.version == v.packageVersion &&
            w.state in setOf(WorkPackageState.PLANNED, WorkPackageState.ACTIVE) &&
            w.description == v.display.priorScope && w.plannedEnd?.toString() == v.display.priorEnd && contract(p) == v.contract
    }

    internal fun rows(org: UUID, project: UUID) = jdbc.query("$select WHERE v.organization_id=? AND v.project_id=? ORDER BY v.prepared_at DESC,v.id LIMIT 100",
        { r, _ -> snapshot(r) }, org, project)
    internal fun one(org: UUID, id: UUID) = jdbc.query("$select WHERE v.organization_id=? AND v.id=?", { r, _ -> snapshot(r) }, org, id).singleOrNull()

    override fun supports(subjectType: String) = subjectType == PROJECT_VARIATION_SUBJECT

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val v = one(subject.organizationId, subject.subjectId)?.takeIf { it.subject == subject && it.display.state == "UNDECIDED" } ?: return false
        val p = project(v.projectId) ?: return false
        return scopeIsCurrent(v, p) && manages(v.author, p) &&
            reviewer(p.organizationId, v.author) == Triple(v.policy, v.binding, v.bindingVersion)
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor != context.requesterUserId && context.policyKey == VARIATION_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))

    private fun snapshot(r: ResultSet): VariationSnapshot {
        val id = r.vid("id")
        val display = ProjectVariationDto(id, r.getString("reference"), r.vid("work_package_id"), r.getString("package_name"),
            r.getString("private_issue"), r.getString("technical_assessment"), r.getString("schedule_assessment"), r.getString("cost_assessment"),
            r.getString("original_scope"), r.getString("approved_scope"), r.getString("original_end"), r.getString("proposed_end"),
            r.getString("currency"), r.getBigDecimal("contract_value_change").toPlainString(), r.getString("result") ?: "UNDECIDED",
            r.getObject("revises_id", UUID::class.java), r.getString("client_reference"), false)
        return VariationSnapshot(ApprovalSubjectRef(r.vid("organization_id"), PROJECT_VARIATION_SUBJECT, id, r.getLong("review_version")),
            r.vid("project_id"), VariationContract(r.vid("contract_id"), r.vid("contract_evidence_id"), display.currency),
            r.getInt("project_baseline"), r.vid("prepared_by"), r.getInt("review_policy_version"),
            r.vid("binding_id"), r.getLong("binding_version"), r.getLong("package_version"), display)
    }

    private val select = """
        SELECT v.*,w.name AS package_name,o.result,o.client_reference FROM project_contract_variation v
        JOIN work_package w ON w.id=v.work_package_id AND w.organization_id=v.organization_id AND w.project_id=v.project_id
        LEFT JOIN project_contract_variation_outcome o ON o.variation_id=v.id
    """.trimIndent()
}

@Service
class ProjectVariationService(
    private val jdbc: JdbcTemplate, private val source: ProjectVariationSource, private val planning: PlanningService,
    private val approvals: ApprovalEngineService, private val approvalStore: ApprovalPersistencePort, private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val events: ApplicationEventPublisher,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun page(actor: UUID, project: UUID): ProjectVariationsPage {
        val p = manageable(actor, project)
        val contract = source.contract(p)
        val eligible = planning.plan(actor, project).workPackages.filter {
            it.baselineVersion == p.baselineVersion && it.state in setOf(WorkPackageState.PLANNED, WorkPackageState.ACTIVE)
        }
        val canPrepare = contract != null && eligible.isNotEmpty() && p.lifecycleState in amendableProjects && source.reviewer(p.organizationId, actor) != null
        val rows = source.rows(p.organizationId, project).map { view(it, p) }
        return ProjectVariationsPage(project, canPrepare, contract?.currency,
            eligible.map { VariationWorkPackage(it.workPackageId, it.name, it.version, it.plannedEnd?.toString()) },
            if (rows.any { it.canRecordClientDecision }) source.evidence(p) else emptyList(), rows)
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): ProjectVariationDto {
        val a = approvalStore.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType == PROJECT_VARIATION_SUBJECT && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: variationHidden()
        reads.one(actor, approval)
        val v = source.one(a.organizationId, a.subjectId)?.takeIf {
            it.subject.subjectVersion == a.subjectVersion && source.isCurrent(it.subject)
        } ?: variationStale()
        return v.display.copy(state = "PENDING")
    }

    @Transactional
    fun prepare(actor: UUID, project: UUID, input: PrepareVariationRequest, correlation: String): ProjectVariationDto {
        val initial = manageable(actor, project)
        val id = variationId("project-variation:${input.operationId}")
        val issue = variationText(input.issue, 4000)
        val technical = variationText(input.technical, 4000)
        val schedule = variationText(input.schedule, 4000)
        val cost = variationText(input.cost, 4000)
        val scope = variationText(input.scope, 8000)
        val ref = variationText(input.reference, 96).uppercase(Locale.ROOT).takeIf { it.length <= 96 } ?: variationInvalid()
        val amount = variationAmount(input.valueChange) ?: variationInvalid()
        write(actor, id, input.operationId, "PROJECT_VARIATION_PREPARED", "$project|$input", correlation) {
            lock(initial)
            val p = manageable(actor, project)
            if (p.lifecycleState !in amendableProjects) variationStale()
            val contract = source.contract(p) ?: variationHidden()
            val review = source.reviewer(p.organizationId, actor) ?: variationHidden()
            val w = source.workPackage(input.workPackageId)?.takeIf {
                it.projectId == project && it.organizationId == p.organizationId && it.version == input.workPackageVersion &&
                    it.baselineVersion == p.baselineVersion && it.state in setOf(WorkPackageState.PLANNED, WorkPackageState.ACTIVE)
            } ?: variationStale()
            val proposed = input.proposedEnd ?: w.plannedEnd
            if (proposed != null && w.plannedStart?.let { proposed < it } == true) variationInvalid()
            if (scope == w.description && proposed == w.plannedEnd && amount.signum() == 0) variationInvalid()
            input.revisesId?.let { previous ->
                val prior = source.one(p.organizationId, previous)?.takeIf {
                    it.projectId == project && it.display.workPackageId == w.workPackageId && it.display.reference == ref &&
                        it.contract == contract && view(it, p).state in setOf("REFUSED", "REJECTED", "STALE")
                } ?: variationStale()
                if (prior.subject.subjectId == id) variationInvalid()
            }
            val digest = MessageDigest.getInstance("SHA-256").digest("$input|$contract|${p.baselineVersion}|$review".encodeToByteArray())
            val version = ByteBuffer.wrap(digest).long.and(Long.MAX_VALUE).coerceAtLeast(1)
            jdbc.update("""
                INSERT INTO project_contract_variation(id,organization_id,project_id,work_package_id,contract_id,contract_evidence_id,
                    revises_id,project_baseline,package_version,reference,private_issue,technical_assessment,schedule_assessment,cost_assessment,
                    original_scope,approved_scope,original_end,proposed_end,currency,contract_value_change,prepared_by,prepared_at,
                    review_version,review_policy_version,binding_id,binding_version)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), id, p.organizationId, project, w.workPackageId, contract.id, contract.proof, input.revisesId,
                p.baselineVersion, w.version, ref, issue, technical, schedule, cost, w.description, scope, w.plannedEnd, proposed,
                contract.currency, amount, actor, clock.instant().atOffset(ZoneOffset.UTC), version, review.first, review.second, review.third)
            val result = approvals.requestException(actor, variationId("project-variation-review:$id"),
                ApprovalSubjectRef(p.organizationId, PROJECT_VARIATION_SUBJECT, id, version), VARIATION_POLICY,
                "PROJECT_CONTRACT_VARIATION_REVIEW", null, correlation, allowAuthorityBypass = false)
            if (result.state != ApprovalRequestState.PENDING || result.approvalRequestId == null || result.policyVersion != review.first) variationStale()
        }
        return outcome(initial, id)
    }

    @Transactional
    fun record(actor: UUID, project: UUID, id: UUID, input: RecordVariationDecision, correlation: String): ProjectVariationDto {
        val initial = manageable(actor, project)
        val reference = variationText(input.clientReference, 180)
        if (input.result !in setOf("ISSUED", "REFUSED")) variationInvalid()
        write(actor, id, input.operationId, "PROJECT_VARIATION_CLIENT_DECISION", "$project|$id|$input", correlation) {
            lock(initial)
            val p = manageable(actor, project)
            val v = source.one(p.organizationId, id)?.takeIf { it.projectId == project && view(it, p).canRecordClientDecision } ?: variationStale()
            if (source.evidence(p).none { it.id == input.evidenceId }) variationInvalid()
            val at = clock.instant()
            jdbc.update("""
                INSERT INTO project_contract_variation_outcome(variation_id,organization_id,project_id,result,client_evidence_id,
                    client_reference,recorded_by,recorded_at) VALUES(?,?,?,?,?,?,?,?)
            """.trimIndent(), id, p.organizationId, project, input.result, input.evidenceId, reference, actor, at.atOffset(ZoneOffset.UTC))
            if (input.result == "ISSUED") {
                events.publishEvent(ProjectPlanChanged(projectId = project, organizationId = p.organizationId,
                    changeType = "CONTRACT_VARIATION_APPLIED", changedTargetType = "WORK_PACKAGE", changedTargetId = v.display.workPackageId,
                    sourceVersion = p.version + 1, actorUserId = actor, occurredAt = at, correlationId = correlation))
            }
        }
        return outcome(initial, id)
    }

    private fun outcome(initial: ProjectSnapshot, id: UUID): ProjectVariationDto =
        view(source.one(initial.organizationId, id)?.takeIf { it.projectId == initial.projectId } ?: variationHidden(),
            source.project(initial.projectId) ?: variationHidden())

    private fun view(v: VariationSnapshot, p: ProjectSnapshot): ProjectVariationDto {
        if (v.display.state != "UNDECIDED") return v.display
        val review = approvals.subjectStatus(v.subject, VARIATION_POLICY)?.state
        if (review in setOf(ApprovalRequestState.PENDING, ApprovalRequestState.APPROVED) && !source.scopeIsCurrent(v, p))
            return v.display.copy(state = "STALE")
        return v.display.copy(state = review?.name ?: "UNAVAILABLE", canRecordClientDecision = review == ApprovalRequestState.APPROVED)
    }

    private fun manageable(actor: UUID, project: UUID): ProjectSnapshot =
        source.project(project)?.takeIf { source.manages(actor, it) } ?: variationHidden()

    private fun lock(p: ProjectSnapshot) {
        jdbc.queryForObject("SELECT id FROM project WHERE id=? AND organization_id=? FOR UPDATE", UUID::class.java, p.projectId, p.organizationId)
    }

    private fun write(actor: UUID, target: UUID, op: UUID, action: String, stamp: String, correlation: String, block: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(op, actor, action, PROJECT_VARIATION_SUBJECT, target,
                IdempotencyKeyContract.fingerprint(stamp), correlation)) {
                block()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = PROJECT_VARIATION_SUBJECT,
                    targetId = target, occurredAt = clock.instant(), correlationId = correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            variationStale()
        }
    }
}

@RestController
class ProjectVariationController(private val service: ProjectVariationService) {
    @GetMapping("/v1/projects/{project}/contract-variations")
    fun page(http: HttpServletRequest, @PathVariable project: UUID) = noStore(service.page(actor(http), project))

    @GetMapping("/v1/contract-variation-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(actor(http), approval))

    @PostMapping("/v1/projects/{project}/contract-variations")
    fun prepare(http: HttpServletRequest, @PathVariable project: UUID, @RequestBody input: PrepareVariationRequest) =
        noStore(service.prepare(actor(http), project, input, context(http, input.operationId)))

    @PostMapping("/v1/projects/{project}/contract-variations/{id}/client-decision")
    fun record(http: HttpServletRequest, @PathVariable project: UUID, @PathVariable id: UUID, @RequestBody input: RecordVariationDecision) =
        noStore(service.record(actor(http), project, id, input, context(http, input.operationId)))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED", "Sign in first.", HttpStatus.UNAUTHORIZED)
    private fun context(http: HttpServletRequest, op: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey, op)
    }.correlationId
    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun variationId(value: String): UUID = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun variationText(raw: String, max: Int) = raw.trim().takeIf { it.length in 1..max } ?: variationInvalid()
private fun ResultSet.vid(name: String): UUID = getObject(name, UUID::class.java)
private fun variationInvalid(): Nothing = throw ProductApiException("VARIATION_INVALID", "Check the change assessment and client evidence.", HttpStatus.UNPROCESSABLE_ENTITY)
private fun variationHidden(): Nothing = throw ProductApiException("VARIATION_UNAVAILABLE", "Authorized project and signed contract required.", HttpStatus.NOT_FOUND)
private fun variationStale(): Nothing = throw ProductApiException("VARIATION_STALE", "Reload the project or variation review source.", HttpStatus.CONFLICT)
