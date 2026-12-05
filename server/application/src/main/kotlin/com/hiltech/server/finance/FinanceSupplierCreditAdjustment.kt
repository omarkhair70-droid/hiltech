package com.hiltech.server.finance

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
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

const val SUPPLIER_CREDIT_ADJUSTMENT = "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT"
private const val ADJUSTMENT_POLICY = "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEW"
private const val ADJUSTMENT_REVIEWER = "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEWER"

enum class SupplierCreditAdjustmentAction { REVERSE, CLEAR_EXPENSE }

data class SupplierCreditAdjustmentDraft(
    val operationId: UUID,
    val creditId: UUID,
    val action: SupplierCreditAdjustmentAction,
    val periodId: UUID,
    val accountId: UUID,
    val documentReference: String,
    val documentOn: LocalDate,
    val reason: String,
)

data class PostSupplierCreditAdjustment(val operationId: UUID)

data class SupplierCreditAdjustmentSource(
    val creditId: UUID, val action: String, val supplier: String, val creditReference: String,
    val currency: String, val carrying: String, val tax: String, val openedOn: String,
    val clearingAccount: String?,
)

data class SupplierCreditAdjustmentAccount(
    val id: UUID, val code: String, val name: String, val kind: String, val currency: String?,
)

data class SupplierCreditAdjustmentRow(
    val id: UUID, val creditId: UUID, val action: String, val supplier: String, val creditReference: String,
    val currency: String, val carrying: String, val tax: String, val account: String,
    val payableOrClearingAccount: String, val taxAccount: String?,
    val period: String, val documentReference: String, val documentOn: String, val reason: String,
    val state: String, val canPost: Boolean, val journalId: UUID?,
)

data class SupplierCreditAdjustmentPage(
    val organizationId: UUID, val canPrepare: Boolean, val sources: List<SupplierCreditAdjustmentSource>,
    val accounts: List<SupplierCreditAdjustmentAccount>, val periods: List<SupplierCreditPeriod>,
    val rows: List<SupplierCreditAdjustmentRow>,
)

internal data class CreditAdjustmentApproval(val policyVersion: Int, val binding: UUID, val bindingVersion: Long)
internal data class CreditAdjustmentSubject(val ref: ApprovalSubjectRef, val author: UUID, val review: CreditAdjustmentApproval)

@Component
class SupplierCreditAdjustmentReviewSource(
    private val jdbc: JdbcTemplate,
    private val roles: SupplierPaymentApprovalSource,
    private val approvals: ApprovalPersistencePort,
    private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun policy(org: UUID, author: UUID): CreditAdjustmentApproval? {
        val now = clock.instant()
        val policy = approvals.loadActivePolicy(org, ADJUSTMENT_POLICY, now)?.takeIf {
            it.organizationId == org && it.approvalRequired && it.mode == ApprovalPolicyMode.SINGLE &&
                it.authorityKey == ADJUSTMENT_REVIEWER
        } ?: return null
        val binding = approvals.resolveCurrentAuthority(org, ADJUSTMENT_REVIEWER, now)?.takeIf {
            it.organizationId == org && it.authorityKey == ADJUSTMENT_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != author && approvals.isActiveOrganizationMember(org, it.principalId, now)
        } ?: return null
        return CreditAdjustmentApproval(policy.versionNumber, binding.id, binding.version)
    }

    internal fun row(org: UUID, id: UUID) = jdbc.query("""
        SELECT subject_version,prepared_by,policy_version,reviewer_binding_id,reviewer_binding_version
        FROM finance_supplier_credit_adjustment_proposal WHERE organization_id=? AND id=?
    """.trimIndent(), { r, _ ->
        CreditAdjustmentSubject(
            ApprovalSubjectRef(org, SUPPLIER_CREDIT_ADJUSTMENT, id, r.getLong(1)),
            r.adjustmentUuid(2), CreditAdjustmentApproval(r.getInt(3), r.adjustmentUuid(4), r.getLong(5)),
        )
    }, org, id).singleOrNull()

    override fun supports(subjectType: String) = subjectType == SUPPLIER_CREDIT_ADJUSTMENT

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val row = row(subject.organizationId, subject.subjectId)?.takeIf { it.ref == subject } ?: return false
        if (!roles.authorized(row.author, subject.organizationId, "preparer") ||
            policy(subject.organizationId, row.author) != row.review
        ) return false
        val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        return jdbc.queryForObject("""
            SELECT EXISTS(
                SELECT 1 FROM finance_supplier_credit_adjustment_basis b
                JOIN finance_gl_period f ON f.organization_id=b.organization_id AND f.id=b.period_id
                WHERE b.organization_id=? AND b.proposal_id=? AND ? BETWEEN f.date_start AND f.date_end AND b.document_on<=?
            )
        """.trimIndent(), Boolean::class.java, subject.organizationId, subject.subjectId, today, today) == true
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor != context.requesterUserId && context.policyKey == ADJUSTMENT_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))
}

@Service
class FinanceSupplierCreditAdjustment(
    private val jdbc: JdbcTemplate,
    private val source: SupplierCreditAdjustmentReviewSource,
    private val roles: SupplierPaymentApprovalSource,
    private val posting: FinanceSupplierCreditPosting,
    private val engine: ApprovalEngineService,
    private val approvals: ApprovalPersistencePort,
    private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun page(actor: UUID, org: UUID): SupplierCreditAdjustmentPage {
        val preparer = roles.authorized(actor, org, "preparer")
        val operator = canPost(actor, org)
        if (!preparer && !operator) adjustmentHidden()
        val canPrepare = preparer && source.policy(org, actor) != null
        val periods = if (canPrepare) posting.periods(org) else emptyList()
        val sources = if (periods.isEmpty()) emptyList() else jdbc.query("""
            SELECT credit_id,action,supplier,credit_reference,currency,carrying_amount,tax_amount,
                (opened_at AT TIME ZONE 'UTC')::date,clearing_account_code || ' ' || clearing_account_name
            FROM finance_supplier_credit_adjustment_source
            WHERE organization_id=? ORDER BY opened_at DESC,credit_id LIMIT 100
        """.trimIndent(), { r, _ ->
            SupplierCreditAdjustmentSource(r.adjustmentUuid(1), r.getString(2), r.getString(3), r.getString(4),
                r.getString(5).trim(), r.getBigDecimal(6).toPlainString(), r.getBigDecimal(7).toPlainString(), r.getString(8), r.getString(9))
        }, org)
        val accounts = if (sources.isEmpty()) emptyList() else jdbc.query("""
            SELECT id,account_code,account_name,account_kind,currency
            FROM finance_gl_account WHERE organization_id=? AND state='APPROVED' AND account_kind IN ('EXPENSE','OTHER_ASSET')
            ORDER BY account_code,id
        """.trimIndent(), { r, _ ->
            SupplierCreditAdjustmentAccount(r.adjustmentUuid(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5)?.trim())
        }, org)
        val ids = jdbc.query("""
            SELECT id FROM finance_supplier_credit_adjustment_proposal WHERE organization_id=? ORDER BY prepared_at DESC,id LIMIT 100
        """.trimIndent(), { r, _ -> r.adjustmentUuid(1) }, org)
        return SupplierCreditAdjustmentPage(org, canPrepare, sources, accounts, periods, ids.map { detail(actor, org, it, operator) })
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): SupplierCreditAdjustmentRow {
        val request = approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType == SUPPLIER_CREDIT_ADJUSTMENT && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: adjustmentHidden()
        reads.one(actor, approval)
        if (!source.isCurrent(ApprovalSubjectRef(request.organizationId, request.subjectType, request.subjectId, request.subjectVersion))) {
            adjustmentStale()
        }
        return detail(actor, request.organizationId, request.subjectId, false)
    }

    @Transactional
    fun prepare(actor: UUID, org: UUID, input: SupplierCreditAdjustmentDraft, correlation: String): SupplierCreditAdjustmentRow {
        if (!roles.authorized(actor, org, "preparer")) adjustmentHidden()
        val reference = input.documentReference.trim().takeIf { it.length in 3..180 && it.none(Char::isISOControl) } ?: adjustmentStale()
        val reason = input.reason.trim().takeIf { it.length in 8..500 && it.none(Char::isISOControl) } ?: adjustmentStale()
        val id = adjustmentUuid("supplier-credit-adjustment:${input.operationId}")
        write(actor, id, input.operationId, "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REQUESTED", "$org|$input", correlation) {
            val review = source.policy(org, actor) ?: adjustmentHidden()
            val subject = ApprovalSubjectRef(org, SUPPLIER_CREDIT_ADJUSTMENT, id, 1)
            jdbc.update("""
                INSERT INTO finance_supplier_credit_adjustment_proposal(id,operation_id,organization_id,credit_id,action,period_id,
                    account_id,document_reference,document_on,reason,subject_version,policy_version,reviewer_binding_id,
                    reviewer_binding_version,prepared_by,prepared_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), id, input.operationId, org, input.creditId, input.action.name, input.periodId, input.accountId,
                reference, input.documentOn, reason, subject.subjectVersion, review.policyVersion, review.binding, review.bindingVersion,
                actor, clock.instant().atOffset(ZoneOffset.UTC))
            if (!source.isCurrent(subject)) adjustmentStale()
            val approval = engine.requestException(actor, adjustmentUuid("supplier-credit-adjustment-review:$id"), subject,
                ADJUSTMENT_POLICY, ADJUSTMENT_POLICY, null, correlation, allowAuthorityBypass = false)
            if (approval.state != ApprovalRequestState.PENDING || approval.approvalRequestId == null ||
                approval.policyVersion != review.policyVersion
            ) adjustmentStale()
        }
        return detail(actor, org, id, false)
    }

    @Transactional
    fun post(actor: UUID, org: UUID, id: UUID, input: PostSupplierCreditAdjustment, correlation: String): SupplierCreditAdjustmentRow {
        if (!canPost(actor, org)) adjustmentHidden()
        val journalId = adjustmentUuid("supplier-credit-adjustment-journal:${input.operationId}")
        write(actor, id, input.operationId, "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_POSTED", "$org|$id|$input", correlation) {
            val row = source.row(org, id) ?: adjustmentHidden()
            val approval = engine.subjectStatus(row.ref, ADJUSTMENT_POLICY)
            if (!postable(actor, row, approval?.approvalRequestId, approval?.state)) adjustmentStale()
            val inserted = jdbc.update("""
                INSERT INTO finance_supplier_credit_adjustment_posted(id,operation_id,organization_id,proposal_id,credit_id,
                    action,period_id,approval_request_id,posted_by,posted_at,correlation_id)
                SELECT ?,?,organization_id,id,credit_id,action,period_id,?,?,?,?
                FROM finance_supplier_credit_adjustment_proposal WHERE organization_id=? AND id=?
            """.trimIndent(), journalId, input.operationId, approval?.approvalRequestId, actor,
                clock.instant().atOffset(ZoneOffset.UTC), correlation, org, id)
            if (inserted != 1) adjustmentStale()
        }
        return detail(actor, org, id, true).takeIf { it.journalId == journalId } ?: adjustmentStale()
    }

    private fun postable(actor: UUID, row: CreditAdjustmentSubject, approval: UUID?, state: ApprovalRequestState?): Boolean =
        approval != null && state == ApprovalRequestState.APPROVED && row.author != actor && source.isCurrent(row.ref) &&
            jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM approval_decision WHERE approval_request_id=? AND subject_version=?
                    AND decision='APPROVE' AND actor_user_id<>?)
            """.trimIndent(), Boolean::class.java, approval, row.ref.subjectVersion, actor) == true

    private fun detail(actor: UUID, org: UUID, id: UUID, operator: Boolean): SupplierCreditAdjustmentRow {
        val row = source.row(org, id) ?: adjustmentHidden()
        val approval = engine.subjectStatus(row.ref, ADJUSTMENT_POLICY)
        return jdbc.query("""
            SELECT c.id,p.action,s.display_name,n.credit_note_reference,c.currency,c.carrying_amount,c.tax_amount,
                a.account_code || ' ' || a.account_name,
                CASE WHEN p.action='REVERSE' THEN ap.account_code || ' ' || ap.account_name
                  ELSE clearing.account_code || ' ' || clearing.account_name END,
                tax.account_code || ' ' || tax.account_name,
                f.date_start || ' – ' || f.date_end,p.document_reference,p.document_on,p.reason,j.id
            FROM finance_supplier_credit_adjustment_proposal p
            JOIN finance_supplier_credit_posted c ON c.organization_id=p.organization_id AND c.id=p.credit_id
            JOIN finance_supplier_credit_note_intake n ON n.organization_id=c.organization_id AND n.id=c.note_id
            JOIN organization s ON s.id=n.supplier_organization_id
            JOIN finance_gl_account a ON a.organization_id=p.organization_id AND a.id=p.account_id
            JOIN finance_gl_account ap ON ap.organization_id=c.organization_id AND ap.id=c.payable_account_id
            JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id
            LEFT JOIN finance_gl_account tax ON tax.organization_id=c.organization_id AND tax.id=c.tax_account_id
            LEFT JOIN finance_supplier_credit_adjustment_posted j ON j.organization_id=p.organization_id AND j.proposal_id=p.id
            LEFT JOIN finance_supplier_credit_adjustment_posted reversal ON reversal.organization_id=p.organization_id
                AND reversal.credit_id=p.credit_id AND reversal.action='REVERSE' AND p.action='CLEAR_EXPENSE'
            LEFT JOIN finance_supplier_credit_adjustment_proposal rp ON rp.organization_id=reversal.organization_id AND rp.id=reversal.proposal_id
            LEFT JOIN finance_gl_account clearing ON clearing.organization_id=rp.organization_id AND clearing.id=rp.account_id
            WHERE p.organization_id=? AND p.id=?
        """.trimIndent(), { r, _ ->
            val journal = r.getObject(15, UUID::class.java)
            SupplierCreditAdjustmentRow(id, r.adjustmentUuid(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5).trim(),
                r.getBigDecimal(6).toPlainString(), r.getBigDecimal(7).toPlainString(), r.getString(8), r.getString(9), r.getString(10),
                r.getString(11), r.getString(12), r.getString(13), r.getString(14),
                if (journal == null) approval?.state?.name ?: "UNAVAILABLE" else "POSTED",
                journal == null && operator && postable(actor, row, approval?.approvalRequestId, approval?.state), journal)
        }, org, id).singleOrNull() ?: adjustmentHidden()
    }

    private fun canPost(actor: UUID, org: UUID) = roles.authorized(actor, org, "operator") && posting.canOperate(actor, org)

    private fun write(actor: UUID, id: UUID, operation: UUID, action: String, fingerprint: String, correlation: String, change: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation, actor, action, SUPPLIER_CREDIT_ADJUSTMENT, id,
                IdempotencyKeyContract.fingerprint(fingerprint), correlation)) {
                change()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = SUPPLIER_CREDIT_ADJUSTMENT,
                    targetId = id, occurredAt = clock.instant(), correlationId = correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            adjustmentStale()
        }
    }
}

@RestController
class FinanceSupplierCreditAdjustmentController(private val service: FinanceSupplierCreditAdjustment) {
    @GetMapping("/v1/finance/organizations/{org}/supplier-credit-adjustments")
    fun page(http: HttpServletRequest, @PathVariable org: UUID) = noStore(service.page(actor(http), org))

    @GetMapping("/v1/finance/supplier-credit-adjustment-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(actor(http), approval))

    @PostMapping("/v1/finance/organizations/{org}/supplier-credit-adjustments")
    fun prepare(http: HttpServletRequest, @PathVariable org: UUID, @RequestBody input: SupplierCreditAdjustmentDraft) =
        noStore(service.prepare(actor(http), org, input, context(http, input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/supplier-credit-adjustments/{id}/post")
    fun post(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable id: UUID, @RequestBody input: PostSupplierCreditAdjustment) =
        noStore(service.post(actor(http), org, id, input, context(http, input.operationId)))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED", "Finance identity required.", HttpStatus.UNAUTHORIZED)

    private fun context(http: HttpServletRequest, operation: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey, operation)
    }.correlationId

    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun adjustmentUuid(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun ResultSet.adjustmentUuid(index: Int): UUID = getObject(index, UUID::class.java)
private fun adjustmentHidden(): Nothing =
    throw ProductApiException("SUPPLIER_CREDIT_ADJUSTMENT_UNAVAILABLE", "Authorized Finance role required.", HttpStatus.NOT_FOUND)
private fun adjustmentStale(): Nothing =
    throw ProductApiException("SUPPLIER_CREDIT_ADJUSTMENT_STALE", "Review the exact supplier document, open period, accounts and approval.", HttpStatus.CONFLICT)
