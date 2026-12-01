package com.hiltech.server.work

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
import com.hiltech.server.projects.ProjectAuthorizationPort
import com.hiltech.server.projects.ProjectsPersistencePort
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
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
import java.time.ZoneOffset
import java.util.UUID

const val PROJECT_PROGRESS_SUBJECT = "PROJECT_PROGRESS_CERTIFICATE"
private const val REVIEW_POLICY = "PROJECT_PROGRESS_CERTIFICATE_REVIEW"
private const val REVIEW_AUTHORITY = "PROJECT_PROGRESS_CERTIFICATE_REVIEWER"

data class ProjectProgressPrepare(
    val operationId: UUID, val basis: String, val reference: String, val valuationReference: String,
    val duePercentage: String, val deduction: String, val tax: String,
)
data class ProjectProgressOperation(val operationId: UUID)
data class ProjectProgressLine(
    val id: UUID, val code: String, val description: String, val unit: String, val rate: BigDecimal,
    val previous: BigDecimal, val current: BigDecimal, val cumulative: BigDecimal,
)
data class ProjectProgressCertificateView(
    val id: UUID, val projectId: UUID, val organizationId: UUID, val reference: String,
    val valuationReference: String, val currency: String, val gross: BigDecimal, val duePercentage: BigDecimal,
    val deduction: BigDecimal, val tax: BigDecimal, val amount: BigDecimal, val state: String,
    val lines: List<ProjectProgressLine>, val approvalRequestId: UUID? = null,
)
data class ProjectProgressPage(
    val projectId: UUID, val organizationId: UUID, val basis: String, val currency: String,
    val lines: List<ProjectProgressLine>, val certificates: List<ProjectProgressCertificateView>, val canSubmit: Boolean,
)
internal data class ProgressBasis(
    val opportunity: UUID, val quote: UUID, val currency: String, val award: BigDecimal,
    val stamp: String, val lines: List<ProjectProgressLine>,
)
internal data class ProgressReview(val version: Int, val binding: UUID, val bindingVersion: Long, val reviewer: UUID)
internal data class ProgressProposal(val view: ProjectProgressCertificateView, val subject: ApprovalSubjectRef,
    val policyVersion: Int, val binding: UUID, val bindingVersion: Long, val preparedBy: UUID, val basis: String)

internal fun progressCertificateAmounts(lines: List<ProjectProgressLine>, percent: BigDecimal, deduction: BigDecimal, tax: BigDecimal):
    Pair<BigDecimal, BigDecimal>? {
    if (percent.signum() <= 0 || percent > BigDecimal(100) || deduction.signum() < 0 || tax.signum() < 0) return null
    val gross = lines.sumOf { it.current * it.rate }.setScale(4, RoundingMode.HALF_UP)
    val due = (gross * percent).movePointLeft(2).setScale(4, RoundingMode.HALF_UP)
    val amount = due - deduction + tax
    return (gross to amount).takeIf { gross.signum() > 0 && amount.signum() > 0 && deduction <= due }
}

@Component
class ProjectProgressCertificateSource(
    private val jdbc: JdbcTemplate, private val projects: ProjectsPersistencePort, private val auth: ProjectAuthorizationPort,
    private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun canManage(actor: UUID, org: UUID, id: UUID): Boolean =
        projects.project(id, clock.instant())?.takeIf { it.organizationId == org }?.let { auth.canManageProject(actor, it) } == true

    internal fun review(org: UUID): ProgressReview? {
        val at = clock.instant()
        val policy = approvals.loadActivePolicy(org, REVIEW_POLICY, at)?.takeIf {
            it.organizationId == org && it.policyKey == REVIEW_POLICY && it.approvalRequired &&
                it.mode == ApprovalPolicyMode.SINGLE && it.authorityKey == REVIEW_AUTHORITY
        } ?: return null
        val binding = approvals.resolveCurrentAuthority(org, REVIEW_AUTHORITY, at)?.takeIf {
            it.organizationId == org && it.authorityKey == REVIEW_AUTHORITY && it.principalType.name == "USER" &&
                approvals.isActiveOrganizationMember(org, it.principalId, at)
        } ?: return null
        return ProgressReview(policy.versionNumber, binding.id, binding.version, binding.principalId)
    }

    internal fun basis(org: UUID, project: UUID): ProgressBasis? {
        val rows = jdbc.query("""
            SELECT * FROM project_progress_certificate_basis
            WHERE organization_id=? AND project_id=? ORDER BY quote_line_id
        """.trimIndent(), { r, _ ->
            val previous = r.getBigDecimal("certified_quantity")
            val measured = r.getBigDecimal("measured_quantity")
            val line = ProjectProgressLine(r.uuid("quote_line_id"), r.getString("line_code"), r.getString("description"),
                r.getString("unit"), r.getBigDecimal("unit_price"), previous, measured - previous, measured)
            val version = listOf(r.uuid("contract_id"), r.uuid("client_po_id"), r.getLong("quote_record_version"),
                line.id, line.rate, previous, measured, r.getString("source_keys")).joinToString("|")
            ProgressBasis(r.uuid("opportunity_id"), r.uuid("quote_version_id"), r.getString("currency").trim(),
                r.getBigDecimal("total_price"), version, listOf(line))
        }, org, project)
        val first = rows.firstOrNull() ?: return null
        if (rows.any { it.quote != first.quote || it.lines.single().current.signum() < 0 }) return null
        return first.copy(stamp = IdempotencyKeyContract.fingerprint(rows.joinToString("\n") { it.stamp }),
            lines = rows.flatMap { it.lines }.filter { it.current.signum() > 0 })
    }

    internal fun proposal(id: UUID, withLines: Boolean = true): ProgressProposal? {
        val draft = jdbc.query("""
            SELECT p.*,r.approval_request_id AS release_approval
            FROM project_progress_certificate p LEFT JOIN project_progress_certificate_release r ON r.certificate_id=p.id
            WHERE p.id=?
        """.trimIndent(), { r, _ ->
            val approval = r.uuidOrNull("release_approval")
            val org = r.uuid("organization_id")
            val view = ProjectProgressCertificateView(id,r.uuid("project_id"),org,r.getString("certificate_reference"),
                r.getString("valuation_reference"),r.getString("currency").trim(),r.getBigDecimal("gross_value"),r.getBigDecimal("due_percentage"),
                r.getBigDecimal("deduction"),r.getBigDecimal("tax_amount"),r.getBigDecimal("billable_amount"),
                if (approval == null) "SUBMITTED" else "CERTIFIED",emptyList(),approval)
            ProgressProposal(view,ApprovalSubjectRef(org,PROJECT_PROGRESS_SUBJECT,id,r.getLong("review_version")),
                r.getInt("policy_version"),r.uuid("reviewer_binding_id"),r.getLong("reviewer_binding_version"),
                r.uuid("prepared_by"),r.getString("measurement_stamp"))
        },id).singleOrNull() ?: return null
        if (!withLines) return draft
        val lines = jdbc.query("""
            SELECT c.quote_line_id,l.line_code,l.description,l.unit,l.unit_price,c.previous_quantity,c.current_quantity
            FROM project_progress_certificate_line c JOIN commercial_quote_line l ON l.id=c.quote_line_id
            WHERE c.certificate_id=? ORDER BY c.quote_line_id
        """.trimIndent(), { r, _ ->
            val prev = r.getBigDecimal("previous_quantity")
            val current = r.getBigDecimal("current_quantity")
            ProjectProgressLine(r.uuid("quote_line_id"),r.getString("line_code"),r.getString("description"),r.getString("unit"),
                r.getBigDecimal("unit_price"),prev,current,prev+current)
        }, id)
        return draft.copy(view=draft.view.copy(lines=lines))
    }

    internal fun current(p: ProgressProposal): Boolean {
        val org = p.view.organizationId
        val policy = review(org) ?: return false
        return policy.version == p.policyVersion && policy.binding == p.binding && policy.bindingVersion == p.bindingVersion &&
            policy.reviewer != p.preparedBy && canManage(p.preparedBy,org,p.view.projectId) &&
            basis(org,p.view.projectId)?.stamp == p.basis
    }

    override fun supports(subjectType: String) = subjectType == PROJECT_PROGRESS_SUBJECT
    override fun isCurrent(subject: ApprovalSubjectRef): Boolean =
        supports(subject.subjectType) && proposal(subject.subjectId, false)?.let {
            it.subject == subject && it.view.state != "CERTIFIED" && current(it)
        } == true

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType): Boolean =
        actor != context.requesterUserId && context.policyKey == REVIEW_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId,context.subjectType,context.subjectId,context.subjectVersion))
}

@Service
class ProjectProgressCertificateService(
    private val jdbc: JdbcTemplate, private val projects: ProjectsPersistencePort,
    private val source: ProjectProgressCertificateSource, private val approvals: ApprovalEngineService,
    private val approvalReads: ApprovalReadService, private val approvalStore: ApprovalPersistencePort,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
) {
    private fun organization(actor: UUID, project: UUID): UUID = projects.project(project,clock.instant())?.organizationId
        ?.takeIf { source.canManage(actor,it,project) } ?: hidden()

    @Transactional(readOnly=true)
    fun page(actor: UUID, project: UUID): ProjectProgressPage {
        val org = organization(actor,project)
        val basis = source.basis(org,project) ?: hidden()
        val ids = jdbc.query("""
            SELECT id FROM project_progress_certificate WHERE organization_id=? AND project_id=?
            ORDER BY prepared_at DESC,id LIMIT 25
        """.trimIndent(),{r,_->r.uuid("id")},org,project)
        val rows = ids.mapNotNull { source.proposal(it,false) }.map(::view)
        return ProjectProgressPage(project,org,basis.stamp,basis.currency,basis.lines,rows,
            source.review(org)?.reviewer?.let { it != actor } == true)
    }

    @Transactional
    fun prepare(actor: UUID, project: UUID, input: ProjectProgressPrepare, correlation: String): ProjectProgressCertificateView {
        val org = organization(actor,project)
        val ref = input.reference.trim().takeIf { it.length in 8..140 } ?: invalid()
        val valuation = input.valuationReference.trim().takeIf { it.length in 1..180 } ?: invalid()
        val percent = decimal(input.duePercentage)
        val deduction = decimal(input.deduction)
        val tax = decimal(input.tax)
        val id = UUID.nameUUIDFromBytes("progress-certificate:${input.operationId}".encodeToByteArray())
        val fingerprint = IdempotencyKeyContract.fingerprint(listOf(org,project,input.basis,ref,valuation,
            percent.stripTrailingZeros(),deduction.stripTrailingZeros(),tax.stripTrailingZeros()).joinToString("\u001f"))
        write(actor, id, input.operationId,"PROJECT_PROGRESS_CERTIFICATE_PREPARED",fingerprint,correlation) {
            lock(org,project)
            organization(actor,project)
            val policy = source.review(org)?.takeIf { it.reviewer != actor } ?: hidden()
            val basis = source.basis(org,project)?.takeIf { it.stamp == input.basis && it.lines.isNotEmpty() } ?: stale()
            val (gross,amount) = progressCertificateAmounts(basis.lines,percent,deduction,tax) ?: invalid()
            if (amount + certifiedAmount(org,project) > basis.award) invalid()
            val version = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(
                "$fingerprint|${policy.version}|${policy.binding}|${policy.bindingVersion}".encodeToByteArray())).long
                .and(Long.MAX_VALUE).coerceAtLeast(1)
            jdbc.update("""
                INSERT INTO project_progress_certificate(id,organization_id,project_id,opportunity_id,quote_id,currency,
                    certificate_reference,valuation_reference,due_percentage,deduction,tax_amount,gross_value,billable_amount,
                    measurement_stamp,review_version,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),id,org,project,basis.opportunity,basis.quote,basis.currency,ref,valuation,percent,deduction,tax,
                gross,amount,basis.stamp,version,policy.version,policy.binding,policy.bindingVersion,actor,clock.instant().atOffset(ZoneOffset.UTC))
            jdbc.batchUpdate("""
                INSERT INTO project_progress_certificate_line(certificate_id,quote_line_id,previous_quantity,current_quantity)
                VALUES (?,?,?,?)
            """.trimIndent(), basis.lines.map { arrayOf<Any>(id,it.id,it.previous,it.current) })
            val request = approvals.requestException(actor, UUID.nameUUIDFromBytes("progress-review:$id".encodeToByteArray()),
                ApprovalSubjectRef(org,PROJECT_PROGRESS_SUBJECT,id,version),REVIEW_POLICY,
                "PROJECT_PROGRESS_CERTIFICATE_REVIEW",null,correlation,allowAuthorityBypass=false)
            if (request.approvalRequestId == null || request.state != ApprovalRequestState.PENDING || request.policyVersion != policy.version) stale()
        }
        return view(source.proposal(id) ?: hidden())
    }

    @Transactional
    fun publish(actor: UUID, project: UUID, id: UUID, input: ProjectProgressOperation, correlation: String): ProjectProgressCertificateView {
        val org = organization(actor,project)
        val p = source.proposal(id,false)?.takeIf { it.view.projectId==project && it.view.organizationId==org } ?: hidden()
        write(actor,id,input.operationId,"PROJECT_PROGRESS_CERTIFICATE_PUBLISHED","${p.subject.subjectVersion}",correlation) {
            lock(org,project)
            organization(actor,project)
            if (!source.current(p)) stale()
            val approval = approvals.subjectStatus(p.subject,REVIEW_POLICY)?.takeIf { it.state==ApprovalRequestState.APPROVED } ?: stale()
            jdbc.update("""
                INSERT INTO project_progress_certificate_release(certificate_id,organization_id,project_id,normalized_reference,
                    approval_request_id,published_by,published_at)
                VALUES(?,?,?,lower(?),?,?,?)
            """.trimIndent(),id,org,project,p.view.reference,approval.approvalRequestId,actor,clock.instant().atOffset(ZoneOffset.UTC))
        }
        return view(source.proposal(id) ?: hidden())
    }

    @Transactional(readOnly=true)
    fun review(actor: UUID, approval: UUID): ProjectProgressCertificateView {
        val request = approvalStore.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType==PROJECT_PROGRESS_SUBJECT && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: hidden()
        approvalReads.one(actor,approval)
        val p = source.proposal(request.subjectId)?.takeIf {
            it.subject.organizationId == request.organizationId && it.subject.subjectVersion == request.subjectVersion && source.current(it)
        } ?: stale()
        return p.view.copy(state="PENDING",approvalRequestId=approval)
    }

    private fun view(p: ProgressProposal): ProjectProgressCertificateView {
        if (p.view.state=="CERTIFIED") return p.view
        val approval = approvals.subjectStatus(p.subject,REVIEW_POLICY)
        val state = when (approval?.state) {
            ApprovalRequestState.PENDING,ApprovalRequestState.APPROVED -> if (source.current(p)) approval.state.name else "STALE"
            else -> approval?.state?.name ?: "UNAVAILABLE"
        }
        return p.view.copy(state=state,approvalRequestId=approval?.approvalRequestId)
    }

    private fun lock(org: UUID, project: UUID) {
        if (jdbc.query("SELECT id FROM project WHERE id=? AND organization_id=? FOR UPDATE",{r,_->r.uuid("id")},project,org).singleOrNull()!=project) hidden()
    }

    private fun certifiedAmount(org: UUID, project: UUID): BigDecimal = jdbc.queryForObject("""
        SELECT COALESCE(sum(p.billable_amount),0) FROM project_progress_certificate_release r
        JOIN project_progress_certificate p ON p.id=r.certificate_id WHERE r.organization_id=? AND r.project_id=?
    """.trimIndent(),BigDecimal::class.java,org,project) ?: BigDecimal.ZERO

    private fun write(actor: UUID, id: UUID, operation: UUID, action: String, fingerprint: String, correlation: String, block: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,PROJECT_PROGRESS_SUBJECT,id,
                IdempotencyKeyContract.fingerprint("$id|$fingerprint"),correlation)) {
                block()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=PROJECT_PROGRESS_SUBJECT,
                    targetId=id,occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { stale() }
    }

    private fun decimal(value: String): BigDecimal =
        value.trim().takeIf { it.matches(Regex("[0-9]{1,15}(\\.[0-9]{1,4})?")) }?.toBigDecimal() ?: invalid()
}

@RestController
class ProjectProgressCertificateController(private val service: ProjectProgressCertificateService) {
    @GetMapping("/v1/projects/{project}/progress-certificates")
    fun page(http: HttpServletRequest,@PathVariable project: UUID) = service.page(actor(http),project)

    @GetMapping("/v1/progress-certificate-reviews/{approval}")
    fun review(http: HttpServletRequest,@PathVariable approval: UUID) = service.review(actor(http),approval)

    @PostMapping("/v1/projects/{project}/progress-certificates")
    fun prepare(http: HttpServletRequest,@PathVariable project: UUID,@RequestBody input: ProjectProgressPrepare): ProjectProgressCertificateView {
        val ctx = HiltechRequestContext.current(http)
        IdempotencyKeyContract.requireMatches(ctx.idempotencyKey,input.operationId)
        return service.prepare(actor(http),project,input,ctx.correlationId)
    }

    @PostMapping("/v1/projects/{project}/progress-certificates/{id}/publish")
    fun publish(http: HttpServletRequest,@PathVariable project: UUID,@PathVariable id: UUID,@RequestBody input: ProjectProgressOperation): ProjectProgressCertificateView {
        val ctx = HiltechRequestContext.current(http)
        IdempotencyKeyContract.requireMatches(ctx.idempotencyKey,input.operationId)
        return service.publish(actor(http),project,id,input,ctx.correlationId)
    }

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let { UUID.fromString(it) }
        ?: throw ProductApiException("UNAUTHENTICATED","Sign in first.",HttpStatus.UNAUTHORIZED)
}

private fun ResultSet.uuid(name: String): UUID = getObject(name,UUID::class.java)
private fun ResultSet.uuidOrNull(name: String): UUID? = getObject(name,UUID::class.java)
private fun hidden(): Nothing = throw ProductApiException("PROGRESS_CERTIFICATE_UNAVAILABLE","Certificate or current authority unavailable.",HttpStatus.NOT_FOUND)
private fun invalid(): Nothing = throw ProductApiException("PROGRESS_CERTIFICATE_INVALID","Check the valuation references, quantities and amounts.",HttpStatus.UNPROCESSABLE_ENTITY)
private fun stale(): Nothing = throw ProductApiException("PROGRESS_CERTIFICATE_STALE","Reload measurements and approval before continuing.",HttpStatus.CONFLICT)
