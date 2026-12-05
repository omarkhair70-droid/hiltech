package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalDecisionConstraint
import com.hiltech.server.approval.ApprovalDecisionContext
import com.hiltech.server.approval.ApprovalDecisionType
import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalPolicyMode
import com.hiltech.server.approval.ApprovalPrincipalType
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

private const val SUBJECT = "FINANCE_RENEWAL_BILLING"
private const val POLICY = "FINANCE_RENEWAL_BILLING_REVIEW"
private const val AUTHORITY = "FINANCE_RENEWAL_BILLING_REVIEWER"

data class FinanceRenewalMilestoneRequest(
    val operationId: UUID, val certificateId: UUID, val evidenceId: UUID, val milestoneOn: LocalDate,
)
data class FinanceRenewalActivationRequest(val operationId: UUID)
data class FinanceRenewalMilestone(
    val id: UUID, val organizationId: UUID, val opportunityId: UUID, val certificateId: UUID,
    val certificateReference: String, val evidenceId: UUID, val milestoneOn: LocalDate,
    val amount: String, val currency: String, val contractCode: String?,
    val effectiveOn: LocalDate?, val endsOn: LocalDate?, val predecessorEndsOn: LocalDate?,
    val state: String, val canActivate: Boolean = false, val approvalId: UUID? = null,
)
data class FinanceRenewalBillingPage(
    val organizationId: UUID, val opportunityId: UUID, val state: String, val canRequest: Boolean,
    val milestones: List<FinanceRenewalMilestone>,
)

internal data class ContractBillingReviewPolicy(val version: Int,val binding: UUID,val revision: Long,val reviewer: UUID)
internal fun contractBillingReviewPolicy(
    approvals: ApprovalPersistencePort, org: UUID, maker: UUID, policyKey: String,
    authorityKey: String, now: java.time.Instant,
): ContractBillingReviewPolicy? {
    val policy = approvals.loadActivePolicy(org,policyKey,now)?.takeIf {
        it.organizationId==org && it.approvalRequired && it.mode==ApprovalPolicyMode.SINGLE && it.authorityKey==authorityKey
    } ?: return null
    val binding = approvals.resolveCurrentAuthority(org,authorityKey,now)?.takeIf {
        it.organizationId==org && it.authorityKey==authorityKey && it.principalType==ApprovalPrincipalType.USER &&
            it.principalId!=maker && approvals.isActiveOrganizationMember(org,it.principalId,now)
    } ?: return null
    return ContractBillingReviewPolicy(policy.versionNumber,binding.id,binding.version,binding.principalId)

}

internal data class RenewalProposal(
    val view: FinanceRenewalMilestone, val creator: UUID, val awardSha: String,
    val policyVersion: Int, val binding: UUID, val bindingRevision: Long, val basisCurrent: Boolean,
) {
    val subject get() = ApprovalSubjectRef(view.organizationId,SUBJECT,view.id,1)
}

@Component
class FinanceRenewalBillingSource(
    private val jdbc: JdbcTemplate, private val invoice: FinanceArInvoiceCandidateService,
    private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun award(actor: UUID, org: UUID, opportunity: UUID): String =
        invoice.billingDocumentSource(actor,org,opportunity)

    internal fun policy(org: UUID, maker: UUID): ContractBillingReviewPolicy? =
        contractBillingReviewPolicy(approvals,org,maker,POLICY,AUTHORITY,clock.instant())

    internal fun proposal(org: UUID,id: UUID): RenewalProposal? = jdbc.query("""
        SELECT p.*,c.certificate_reference,c.billable_amount,c.currency,b.contract_code,b.effective_date,b.end_date,
            b.predecessor_end,a.proposal_id IS NOT NULL AS activated,finance_renewal_proposal_current(p) AS is_current,
            c.id AS exact_certificate
        FROM finance_renewal_billing_proposal p JOIN project_progress_certificate c ON c.id=p.certificate_id
            AND c.organization_id=p.organization_id
        LEFT JOIN finance_renewal_billing_basis b ON b.organization_id=p.organization_id AND b.opportunity_id=p.opportunity_id
            AND b.contract_id=p.contract_id
        LEFT JOIN finance_renewal_billing_activation a ON a.organization_id=p.organization_id AND a.proposal_id=p.id
        WHERE p.organization_id=? AND p.id=?
    """.trimIndent(),{ r,_ ->
        val active = r.getBoolean("activated")
        RenewalProposal(FinanceRenewalMilestone(id,org,r.uuid("opportunity_id"),r.uuid("exact_certificate"),
            r.getString("certificate_reference"),r.uuid("milestone_evidence_id"),r.getObject("milestone_on",LocalDate::class.java),
            r.getBigDecimal("billable_amount").toPlainString(),r.getString("currency").trim(),r.getString("contract_code"),
            r.getObject("effective_date",LocalDate::class.java),r.getObject("end_date",LocalDate::class.java),
            r.getObject("predecessor_end",LocalDate::class.java),if(active) "ACTIVATED" else "IN_REVIEW"),
            r.uuid("prepared_by"),r.getString("award_sha256"),r.getInt("policy_version"),r.uuid("reviewer_binding_id"),
            r.getLong("reviewer_binding_version"),r.getBoolean("is_current"))
    },org,id).singleOrNull()

    internal fun current(proposal: RenewalProposal): ContractBillingReviewPolicy? {
        if(!proposal.basisCurrent || proposal.view.state=="ACTIVATED") return null
        val org=proposal.view.organizationId
        val current = policy(org,proposal.creator)?.takeIf {
            it.version==proposal.policyVersion && it.binding==proposal.binding && it.revision==proposal.bindingRevision
        } ?: return null
        return try {
            current.takeIf { award(proposal.creator,org,proposal.view.opportunityId)==proposal.awardSha }
        } catch (_: ProductApiException) { null }
    }

    override fun supports(subjectType: String) = subjectType==SUBJECT
    override fun isCurrent(subject: ApprovalSubjectRef): Boolean =
        supports(subject.subjectType) && subject.subjectVersion==1L &&
            proposal(subject.organizationId,subject.subjectId)?.let(::current)!=null

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType): Boolean =
        context.subjectType==SUBJECT && context.policyKey==POLICY && context.subjectVersion==1L &&
            proposal(context.organizationId,context.subjectId)?.takeIf { it.creator==context.requesterUserId }
                ?.let(::current)?.reviewer==actor
}

@Service
class FinanceRenewalBilling(
    private val jdbc: JdbcTemplate, private val source: FinanceRenewalBillingSource,
    private val engine: ApprovalEngineService, private val approvals: ApprovalPersistencePort,
    private val reads: ApprovalReadService, private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter, private val clock: Clock,
) {
    @Transactional(readOnly=true)
    fun page(actor: UUID,org: UUID,opportunity: UUID): FinanceRenewalBillingPage {
        source.award(actor,org,opportunity)
        val closed=jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM finance_contract_termination t JOIN commercial_project_handoff h
                ON h.organization_id=t.organization_id AND h.contract_id=t.contract_id
                WHERE h.organization_id=? AND h.opportunity_id=?)
        """.trimIndent(),Boolean::class.java,org,opportunity)==true
        if(closed) return FinanceRenewalBillingPage(org,opportunity,"TERMINATED",false,emptyList())
        val renewal = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM commercial_service_renewal WHERE opportunity_id=?)",
            Boolean::class.java,opportunity)==true
        if(!renewal) return FinanceRenewalBillingPage(org,opportunity,"NOT_RENEWAL",false,emptyList())
        val validTerm = jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM finance_renewal_billing_basis WHERE organization_id=? AND opportunity_id=?)
        """.trimIndent(),Boolean::class.java,org,opportunity)==true
        val ids=jdbc.query("""
            SELECT id FROM finance_renewal_billing_proposal WHERE organization_id=? AND opportunity_id=?
            ORDER BY prepared_at DESC,id LIMIT 30
        """.trimIndent(),{ r,_->r.uuid("id") },org,opportunity)
        val policy=source.policy(org,actor)
        val state=when {
            !validTerm -> "TERM_REVIEW_REQUIRED"
            policy==null -> "REVIEW_UNAVAILABLE"
            else -> "SIGNED_TERM"
        }
        return FinanceRenewalBillingPage(org,opportunity,state,validTerm && policy!=null,
            ids.mapNotNull { source.proposal(org,it) }.map { status(it,actor) })
    }

    @Transactional
    fun request(actor: UUID,org: UUID,opportunity: UUID,input: FinanceRenewalMilestoneRequest,correlation: String): FinanceRenewalMilestone {
        val award=source.award(actor,org,opportunity)
        val id=UUID.nameUUIDFromBytes("renewal-billing:${input.operationId}".encodeToByteArray())
        command(actor,id,input.operationId,"FINANCE_RENEWAL_BILLING_REQUESTED","$org|$opportunity|$input|$award",correlation) {
            lock(org,opportunity)
            val now=clock.instant().atOffset(ZoneOffset.UTC)
            if(input.milestoneOn>now.toLocalDate() || source.award(actor,org,opportunity)!=award) renewalStale()
            val policy=source.policy(org,actor) ?: renewalUnavailable()
            if(jdbc.update("""
                INSERT INTO finance_renewal_billing_proposal(id,operation_id,organization_id,opportunity_id,contract_id,
                    certificate_id,milestone_on,milestone_evidence_id,milestone_sha256,award_sha256,term_sha256,
                    policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                SELECT ?,?,b.organization_id,b.opportunity_id,b.contract_id,?,?,e.id,e.sha256,?,finance_renewal_term_sha256(b),?,?,?,?,?
                FROM finance_renewal_billing_basis b JOIN evidence e ON e.organization_id=b.organization_id AND e.id=?
                WHERE b.organization_id=? AND b.opportunity_id=?
                  AND NOT EXISTS(SELECT 1 FROM finance_renewal_billing_activation a WHERE a.certificate_id=?)
                  AND NOT EXISTS(SELECT 1 FROM finance_ar_invoice_candidate c WHERE c.progress_certificate_id=?)
                  AND NOT EXISTS (
                    SELECT 1 FROM finance_renewal_billing_proposal p JOIN approval_request ar ON ar.organization_id=p.organization_id
                       AND ar.subject_type='FINANCE_RENEWAL_BILLING' AND ar.subject_id=p.id AND ar.subject_version=1
                    WHERE p.organization_id=b.organization_id AND p.certificate_id=? AND ar.state IN ('PENDING','APPROVED')
                        AND p.policy_version=? AND p.reviewer_binding_id=? AND p.reviewer_binding_version=?
                        AND finance_renewal_proposal_current(p)
                  )
            """.trimIndent(),id,input.operationId,input.certificateId,input.milestoneOn,award,policy.version,policy.binding,
                policy.revision,actor,now,input.evidenceId,org,opportunity,input.certificateId,input.certificateId,
                input.certificateId,policy.version,policy.binding,policy.revision)!=1) renewalStale()
            val proposal=source.proposal(org,id)?.takeIf { it.basisCurrent } ?: renewalStale()
            val approval=engine.requestException(actor,UUID.nameUUIDFromBytes("renewal-review:$id".encodeToByteArray()),
                proposal.subject,POLICY,POLICY,null,correlation,allowAuthorityBypass=false)
            if(approval.approvalRequestId==null || approval.state!=ApprovalRequestState.PENDING ||
                approval.policyVersion!=policy.version) renewalStale()
        }
        return status(source.proposal(org,id) ?: renewalUnavailable(),actor)
    }

    @Transactional
    fun activate(actor: UUID,org: UUID,opportunity: UUID,id: UUID,request: FinanceRenewalActivationRequest,correlation: String): FinanceRenewalMilestone {
        val award=source.award(actor,org,opportunity)
        command(actor,id,request.operationId,"FINANCE_RENEWAL_BILLING_ACTIVATED","$org|$opportunity|$id",correlation) {
            lock(org,opportunity)
            val proposal=source.proposal(org,id)?.takeIf {
                it.view.opportunityId==opportunity && it.awardSha==award && it.basisCurrent
            } ?: renewalUnavailable()
            source.current(proposal)?.takeIf { it.reviewer!=actor } ?: renewalStale()
            val decision=engine.subjectStatus(proposal.subject,POLICY)?.takeIf {
                it.state==ApprovalRequestState.APPROVED
            } ?: renewalStale()
            if(jdbc.update("""
                INSERT INTO finance_renewal_billing_activation(proposal_id,organization_id,certificate_id,approval_request_id,
                    operation_id,activated_by,activated_at) VALUES (?,?,?,?,?,?,?)
            """.trimIndent(),id,org,proposal.view.certificateId,decision.approvalRequestId,request.operationId,
                actor,clock.instant().atOffset(ZoneOffset.UTC))!=1) renewalStale()
        }
        return status(source.proposal(org,id)?.takeIf { it.view.opportunityId==opportunity } ?: renewalUnavailable(),actor)
    }

    @Transactional(readOnly=true)
    fun review(actor: UUID,approval: UUID): FinanceRenewalMilestone {
        val record=approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType==SUBJECT && it.policyKey==POLICY && it.subjectVersion==1L &&
                it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: renewalUnavailable()
        reads.one(actor,approval)
        val proposal=source.proposal(record.organizationId,record.subjectId) ?: renewalUnavailable()
        if(source.current(proposal)?.reviewer!=actor) renewalStale()
        return proposal.view.copy(state="PENDING",approvalId=approval)
    }

    private fun status(proposal: RenewalProposal,actor: UUID): FinanceRenewalMilestone {
        if(proposal.view.state=="ACTIVATED") return proposal.view.copy(state=if(proposal.basisCurrent) "ACTIVATED" else "STALE")
        val decision=engine.subjectStatus(proposal.subject,POLICY)
        val policy=source.current(proposal)
        val state=if(policy==null) "STALE" else decision?.state?.name ?: "IN_REVIEW"
        return proposal.view.copy(state=state,approvalId=decision?.approvalRequestId,
            canActivate=state=="APPROVED" && policy?.reviewer!=actor)
    }

    private fun lock(org: UUID,opportunity: UUID) {
        jdbc.query("SELECT id FROM commercial_opportunity WHERE organization_id=? AND id=? FOR UPDATE",
            { r,_->r.uuid("id") },org,opportunity).singleOrNull() ?: renewalUnavailable()
    }

    private fun command(actor: UUID,id: UUID,operation: UUID,action: String,input: String,correlation: String,body: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,SUBJECT,id,IdempotencyKeyContract.fingerprint(input),correlation)) {
                body()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=SUBJECT,targetId=id,
                    occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { renewalStale() }
    }
}

@RestController
class FinanceRenewalBillingController(private val service: FinanceRenewalBilling) {
    @GetMapping("/v1/finance/organizations/{org}/awards/{opportunity}/renewal-billing")
    fun page(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID) =
        privateResponse(service.page(actor(http),org,opportunity))

    @PostMapping("/v1/finance/organizations/{org}/awards/{opportunity}/renewal-billing")
    fun request(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID,@RequestBody input: FinanceRenewalMilestoneRequest) =
        privateResponse(service.request(actor(http),org,opportunity,input,correlation(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/awards/{opportunity}/renewal-billing/{id}/activate")
    fun activate(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID,@PathVariable id: UUID,
                 @RequestBody input: FinanceRenewalActivationRequest) =
        privateResponse(service.activate(actor(http),org,opportunity,id,input,correlation(http,input.operationId)))

    @GetMapping("/v1/finance/renewal-billing-reviews/{approval}")
    fun review(http: HttpServletRequest,@PathVariable approval: UUID) = privateResponse(service.review(actor(http),approval))

    private fun correlation(http: HttpServletRequest,operation: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey,operation)
    }.correlationId

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)

    private fun <T> privateResponse(body: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)
}

private fun ResultSet.uuid(name: String) = getObject(name,UUID::class.java)
private fun renewalUnavailable(): Nothing =
    throw ProductApiException("FINANCE_RENEWAL_BILLING_UNAVAILABLE","Renewal billing is unavailable.",HttpStatus.NOT_FOUND)
private fun renewalStale(): Nothing =
    throw ProductApiException("FINANCE_RENEWAL_BILLING_STALE","Review the signed term and current certified milestone.",HttpStatus.CONFLICT)
