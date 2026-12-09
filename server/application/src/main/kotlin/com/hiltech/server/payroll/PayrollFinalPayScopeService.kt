package com.hiltech.server.payroll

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
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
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
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

const val FINAL_PAY_SCOPE_SUBJECT = "PAYROLL_FINAL_PAY_SCOPE"
private const val FINAL_PAY_SCOPE_POLICY = "PAYROLL_FINAL_PAY_SCOPE_REVIEW"
private const val FINAL_PAY_SCOPE_REVIEWER = "PAYROLL_FINAL_PAY_SCOPE_REVIEWER"

data class FinalPayScopePrepare(val operationId: UUID, val caseId: UUID, val caseVersion: Long, val documentId: UUID)
data class FinalPayScopeDocument(val id: UUID, val title: String?, val issuedOn: LocalDate)
data class FinalPayScopeCase(
    val caseId: UUID, val caseVersion: Long, val employeeId: UUID, val employeeName: String,
    val lastWorkingDate: LocalDate, val state: String, val sourcesReady: Boolean,
    val documents: List<FinalPayScopeDocument>,
)
data class FinalPayScopePage(val organizationId: UUID, val periodId: UUID, val canPrepare: Boolean, val cases: List<FinalPayScopeCase>)
data class FinalPayScopeReview(
    val scopeId: UUID, val caseId: UUID, val caseVersion: Long, val employeeName: String,
    val lastWorkingDate: LocalDate, val periodStart: LocalDate, val periodEnd: LocalDate,
    val documentTitle: String?, val documentIssuedOn: LocalDate, val documentSha256: String,
    val compensationReference: String, val financeReference: String, val statutoryReference: String,
)

internal data class FinalPayScopeBinding(val policy: Int, val id: UUID, val version: Long, val reviewer: UUID)
internal data class FinalPayScopeSubject(
    val ref: ApprovalSubjectRef, val author: UUID, val current: Boolean, val bindingId: UUID,
    val bindingVersion: Long, val policy: Int,
)

@Component
class PayrollFinalPayScopeApprovalSource(
    private val jdbc: JdbcTemplate, private val authority: Payroll9aAuthorityPort,
    private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun binding(org: UUID, author: UUID): FinalPayScopeBinding? {
        val now = clock.instant()
        val policy = approvals.loadActivePolicy(org, FINAL_PAY_SCOPE_POLICY, now)?.takeIf {
            it.organizationId == org && it.approvalRequired && it.mode == ApprovalPolicyMode.SINGLE &&
                it.authorityKey == FINAL_PAY_SCOPE_REVIEWER
        } ?: return null
        val binding = approvals.resolveCurrentAuthority(org, FINAL_PAY_SCOPE_REVIEWER, now)?.takeIf {
            it.organizationId == org && it.principalType.name == "USER" && it.principalId != author &&
                authority.canReview(it.principalId, org)
        } ?: return null
        return FinalPayScopeBinding(policy.versionNumber, binding.id, binding.version, binding.principalId)
    }

    internal fun snapshot(org: UUID, id: UUID): FinalPayScopeSubject? = jdbc.query("""
        SELECT s.subject_version,s.prepared_by,s.reviewer_binding_id,s.reviewer_binding_version,s.review_policy_version,
            payroll_final_pay_scope_matches(s) AND NOT EXISTS(SELECT 1 FROM payroll_final_pay_scope later
                WHERE later.organization_id=s.organization_id AND later.period_id=s.period_id AND later.case_id=s.case_id
                  AND later.revision>s.revision) AS current
        FROM payroll_final_pay_scope s WHERE s.organization_id=? AND s.id=?
    """.trimIndent(), { r, _ -> FinalPayScopeSubject(ApprovalSubjectRef(org, FINAL_PAY_SCOPE_SUBJECT, id, r.getLong(1)),
        r.finalPayId(2), r.getBoolean(6), r.finalPayId(3), r.getLong(4), r.getInt(5)) }, org, id).singleOrNull()

    override fun supports(subjectType: String) = subjectType == FINAL_PAY_SCOPE_SUBJECT

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val row = snapshot(subject.organizationId, subject.subjectId)?.takeIf { it.ref == subject && it.current } ?: return false
        val binding = binding(subject.organizationId, row.author) ?: return false
        return authority.canPrepare(row.author, subject.organizationId) &&
            binding.id == row.bindingId && binding.version == row.bindingVersion && binding.policy == row.policy
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType): Boolean =
        context.policyKey == FINAL_PAY_SCOPE_POLICY && actor != context.requesterUserId &&
            binding(context.organizationId, context.requesterUserId)?.reviewer == actor &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))
}

private data class FinalPayCaseSource(
    val case: UUID, val version: Long, val employee: UUID, val name: String, val lastDay: LocalDate, val latest: UUID?,
)
private data class FinalPayScopeInputs(val compensation: UUID, val finance: UUID, val policy: UUID)

@Service
class PayrollFinalPayScopeService(
    private val jdbc: JdbcTemplate, private val payroll: Payroll9aService, private val repository: PayrollSourceRepository,
    private val authority: Payroll9aAuthorityPort, private val source: PayrollFinalPayScopeApprovalSource,
    private val engine: ApprovalEngineService, private val approvals: ApprovalPersistencePort, private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun list(actor: UUID, period: UUID): FinalPayScopePage {
        val org = organization(actor, period)
        val canPrepare = authority.canPrepare(actor, org) && source.binding(org, actor) != null
        return FinalPayScopePage(org, period, canPrepare, cases(org, period).map { row ->
            val current = row.latest?.let { source.snapshot(org, it) }
            val state = if (current == null) "NOT_PREPARED" else if (!current.current) "STALE"
                else engine.subjectStatus(current.ref, FINAL_PAY_SCOPE_POLICY)?.state?.name ?: "UNAVAILABLE"
            val ready = payrollSources(org, period, row.employee) != null
            val options = if (canPrepare && ready) documents(org, period, row.case).map { FinalPayScopeDocument(it.id, it.title, it.issued) }
                else emptyList()
            FinalPayScopeCase(row.case, row.version, row.employee, row.name, row.lastDay, state, ready, options)
        })
    }

    @Transactional
    fun prepare(actor: UUID, period: UUID, input: FinalPayScopePrepare, correlation: String): FinalPayScopePage {
        val org = organization(actor, period)
        if (!authority.canPrepare(actor, org)) finalPayScopeDenied()
        val id = UUID.nameUUIDFromBytes("hiltech:final-pay-scope:${input.operationId}".encodeToByteArray())
        val action = "PAYROLL_FINAL_PAY_SCOPE_REQUESTED"
        try {
            commands.execute(IdempotentCommandSpec(input.operationId, actor, action, FINAL_PAY_SCOPE_SUBJECT, id,
                IdempotencyKeyContract.fingerprint("$org|$period|$input"), correlation)) {
                jdbc.queryForObject("SELECT id FROM payroll_period WHERE id=? AND organization_id=? FOR UPDATE", UUID::class.java, period, org)
                val c = cases(org, period, input.caseId).singleOrNull()?.takeIf { it.version == input.caseVersion } ?: finalPayScopeStale()
                val d = documents(org, period, c.case, input.documentId).singleOrNull() ?: finalPayScopeStale()
                val records = payrollSources(org, period, c.employee) ?: finalPayScopeStale()
                val reviewer = source.binding(org, actor) ?: finalPayScopeDenied()
                val latest = c.latest?.let { source.snapshot(org, it) }
                if (latest?.current == true && engine.subjectStatus(latest.ref, FINAL_PAY_SCOPE_POLICY)?.state in
                    setOf(ApprovalRequestState.PENDING, ApprovalRequestState.APPROVED)) finalPayScopeStale()
                val revision = jdbc.queryForObject("""
                    SELECT coalesce(max(revision),0)+1 FROM payroll_final_pay_scope WHERE organization_id=? AND period_id=? AND case_id=?
                """.trimIndent(), Long::class.java, org, period, c.case) ?: finalPayScopeStale()
                val version = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest("$org|$period|$input|$records|${d.digest}|$reviewer".encodeToByteArray())).long.and(Long.MAX_VALUE).coerceAtLeast(1)
                jdbc.update("""
                    INSERT INTO payroll_final_pay_scope(id,operation_id,organization_id,period_id,case_id,employee_id,case_version,last_working_date,
                        revision,document_id,document_version,evidence_id,evidence_sha256,compensation_id,finance_id,statutory_policy_id,
                        subject_version,review_policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(), id, input.operationId, org, period, c.case, c.employee, c.version, c.lastDay, revision, d.id, d.version,
                    d.evidence, d.digest, records.compensation, records.finance, records.policy, version, reviewer.policy, reviewer.id,
                    reviewer.version, actor, clock.instant().atOffset(ZoneOffset.UTC))
                val review = engine.requestException(actor, UUID.nameUUIDFromBytes("final-pay-scope-review:$id".encodeToByteArray()),
                    ApprovalSubjectRef(org, FINAL_PAY_SCOPE_SUBJECT, id, version), FINAL_PAY_SCOPE_POLICY,
                    FINAL_PAY_SCOPE_POLICY, null, correlation, allowAuthorityBypass = false)
                if (review.state != ApprovalRequestState.PENDING || review.approvalRequestId == null ||
                    review.policyVersion != reviewer.policy) finalPayScopeStale()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = FINAL_PAY_SCOPE_SUBJECT,
                    targetId = id, occurredAt = clock.instant(), correlationId = correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            finalPayScopeStale()
        }
        return list(actor, period)
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): FinalPayScopeReview {
        val a = approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType == FINAL_PAY_SCOPE_SUBJECT && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: finalPayScopeDenied()
        reads.one(actor, approval)
        if (source.binding(a.organizationId, a.requesterUserId)?.reviewer != actor ||
            !source.isCurrent(ApprovalSubjectRef(a.organizationId, a.subjectType, a.subjectId, a.subjectVersion))) finalPayScopeStale()
        return jdbc.query("""
            SELECT s.id,s.case_id,s.case_version,employee.display_name,s.last_working_date,p.start_date,p.end_date,
                d.document_label,d.issue_date,s.evidence_sha256,compensation.source_reference,finance.source_reference,statutory.statutory_policy_reference
            FROM payroll_final_pay_scope s JOIN payroll_period p ON p.id=s.period_id AND p.organization_id=s.organization_id
            JOIN payroll_employee_input_snapshot employee ON employee.organization_id=s.organization_id
                  AND employee.payroll_period_id=s.period_id AND employee.employee_id=s.employee_id
            JOIN payroll_final_pay_document d ON d.document_id=s.document_id AND d.organization_id=s.organization_id
            JOIN payroll_source_record compensation ON compensation.id=s.compensation_id AND compensation.organization_id=s.organization_id
            JOIN payroll_source_record finance ON finance.id=s.finance_id AND finance.organization_id=s.organization_id
            JOIN payroll_source_record statutory ON statutory.id=s.statutory_policy_id AND statutory.organization_id=s.organization_id
            WHERE s.organization_id=? AND s.id=?
        """.trimIndent(), { r, _ -> FinalPayScopeReview(r.finalPayId(1), r.finalPayId(2), r.getLong(3), r.getString(4), r.finalPayDate(5),
            r.finalPayDate(6), r.finalPayDate(7), r.getString(8), r.finalPayDate(9), r.getString(10).trim(), r.getString(11),
            r.getString(12), r.getString(13)) }, a.organizationId, a.subjectId).singleOrNull() ?: finalPayScopeStale()
    }

    private fun organization(actor: UUID, period: UUID) = UUID.fromString(payroll.detail(actor, period).period.organizationId)

    private fun payrollSources(org: UUID, period: UUID, employee: UUID): FinalPayScopeInputs? {
        val compensation = repository.approved(org, period, "COMPENSATION", employee) ?: return null
        val finance = repository.approved(org, period, "FINANCE", employee) ?: return null
        val policy = repository.approved(org, period, "POLICY", null) ?: return null
        return FinalPayScopeInputs(UUID.fromString(compensation.record.recordId), UUID.fromString(finance.record.recordId), UUID.fromString(policy.record.recordId))
    }

    private fun cases(org: UUID, period: UUID, narrowed: UUID? = null) = jdbc.query("""
        SELECT c.id,c.version,c.employee_id,e.display_name,c.last_working_date,s.id AS latest
        FROM payroll_period p JOIN payroll_employee_input_snapshot e ON e.organization_id=p.organization_id AND e.payroll_period_id=p.id
        JOIN offboarding_case c ON c.organization_id=e.organization_id AND c.employee_id=e.employee_id
          AND c.last_working_date<=p.cutoff_date
          AND NOT EXISTS(SELECT 1 FROM offboarding_case later WHERE later.organization_id=c.organization_id AND later.employee_id=c.employee_id
              AND (later.started_at,later.id)>(c.started_at,c.id))
        LEFT JOIN LATERAL (SELECT id FROM payroll_final_pay_scope s WHERE s.organization_id=c.organization_id
          AND s.period_id=p.id AND s.case_id=c.id ORDER BY revision DESC LIMIT 1) s ON true
        WHERE p.organization_id=? AND p.id=? AND p.state='INPUTS_SNAPSHOTTED' AND e.employee_state IN ('OFFBOARDING','FORMER')
          AND (CAST(? AS uuid) IS NULL OR c.id=?)
        ORDER BY e.display_name,c.id
    """.trimIndent(), { r, _ -> FinalPayCaseSource(r.finalPayId(1), r.getLong(2), r.finalPayId(3), r.getString(4),
        r.finalPayDate(5), r.getObject(6, UUID::class.java)) }, org, period, narrowed, narrowed)

    private data class Document(val id: UUID, val version: Long, val evidence: UUID, val digest: String, val title: String?, val issued: LocalDate)
    private fun documents(org: UUID, period: UUID, caseId: UUID, id: UUID? = null) = jdbc.query("""
        SELECT d.document_id,d.document_version,d.evidence_id,d.sha256,d.document_label,d.issue_date
        FROM offboarding_case c JOIN payroll_period p ON p.organization_id=c.organization_id AND p.id=?
        JOIN payroll_final_pay_document d ON d.organization_id=c.organization_id AND d.employee_id=c.employee_id
        WHERE c.organization_id=? AND c.id=? AND d.issue_date>=(c.started_at AT TIME ZONE 'UTC')::date
           AND (d.expiry_date IS NULL OR d.expiry_date>=p.cutoff_date) AND (CAST(? AS uuid) IS NULL OR d.document_id=?)
        ORDER BY d.issue_date DESC,d.document_id
    """.trimIndent(), { r, _ -> Document(r.finalPayId(1), r.getLong(2), r.finalPayId(3), r.getString(4).trim(), r.getString(5), r.finalPayDate(6)) },
        period, org, caseId, id, id)
}

@RestController
@ConditionalOnProperty(prefix = "hiltech.payroll", name = ["final-pay-review-enabled", "separation-source-enabled"], havingValue = "true")
class PayrollFinalPayScopeController(private val service: PayrollFinalPayScopeService) {
    @GetMapping("/v1/payroll/periods/{period}/final-pay-scopes")
    fun list(http: HttpServletRequest, @PathVariable period: UUID) = noStore(service.list(actor(http), period))

    @PostMapping("/v1/payroll/periods/{period}/final-pay-scopes")
    fun prepare(http: HttpServletRequest, @PathVariable period: UUID, @RequestBody input: FinalPayScopePrepare): ResponseEntity<FinalPayScopePage> {
        val context = HiltechRequestContext.current(http)
        IdempotencyKeyContract.requireMatches(context.idempotencyKey, input.operationId)
        return noStore(service.prepare(actor(http), period, input, context.correlationId))
    }

    @GetMapping("/v1/payroll/final-pay-scope-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(actor(http), approval))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: Payroll9aPolicy.fail("PAYROLL_AUTHENTICATION_REQUIRED", HttpStatus.UNAUTHORIZED)
    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun ResultSet.finalPayId(index: Int) = getObject(index, UUID::class.java)
private fun ResultSet.finalPayDate(index: Int) = getObject(index, LocalDate::class.java)
private fun finalPayScopeDenied(): Nothing = Payroll9aPolicy.fail("PAYROLL_FINAL_PAY_SCOPE_UNAVAILABLE", HttpStatus.NOT_FOUND)
private fun finalPayScopeStale(): Nothing = Payroll9aPolicy.fail("PAYROLL_FINAL_PAY_SCOPE_CHANGED", HttpStatus.CONFLICT)
