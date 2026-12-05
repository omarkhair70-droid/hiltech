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


const val SUPPLIER_COMMERCIAL_CLAIM = "FINANCE_SUPPLIER_COMMERCIAL_CLAIM"
private const val CLAIM_POLICY = "FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEW"
private const val CLAIM_REVIEWER = "FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEWER"

enum class SupplierClaimAction { RECOGNIZE, REFUND, WRITE_OFF, VOID_REFUND }

data class SupplierClaimDraft(
    val operationId: UUID, val reversalId: UUID, val action: SupplierClaimAction, val periodId: UUID,
    val accountId: UUID, val bankLineId: UUID? = null, val amount: String,
    val documentReference: String, val documentOn: LocalDate, val reason: String,
)

data class PostSupplierClaim(val operationId: UUID)
data class SupplierClaimCorrection(
    val operationId: UUID, val periodId: UUID, val documentReference: String, val documentOn: LocalDate, val reason: String,
)
data class SupplierDispatchLossDraft(
    val operationId: UUID, val responseId: UUID, val periodId: UUID, val accountId: UUID,
    val documentReference: String, val documentOn: LocalDate, val reason: String,
)
data class SupplierDispatchLossChoice(
    val responseId: UUID, val supplier: String, val supplierReference: String, val itemName: String,
    val quantity: String, val unit: String, val currency: String, val carryingAmount: String, val dispatchedOn: String,
    val earliestDocumentOn: String,
)
private data class PostedSupplierRefund(val reversalId: UUID, val receivableAccount: UUID, val bankLine: UUID, val amount: String)
data class SupplierClaimSource(
    val reversalId: UUID, val supplier: String, val creditReference: String, val currency: String,
    val available: String, val openedOn: String, val recognized: Boolean, val sourceAccount: String,
)
data class SupplierClaimAccount(val id: UUID, val code: String, val name: String, val kind: String, val currency: String?)
data class SupplierClaimBankCredit(
    val id: UUID, val accountId: UUID, val reference: String, val date: String, val currency: String, val available: String,
)
data class SupplierClaimRow(
    val id: UUID, val reversalId: UUID?, val action: String, val supplier: String, val creditReference: String,
    val currency: String, val amount: String, val debitAccount: String, val creditAccount: String,
    val bankReference: String?, val period: String, val documentReference: String, val documentOn: String, val reason: String,
    val state: String, val canPost: Boolean, val journalId: UUID?, val canCorrect: Boolean,
    val dispatchResponseId: UUID? = null, val quantity: String? = null, val unit: String? = null,
    val originalLossId: UUID? = null, val canReverseLoss: Boolean = false,
)
data class SupplierClaimPage(
    val organizationId: UUID, val canPrepare: Boolean, val sources: List<SupplierClaimSource>,
    val accounts: List<SupplierClaimAccount>, val bankCredits: List<SupplierClaimBankCredit>,
    val periods: List<SupplierCreditPeriod>, val rows: List<SupplierClaimRow>, val dispatchLosses: List<SupplierDispatchLossChoice>,
)

internal data class SupplierClaimApproval(val policyVersion: Int, val binding: UUID, val bindingVersion: Long)
internal data class SupplierClaimSubject(val ref: ApprovalSubjectRef, val author: UUID, val review: SupplierClaimApproval, val action: String)

@Component
class SupplierClaimReviewSource(
    private val jdbc: JdbcTemplate,
    private val roles: SupplierPaymentApprovalSource,
    private val approvals: ApprovalPersistencePort,
    private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun policy(org: UUID, author: UUID): SupplierClaimApproval? {
        val now = clock.instant()
        val policy = approvals.loadActivePolicy(org, CLAIM_POLICY, now)?.takeIf {
            it.organizationId == org && it.approvalRequired && it.mode == ApprovalPolicyMode.SINGLE &&
                it.authorityKey == CLAIM_REVIEWER
        } ?: return null
        val binding = approvals.resolveCurrentAuthority(org, CLAIM_REVIEWER, now)?.takeIf {
            it.organizationId == org && it.authorityKey == CLAIM_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != author && approvals.isActiveOrganizationMember(org, it.principalId, now)
        } ?: return null
        return SupplierClaimApproval(policy.versionNumber, binding.id, binding.version)
    }

    internal fun row(org: UUID, id: UUID) = jdbc.query("""
        SELECT 1::bigint,prepared_by,policy_version,reviewer_binding_id,reviewer_binding_version,action
        FROM finance_supplier_claim_proposal WHERE organization_id=? AND id=?
    """.trimIndent(), { r, _ ->
        SupplierClaimSubject(
            ApprovalSubjectRef(org, SUPPLIER_COMMERCIAL_CLAIM, id, r.getLong(1)),
            r.claimUuid(2), SupplierClaimApproval(r.getInt(3), r.claimUuid(4), r.getLong(5)),r.getString(6),
        )
    }, org, id).singleOrNull()

    override fun supports(subjectType: String) = subjectType == SUPPLIER_COMMERCIAL_CLAIM

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val row = row(subject.organizationId, subject.subjectId)?.takeIf { it.ref == subject } ?: return false
        if (!roles.authorized(row.author, subject.organizationId, "preparer") ||
            policy(subject.organizationId, row.author) != row.review
        ) return false
        val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        return jdbc.queryForObject("""
            SELECT EXISTS(
                SELECT 1 FROM finance_supplier_claim_reviewable b
                JOIN finance_gl_period f ON f.organization_id=b.organization_id AND f.id=b.period_id
                WHERE b.organization_id=? AND b.proposal_id=? AND ? BETWEEN f.date_start AND f.date_end AND b.document_on<=?
            )
        """.trimIndent(), Boolean::class.java, subject.organizationId, subject.subjectId, today, today) == true
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor != context.requesterUserId && context.policyKey == CLAIM_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))
}

@Service
class FinanceSupplierClaim(
    private val jdbc: JdbcTemplate,
    private val source: SupplierClaimReviewSource,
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
    fun page(actor: UUID, org: UUID): SupplierClaimPage {
        val preparer = roles.authorized(actor, org, "preparer")
        val operator = canPost(actor, org)
        if (!preparer && !operator) claimHidden()
        val canPrepare = preparer && source.policy(org, actor) != null
        val periods = if (canPrepare) posting.periods(org) else emptyList()
        val sources = if (periods.isEmpty()) emptyList() else jdbc.query("""
            SELECT s.reversal_id,s.supplier,s.credit_note_reference,s.currency,s.available_amount,
                (s.opened_at AT TIME ZONE 'UTC')::date,s.recognition_id IS NOT NULL,a.account_code || ' ' || a.account_name
            FROM finance_supplier_claim_source s
            JOIN finance_gl_account a ON a.organization_id=s.organization_id AND a.id=coalesce(s.receivable_account_id,s.clearing_account_id)
            WHERE s.organization_id=? AND s.available_amount>0 ORDER BY s.opened_at DESC,s.reversal_id LIMIT 100
        """.trimIndent(), { r, _ ->
            SupplierClaimSource(r.claimUuid(1),r.getString(2),r.getString(3),r.getString(4).trim(),
                r.getBigDecimal(5).toPlainString(),r.getString(6),r.getBoolean(7),r.getString(8))
        }, org)
        val dispatchLosses = if (periods.isEmpty()) emptyList() else jdbc.query("""
            SELECT c.response_id,s.display_name,c.supplier_reference,c.item_name,c.quantity,c.unit_code,c.currency,c.amount,
                (c.dispatched_at AT TIME ZONE 'UTC')::date,
                (greatest(c.refused_at,c.acquisition_posted_at) AT TIME ZONE 'UTC')::date
            FROM finance_supplier_dispatch_loss_candidate c JOIN organization s ON s.id=c.supplier_organization_id
            WHERE c.organization_id=? AND EXISTS (
                SELECT 1 FROM finance_gl_period f WHERE f.organization_id=c.organization_id AND f.state='OPEN'
                  AND (c.dispatched_at AT TIME ZONE 'UTC')::date BETWEEN f.date_start AND f.date_end
                  AND ? BETWEEN f.date_start AND f.date_end
                  AND NOT EXISTS (SELECT 1 FROM finance_gl_period_close z WHERE z.organization_id=f.organization_id AND z.period_id=f.id))
            ORDER BY c.refused_at DESC,c.response_id LIMIT 100
        """.trimIndent(), { r, _ ->
            SupplierDispatchLossChoice(r.claimUuid(1),r.getString(2),r.getString(3),r.getString(4),r.getBigDecimal(5).toPlainString(),
                r.getString(6),r.getString(7).trim(),r.getBigDecimal(8).toPlainString(),r.getString(9),r.getString(10))
        }, org,LocalDate.ofInstant(clock.instant(),ZoneOffset.UTC))
        val accounts = if (sources.isEmpty() && dispatchLosses.isEmpty()) emptyList() else jdbc.query("""
            SELECT id,account_code,account_name,account_kind,currency FROM finance_gl_account
            WHERE organization_id=? AND state='APPROVED' AND account_kind IN ('SUPPLIER_RECEIVABLE','EXPENSE')
            ORDER BY account_code,id
        """.trimIndent(), { r, _ ->
            SupplierClaimAccount(r.claimUuid(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)?.trim())
        }, org)
        val bank = if (sources.none { it.recognized }) emptyList() else jdbc.query("""
            SELECT b.id,a.id,b.external_transaction_id,b.booked_on,b.currency,b.remaining_credit
            FROM finance_supplier_payment_return_bank_source b
            JOIN finance_gl_account a ON a.organization_id=b.organization_id AND a.treasury_bank_account_id=b.account_id
                AND a.account_kind='BANK_ASSET' AND a.state='APPROVED' AND (a.currency IS NULL OR a.currency=b.currency)
            WHERE b.organization_id=? AND b.remaining_credit>0 AND EXISTS (
                SELECT 1 FROM finance_supplier_claim_source s WHERE s.organization_id=b.organization_id
                  AND s.currency=b.currency AND s.recognition_id IS NOT NULL AND s.available_amount>0
                  AND b.booked_on>=(s.opened_at AT TIME ZONE 'UTC')::date)
            ORDER BY b.booked_on DESC,b.id LIMIT 300
        """.trimIndent(), { r, _ ->
            SupplierClaimBankCredit(r.claimUuid(1),r.claimUuid(2),r.getString(3),r.getString(4),r.getString(5).trim(),r.getBigDecimal(6).toPlainString())
        }, org)
        val ids = jdbc.query("""
            SELECT id FROM finance_supplier_claim_proposal WHERE organization_id=? ORDER BY prepared_at DESC,id LIMIT 100
        """.trimIndent(), { r, _ -> r.claimUuid(1) }, org)
        return SupplierClaimPage(org,canPrepare,sources,accounts,bank,periods,ids.map { detail(actor,org,it,operator,periods.isNotEmpty()) },dispatchLosses)
    }
    @Transactional(readOnly = true)
    fun postedSource(actor: UUID, org: UUID, proposal: UUID): SupplierClaimRow {
        if (!roles.authorized(actor,org,"preparer") && !canPost(actor,org)) claimHidden()
        return detail(actor,org,proposal,false).takeIf { it.state=="POSTED" } ?: claimHidden()
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): SupplierClaimRow {
        val request = approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType == SUPPLIER_COMMERCIAL_CLAIM && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: claimHidden()
        reads.one(actor, approval)
        if (!source.isCurrent(ApprovalSubjectRef(request.organizationId, request.subjectType, request.subjectId, request.subjectVersion))) {
            claimStale()
        }
        return detail(actor, request.organizationId, request.subjectId, false)
    }


    @Transactional
    fun prepare(actor: UUID, org: UUID, input: SupplierClaimDraft, correlation: String): SupplierClaimRow {
        if (input.action == SupplierClaimAction.VOID_REFUND) claimStale()
        return prepareForReview(actor,org,input,correlation,null)
    }

    @Transactional
    fun correctRefund(actor: UUID, org: UUID, refund: UUID, input: SupplierClaimCorrection, correlation: String): SupplierClaimRow {
        if (!roles.authorized(actor, org, "preparer")) claimHidden()
        val original = jdbc.query("""
            SELECT reversal_id,credit_account_id,bank_line_id,amount FROM finance_supplier_claim_journal
            WHERE organization_id=? AND id=? AND action='REFUND'
        """.trimIndent(), { r, _ -> PostedSupplierRefund(r.claimUuid(1),r.claimUuid(2),r.claimUuid(3),r.getBigDecimal(4).toPlainString()) },
            org,refund).singleOrNull() ?: claimHidden()
        return prepareForReview(actor,org,SupplierClaimDraft(input.operationId,original.reversalId,SupplierClaimAction.VOID_REFUND,
            input.periodId,original.receivableAccount,original.bankLine,original.amount,input.documentReference,input.documentOn,input.reason),
            correlation,refund)
    }

    @Transactional
    fun prepareDispatchLoss(actor: UUID, org: UUID, input: SupplierDispatchLossDraft, correlation: String): SupplierClaimRow {
        if (!roles.authorized(actor,org,"preparer")) claimHidden()
        val reference = claimDocumentReference(input.documentReference)
        val reason = claimReason(input.reason)
        val id = claimUuid("supplier-dispatch-loss:${input.operationId}")
        write(actor,id,input.operationId,"FINANCE_SUPPLIER_DISPATCH_LOSS_REQUESTED","$org|$input",correlation) {
            val review = source.policy(org,actor) ?: claimHidden()
            val now = clock.instant().atOffset(ZoneOffset.UTC)
            val prepared = jdbc.update("""
                WITH selected AS MATERIALIZED (
                    SELECT * FROM finance_supplier_dispatch_loss_candidate WHERE organization_id=? AND response_id=?
                ), proposal AS (
                    INSERT INTO finance_supplier_claim_proposal (id,operation_id,organization_id,action,period_id,account_id,
                        amount,document_reference,document_on,reason,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                    SELECT ?,?,c.organization_id,'DISPATCH_LOSS',?,?,c.amount,?,?,?,?,?,?,?,? FROM selected c RETURNING id
                )
                INSERT INTO finance_supplier_dispatch_loss_source (organization_id,proposal_id,response_id,dispatch_movement_id,
                    source_movement_id,payable_journal_id,inventory_account_id,stock_item_id,supplier_organization_id,quantity,currency)
                SELECT c.organization_id,p.id,c.response_id,c.dispatch_movement_id,c.source_movement_id,c.payable_journal_id,
                    c.inventory_account_id,c.stock_item_id,c.supplier_organization_id,c.quantity,c.currency
                FROM selected c CROSS JOIN proposal p
            """.trimIndent(),org,input.responseId,id,input.operationId,input.periodId,input.accountId,reference,input.documentOn,reason,
                review.policyVersion,review.binding,review.bindingVersion,actor,now)
            if (prepared!=1) claimStale()
            requestApproval(actor,org,id,review,correlation)
        }
        return detail(actor,org,id,false)
    }

    @Transactional
    fun reverseDispatchLoss(actor: UUID, org: UUID, loss: UUID, input: SupplierClaimCorrection, correlation: String): SupplierClaimRow {
        if (!roles.authorized(actor,org,"preparer")) claimHidden()
        val id = claimUuid("supplier-dispatch-loss-reversal:${input.operationId}")
        val reference = claimDocumentReference(input.documentReference)
        val reason = claimReason(input.reason)
        write(actor,id,input.operationId,"FINANCE_SUPPLIER_DISPATCH_LOSS_REVERSAL_REQUESTED","$org|$loss|$input",correlation) {
            val review = source.policy(org,actor) ?: claimHidden()
            val prepared = jdbc.update("""
                INSERT INTO finance_supplier_claim_proposal(id,operation_id,organization_id,action,period_id,account_id,
                    amount,document_reference,document_on,reason,policy_version,reviewer_binding_id,
                    reviewer_binding_version,prepared_by,prepared_at,original_loss_id)
                SELECT ?,?,l.organization_id,'VOID_LOSS',?,l.inventory_account_id,l.amount,?,?,?,?,?,?,?,?,l.id
                FROM finance_supplier_dispatch_loss_reversible l WHERE l.organization_id=? AND l.id=?
            """.trimIndent(),id,input.operationId,input.periodId,reference,input.documentOn,reason,review.policyVersion,
                review.binding,review.bindingVersion,actor,clock.instant().atOffset(ZoneOffset.UTC),org,loss)
            if (prepared!=1) claimStale()
            requestApproval(actor,org,id,review,correlation)
        }
        return detail(actor,org,id,false)
    }

    private fun prepareForReview(actor: UUID, org: UUID, input: SupplierClaimDraft, correlation: String, refund: UUID?): SupplierClaimRow {
        if (!roles.authorized(actor, org, "preparer")) claimHidden()
        val reference = claimDocumentReference(input.documentReference)
        val reason = claimReason(input.reason)
        val amount = supplierInstructionAmount(input.amount) ?: claimStale()
        val id = claimUuid("supplier-commercial-claim:${input.operationId}")
        val fingerprint = "$org|$input" + refund?.let { "|$it" }.orEmpty()
        write(actor, id, input.operationId, "FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REQUESTED", fingerprint, correlation) {
            val review = source.policy(org, actor) ?: claimHidden()
            jdbc.update("""
                INSERT INTO finance_supplier_claim_proposal(id,operation_id,organization_id,reversal_id,action,period_id,
                    account_id,bank_line_id,amount,document_reference,document_on,reason,policy_version,reviewer_binding_id,
                    reviewer_binding_version,prepared_by,prepared_at,original_refund_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), id, input.operationId, org, input.reversalId, input.action.name, input.periodId, input.accountId,
                input.bankLineId, amount, reference, input.documentOn, reason, review.policyVersion, review.binding, review.bindingVersion,
                actor, clock.instant().atOffset(ZoneOffset.UTC),refund)
            requestApproval(actor,org,id,review,correlation)
        }
        return detail(actor, org, id, false)
    }

    private fun requestApproval(actor: UUID, org: UUID, id: UUID, review: SupplierClaimApproval, correlation: String) {
        val subject = ApprovalSubjectRef(org,SUPPLIER_COMMERCIAL_CLAIM,id,1)
        if (!source.isCurrent(subject)) claimStale()
        val approval = engine.requestException(actor,claimUuid("supplier-commercial-claim-review:$id"),subject,
            CLAIM_POLICY,CLAIM_POLICY,null,correlation,allowAuthorityBypass=false)
        if (approval.state!=ApprovalRequestState.PENDING || approval.approvalRequestId==null ||
            approval.policyVersion!=review.policyVersion) claimStale()
    }

    @Transactional
    fun post(actor: UUID, org: UUID, id: UUID, input: PostSupplierClaim, correlation: String): SupplierClaimRow {
        if (!canPost(actor, org)) claimHidden()
        val journalId = claimUuid("supplier-commercial-claim-journal:${input.operationId}")
        write(actor, id, input.operationId, "FINANCE_SUPPLIER_COMMERCIAL_CLAIM_POSTED", "$org|$id|$input", correlation) {
            val row = source.row(org, id) ?: claimHidden()
            val approval = engine.subjectStatus(row.ref, CLAIM_POLICY)
            if (!postable(actor, row, approval?.approvalRequestId, approval?.state)) claimStale()
            jdbc.update("""
                INSERT INTO finance_supplier_claim_posted(id,operation_id,organization_id,proposal_id,
                    approval_request_id,posted_by,posted_at,correlation_id) VALUES(?,?,?,?,?,?,?,?)
            """.trimIndent(), journalId, input.operationId, org, id, approval?.approvalRequestId, actor,
                clock.instant().atOffset(ZoneOffset.UTC), correlation)
        }
        return detail(actor, org, id, true).takeIf { it.journalId == journalId } ?: claimStale()
    }

    private fun postable(actor: UUID, row: SupplierClaimSubject, approval: UUID?, state: ApprovalRequestState?): Boolean =
        approval != null && state == ApprovalRequestState.APPROVED && row.author != actor && source.isCurrent(row.ref) &&
            jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM approval_decision WHERE approval_request_id=? AND subject_version=?
                    AND decision='APPROVE' AND actor_user_id<>?)
            """.trimIndent(), Boolean::class.java, approval, row.ref.subjectVersion, actor) == true


    private fun detail(actor: UUID, org: UUID, id: UUID, operator: Boolean, corrector: Boolean = false): SupplierClaimRow {
        val row = source.row(org, id) ?: claimHidden()
        val approval = engine.subjectStatus(row.ref, CLAIM_POLICY)
        if (row.action in setOf("DISPATCH_LOSS","VOID_LOSS")) {
            return jdbc.query("""
                SELECT s.display_name,r.document_reference,l.currency,p.amount,
                    expense.account_code || ' ' || expense.account_name,inventory.account_code || ' ' || inventory.account_name,
                    f.date_start || ' – ' || f.date_end,p.document_reference,p.document_on,p.reason,j.id,l.response_id,l.quantity,m.unit_code,
                    p.original_loss_id,EXISTS(SELECT 1 FROM finance_supplier_dispatch_loss_reversible eligible
                        WHERE eligible.organization_id=p.organization_id AND eligible.id=j.id)
                FROM finance_supplier_claim_proposal p
                LEFT JOIN finance_supplier_claim_posted original ON original.organization_id=p.organization_id AND original.id=p.original_loss_id
                JOIN finance_supplier_dispatch_loss_source l ON l.organization_id=p.organization_id AND l.proposal_id=coalesce(original.proposal_id,p.id)
                JOIN organization s ON s.id=l.supplier_organization_id
                JOIN procurement_supplier_return_response r ON r.organization_id=l.organization_id AND r.id=l.response_id
                JOIN stock_movement m ON m.organization_id=l.organization_id AND m.id=l.dispatch_movement_id
                JOIN finance_supplier_claim_proposal original_treatment ON original_treatment.organization_id=l.organization_id AND original_treatment.id=l.proposal_id
                JOIN finance_gl_account expense ON expense.organization_id=p.organization_id AND expense.id=original_treatment.account_id
                JOIN finance_gl_account inventory ON inventory.organization_id=l.organization_id AND inventory.id=l.inventory_account_id
                JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id
                LEFT JOIN finance_supplier_claim_posted j ON j.organization_id=p.organization_id AND j.proposal_id=p.id
                WHERE p.organization_id=? AND p.id=?
            """.trimIndent(), { r, _ ->
                val journal = r.getObject(11,UUID::class.java)
                val original = r.getObject(15,UUID::class.java)
                SupplierClaimRow(id,null,row.action,r.getString(1),r.getString(2),r.getString(3).trim(),
                    r.getBigDecimal(4).toPlainString(),r.getString(if(original==null)5 else 6),r.getString(if(original==null)6 else 5),
                    null,r.getString(7),r.getString(8),
                    r.getString(9),r.getString(10),if(journal==null) approval?.state?.name ?: "UNAVAILABLE" else "POSTED",
                    journal==null && operator && postable(actor,row,approval?.approvalRequestId,approval?.state),
                    journal,false,r.claimUuid(12),r.getBigDecimal(13).toPlainString(),r.getString(14),original,corrector && r.getBoolean(16))
            },org,id).singleOrNull() ?: claimHidden()
        }
        return jdbc.query("""
            SELECT p.reversal_id,p.action,s.display_name,n.credit_note_reference,r.currency,p.amount,
                debit.account_code || ' ' || debit.account_name,credit.account_code || ' ' || credit.account_name,
                bank.external_transaction_id,f.date_start || ' – ' || f.date_end,p.document_reference,p.document_on,p.reason,j.id,
                correction.original_refund_id IS NOT NULL
            FROM finance_supplier_claim_proposal p
            JOIN finance_supplier_credit_adjustment_journal r ON r.organization_id=p.organization_id AND r.id=p.reversal_id AND r.action='REVERSE'
            JOIN finance_supplier_credit_posted c ON c.organization_id=r.organization_id AND c.id=r.credit_id
            JOIN finance_supplier_credit_note_intake n ON n.organization_id=c.organization_id AND n.id=c.note_id
            JOIN organization s ON s.id=n.supplier_organization_id
            JOIN finance_gl_account debit ON debit.organization_id=p.organization_id AND debit.id=p.account_id
            JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id
            LEFT JOIN finance_supplier_claim_posted j ON j.organization_id=p.organization_id AND j.proposal_id=p.id
            LEFT JOIN finance_supplier_claim_journal recognized ON recognized.organization_id=p.organization_id
                AND recognized.reversal_id=p.reversal_id AND recognized.action='RECOGNIZE' AND p.action<>'RECOGNIZE'
            LEFT JOIN finance_supplier_claim_journal refund ON refund.organization_id=p.organization_id AND refund.id=p.original_refund_id
            LEFT JOIN finance_supplier_refund_correction_source correction ON correction.organization_id=p.organization_id AND correction.original_refund_id=j.id
            JOIN finance_gl_account credit ON credit.organization_id=p.organization_id AND credit.id=
                CASE p.action WHEN 'RECOGNIZE' THEN r.account_id WHEN 'VOID_REFUND' THEN refund.account_id ELSE recognized.account_id END
            LEFT JOIN finance_bank_statement_intake_line bank ON bank.organization_id=p.organization_id AND bank.id=p.bank_line_id
            WHERE p.organization_id=? AND p.id=?
        """.trimIndent(), { r, _ ->
            val journal = r.getObject(14, UUID::class.java)
            SupplierClaimRow(id,r.claimUuid(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5).trim(),
                r.getBigDecimal(6).toPlainString(),r.getString(7),r.getString(8),r.getString(9),r.getString(10),
                r.getString(11),r.getString(12),r.getString(13),if (journal==null) approval?.state?.name ?: "UNAVAILABLE" else "POSTED",
                journal==null && operator && postable(actor,row,approval?.approvalRequestId,approval?.state),journal,corrector && r.getBoolean(15))
        }, org, id).singleOrNull() ?: claimHidden()
    }

    private fun canPost(actor: UUID, org: UUID) = roles.authorized(actor, org, "operator") && posting.canOperate(actor, org)

    private fun write(actor: UUID, id: UUID, operation: UUID, action: String, fingerprint: String, correlation: String, change: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation, actor, action, SUPPLIER_COMMERCIAL_CLAIM, id,
                IdempotencyKeyContract.fingerprint(fingerprint), correlation)) {
                change()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = SUPPLIER_COMMERCIAL_CLAIM,
                    targetId = id, occurredAt = clock.instant(), correlationId = correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            claimStale()
        }
    }
}

@RestController
class FinanceSupplierClaimController(private val service: FinanceSupplierClaim) {
    @GetMapping("/v1/finance/organizations/{org}/supplier-commercial-claims")
    fun page(http: HttpServletRequest, @PathVariable org: UUID) = noStore(service.page(actor(http), org))

    @GetMapping("/v1/finance/organizations/{org}/supplier-commercial-claims/{proposal}")
    fun postedSource(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable proposal: UUID) =
        noStore(service.postedSource(actor(http),org,proposal))

    @GetMapping("/v1/finance/supplier-commercial-claim-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(actor(http), approval))

    @PostMapping("/v1/finance/organizations/{org}/supplier-commercial-claims")
    fun prepare(http: HttpServletRequest, @PathVariable org: UUID, @RequestBody input: SupplierClaimDraft) =
        noStore(service.prepare(actor(http), org, input, context(http, input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/supplier-commercial-claims/dispatch-losses")
    fun prepareDispatchLoss(http: HttpServletRequest, @PathVariable org: UUID, @RequestBody input: SupplierDispatchLossDraft) =
        noStore(service.prepareDispatchLoss(actor(http),org,input,context(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/supplier-commercial-claims/refunds/{id}/correct")
    fun correctRefund(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable id: UUID, @RequestBody input: SupplierClaimCorrection) =
        noStore(service.correctRefund(actor(http),org,id,input,context(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/supplier-commercial-claims/dispatch-losses/{id}/reverse")
    fun reverseDispatchLoss(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable id: UUID, @RequestBody input: SupplierClaimCorrection) =
        noStore(service.reverseDispatchLoss(actor(http),org,id,input,context(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/supplier-commercial-claims/{id}/post")
    fun post(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable id: UUID, @RequestBody input: PostSupplierClaim) =
        noStore(service.post(actor(http), org, id, input, context(http, input.operationId)))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED", "Finance identity required.", HttpStatus.UNAUTHORIZED)

    private fun context(http: HttpServletRequest, operation: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey, operation)
    }.correlationId

    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun claimUuid(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun ResultSet.claimUuid(index: Int): UUID = getObject(index, UUID::class.java)
private fun claimHidden(): Nothing =
    throw ProductApiException("SUPPLIER_COMMERCIAL_CLAIM_UNAVAILABLE", "Authorized Finance role required.", HttpStatus.NOT_FOUND)
private fun claimStale(): Nothing =
    throw ProductApiException("SUPPLIER_COMMERCIAL_CLAIM_STALE", "Check the approved amount, supporting document, bank credit and open period.", HttpStatus.CONFLICT)


private fun claimDocumentReference(text: String): String =
    text.trim().takeIf { it.length in 3..180 && it.none(Char::isISOControl) } ?: claimStale()
private fun claimReason(text: String): String =
    text.trim().takeIf { it.length in 8..500 && it.none(Char::isISOControl) } ?: claimStale()
