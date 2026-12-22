package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalDecisionConstraint
import com.hiltech.server.approval.ApprovalDecisionContext
import com.hiltech.server.approval.ApprovalDecisionType
import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalReadService
import com.hiltech.server.approval.ApprovalRequestState
import com.hiltech.server.approval.ApprovalSubjectRef
import com.hiltech.server.approval.ApprovalSubjectVersionSource
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.commercial.CommercialAccess
import com.hiltech.server.documents.FinanceArDocumentSource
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

private const val SUBJECT = "FINANCE_CONTRACT_TERMINATION"
private const val POLICY = "FINANCE_CONTRACT_TERMINATION_REVIEW"
private const val AUTHORITY = "FINANCE_CONTRACT_TERMINATION_REVIEWER"

enum class FinanceTerminationTreatment { NO_FINANCIAL_EFFECT, SETTLED_BY_INVOICE }
data class FinanceTerminationRequest(
    val operationId: UUID,val effectiveOn: LocalDate,val evidenceId: UUID,
    val treatment: FinanceTerminationTreatment,val finalInvoiceId: UUID?=null,
)
data class FinanceTerminationOperation(val operationId: UUID)
data class FinanceTerminationInvoice(val id: UUID,val number: String,val amount: String,val currency: String)
data class FinanceTerminationPacket(
    val id: UUID,val organizationId: UUID,val opportunityId: UUID,val contractId: UUID,val contractCode: String?,
    val effectiveOn: LocalDate,val treatment: FinanceTerminationTreatment,val evidenceId: UUID,
    val invoice: FinanceTerminationInvoice?,val state: String,val canRecord: Boolean=false,val approvalId: UUID?=null,
)
data class FinanceContractTerminationPage(
    val organizationId: UUID,val opportunityId: UUID,val contractCode: String,val openWork: Long,
    val unsettledDocuments: Long,val canRequest: Boolean,val terminated: Boolean,
    val settlementInvoices: List<FinanceTerminationInvoice>,val proposals: List<FinanceTerminationPacket>,
)
internal data class TerminationProposal(
    val packet: FinanceTerminationPacket,val maker: UUID,val award: String,val version: Int,
    val binding: UUID,val revision: Long,val current: Boolean,
) {
    val subject get()=ApprovalSubjectRef(packet.organizationId,SUBJECT,packet.id,1)
}

@Component
class FinanceContractTerminationSource(
    private val jdbc: JdbcTemplate, private val invoices: FinanceArInvoiceCandidateService,
    private val commercial: CommercialAccess,private val approvals: ApprovalPersistencePort,private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun award(actor: UUID,org: UUID,opportunity: UUID): String {
        commercial.require(actor,org,"SALES_AWARD")
        return invoices.billingDocumentSource(actor,org,opportunity)
    }

    internal fun documentSource(actor: UUID,opportunity: UUID): FinanceArDocumentSource? {
        val org=jdbc.query("""
            SELECT s.organization_id FROM finance_contract_termination_scope s
            WHERE s.opportunity_id=? AND finance_contract_billing_open(s.organization_id,s.contract_id)
        """.trimIndent(),{ r,_->r.terminationUuid("organization_id") },opportunity).singleOrNull() ?: return null
        return FinanceArDocumentSource(org,award(actor,org,opportunity))
    }

    internal fun policy(org: UUID,maker: UUID) =
        contractBillingReviewPolicy(approvals,org,maker,POLICY,AUTHORITY,clock.instant())

    internal fun proposal(org: UUID,id: UUID): TerminationProposal? = jdbc.query("""
        SELECT p.*,s.contract_code,i.invoice_number,i.gross_amount,i.currency,
            t.proposal_id IS NOT NULL AS recorded,finance_termination_proposal_current(p)
                AND finance_contract_retention_open_count(p.organization_id,p.contract_id)=0 AS is_current
        FROM finance_contract_termination_proposal p
        LEFT JOIN finance_contract_termination_scope s ON s.organization_id=p.organization_id AND s.contract_id=p.contract_id
        LEFT JOIN finance_ar_issued_invoice i ON i.organization_id=p.organization_id AND i.id=p.final_invoice_id
        LEFT JOIN finance_contract_termination t ON t.organization_id=p.organization_id AND t.proposal_id=p.id
        WHERE p.organization_id=? AND p.id=?
    """.trimIndent(),{ r,_ ->
        val invoice=r.getObject("final_invoice_id",UUID::class.java)?.let {
            FinanceTerminationInvoice(it,r.getString("invoice_number"),r.getBigDecimal("gross_amount").toPlainString(),
                r.getString("currency").trim())
        }
        TerminationProposal(FinanceTerminationPacket(id,org,r.terminationUuid("opportunity_id"),r.terminationUuid("contract_id"),
            r.getString("contract_code"),r.getObject("effective_on",LocalDate::class.java),
            FinanceTerminationTreatment.valueOf(r.getString("treatment")),r.terminationUuid("agreement_evidence_id"),invoice,
            if(r.getBoolean("recorded")) "RECORDED" else "IN_REVIEW"),r.terminationUuid("prepared_by"),r.getString("award_sha256"),
            r.getInt("policy_version"),r.terminationUuid("reviewer_binding_id"),r.getLong("reviewer_binding_version"),r.getBoolean("is_current"))
    },org,id).singleOrNull()

    internal fun current(record: TerminationProposal): ContractBillingReviewPolicy? {
        val packet=record.packet
        if(!record.current || packet.state=="RECORDED") return null
        val policy=policy(packet.organizationId,record.maker)?.takeIf {
            it.version==record.version && it.binding==record.binding && it.revision==record.revision
        } ?: return null
        return try {
            policy.takeIf { award(record.maker,packet.organizationId,packet.opportunityId)==record.award }
        } catch (_: ProductApiException) { null }
    }

    override fun supports(subjectType: String)=subjectType==SUBJECT
    override fun isCurrent(subject: ApprovalSubjectRef):Boolean =
        supports(subject.subjectType) && subject.subjectVersion==1L &&
            proposal(subject.organizationId,subject.subjectId)?.let(::current)!=null

    override fun canDecide(actor: UUID,context: ApprovalDecisionContext,decision: ApprovalDecisionType):Boolean =
        context.subjectType==SUBJECT && context.policyKey==POLICY && context.subjectVersion==1L &&
            proposal(context.organizationId,context.subjectId)?.takeIf { it.maker==context.requesterUserId }
                ?.let(::current)?.reviewer==actor
}

@Service
class FinanceContractTermination(
    private val jdbc: JdbcTemplate,private val source: FinanceContractTerminationSource,private val engine: ApprovalEngineService,
    private val approvals: ApprovalPersistencePort,private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor,private val audit: AuditEventWriter,private val clock: Clock,
) {
    @Transactional(readOnly=true)
    fun page(actor: UUID,org: UUID,opportunity: UUID): FinanceContractTerminationPage {
        source.award(actor,org,opportunity)
        val scope=jdbc.query("""
            SELECT s.contract_id,s.contract_code,NOT finance_contract_billing_open(s.organization_id,s.contract_id) AS ended,
                (SELECT count(*) FROM work_order w WHERE w.project_id=s.project_id
                    AND w.lifecycle_state NOT IN ('ACCEPTED','CLOSED','CANCELLED')) AS active_work,
                (SELECT count(*) FROM finance_contract_termination_invoice i WHERE i.organization_id=s.organization_id
                    AND i.signed_contract_id=s.contract_id AND NOT i.fully_settled)
                    + finance_contract_retention_open_count(s.organization_id,s.contract_id) AS unsettled
            FROM finance_contract_termination_scope s WHERE s.organization_id=? AND s.opportunity_id=?
        """.trimIndent(),{ r,_->TerminationScope(r.terminationUuid("contract_id"),r.getString("contract_code"),
            r.getBoolean("ended"),r.getLong("active_work"),r.getLong("unsettled")) },org,opportunity).singleOrNull() ?: terminationHidden()
        val rows=jdbc.query("""
            SELECT invoice_id,invoice_number,gross_amount,currency FROM finance_contract_termination_invoice
            WHERE organization_id=? AND signed_contract_id=? AND fully_settled ORDER BY invoice_number,invoice_id LIMIT 50
        """.trimIndent(),{ r,_->FinanceTerminationInvoice(r.terminationUuid("invoice_id"),r.getString("invoice_number"),
            r.getBigDecimal("gross_amount").toPlainString(),r.getString("currency").trim()) },org,scope.contract)
        val ids=jdbc.query("""
            SELECT id FROM finance_contract_termination_proposal WHERE organization_id=? AND opportunity_id=?
            ORDER BY prepared_at DESC,id LIMIT 30
        """.trimIndent(),{ r,_->r.terminationUuid("id") },org,opportunity)
        return FinanceContractTerminationPage(org,opportunity,scope.code,scope.work,scope.unsettled,
            !scope.ended && scope.work==0L && scope.unsettled==0L && source.policy(org,actor)!=null,scope.ended,rows,
            ids.mapNotNull { source.proposal(org,it) }.map { status(it,actor) })
    }

    @Transactional
    fun request(actor: UUID,org: UUID,opportunity: UUID,input: FinanceTerminationRequest,correlation: String): FinanceTerminationPacket {
        val award=source.award(actor,org,opportunity)
        val id=UUID.nameUUIDFromBytes("contract-termination:${input.operationId}".encodeToByteArray())
        command(actor,id,input.operationId,"FINANCE_CONTRACT_TERMINATION_REQUESTED","$org|$opportunity|$input|$award",correlation) {
            lock(org,opportunity)
            val now=clock.instant().atOffset(ZoneOffset.UTC)
            if(input.effectiveOn>now.toLocalDate() || source.award(actor,org,opportunity)!=award ||
                (input.treatment==FinanceTerminationTreatment.SETTLED_BY_INVOICE)!=(input.finalInvoiceId!=null)) terminationStale()
            val policy=source.policy(org,actor) ?: terminationHidden()
            if(jdbc.update("""
                INSERT INTO finance_contract_termination_proposal(id,operation_id,organization_id,opportunity_id,contract_id,
                    effective_on,agreement_evidence_id,agreement_sha256,award_sha256,scope_sha256,treatment,final_invoice_id,
                    policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                SELECT ?,?,s.organization_id,s.opportunity_id,s.contract_id,?,e.id,e.sha256,?,finance_termination_scope_sha256(s),
                    ?,?,?,?,?,?,?
                FROM finance_contract_termination_scope s JOIN evidence e ON e.organization_id=s.organization_id AND e.id=?
                WHERE s.organization_id=? AND s.opportunity_id=? AND finance_contract_billing_open(s.organization_id,s.contract_id)
                  AND NOT EXISTS (
                    SELECT 1 FROM finance_contract_termination_proposal p JOIN approval_request ar
                       ON ar.organization_id=p.organization_id AND ar.subject_id=p.id AND ar.subject_version=1
                       AND ar.subject_type='FINANCE_CONTRACT_TERMINATION'
                    WHERE p.organization_id=s.organization_id AND p.contract_id=s.contract_id AND ar.state IN ('PENDING','APPROVED')
                      AND p.policy_version=? AND p.reviewer_binding_id=? AND p.reviewer_binding_version=?
                      AND finance_termination_proposal_current(p)
                  )
            """.trimIndent(),id,input.operationId,input.effectiveOn,award,input.treatment.name,input.finalInvoiceId,
                policy.version,policy.binding,policy.revision,actor,now,input.evidenceId,org,opportunity,policy.version,
                policy.binding,policy.revision)!=1) terminationStale()
            val proposal=source.proposal(org,id)?.takeIf { it.current } ?: terminationStale()
            val approval=engine.requestException(actor,UUID.nameUUIDFromBytes("termination-review:$id".encodeToByteArray()),
                proposal.subject,POLICY,POLICY,null,correlation,allowAuthorityBypass=false)
            if(approval.approvalRequestId==null || approval.state!=ApprovalRequestState.PENDING ||
                approval.policyVersion!=policy.version) terminationStale()
        }
        return status(source.proposal(org,id) ?: terminationHidden(),actor)
    }

    @Transactional
    fun record(actor: UUID,org: UUID,opportunity: UUID,id: UUID,input: FinanceTerminationOperation,correlation: String): FinanceTerminationPacket {
        val award=source.award(actor,org,opportunity)
        command(actor,id,input.operationId,"FINANCE_CONTRACT_TERMINATION_RECORDED","$org|$opportunity|$id",correlation) {
            lock(org,opportunity)
            val proposal=source.proposal(org,id)?.takeIf { it.award==award && it.packet.opportunityId==opportunity } ?: terminationHidden()
            source.current(proposal)?.takeIf { it.reviewer!=actor } ?: terminationStale()
            val approval=engine.subjectStatus(proposal.subject,POLICY)?.takeIf { it.state==ApprovalRequestState.APPROVED } ?: terminationStale()
            jdbc.update("""
                INSERT INTO finance_contract_termination(proposal_id,organization_id,contract_id,operation_id,approval_request_id,
                    recorded_at,recorded_by) VALUES (?,?,?,?,?,?,?)
            """.trimIndent(),id,org,proposal.packet.contractId,input.operationId,approval.approvalRequestId,
                clock.instant().atOffset(ZoneOffset.UTC),actor)
        }
        return status(source.proposal(org,id)?.takeIf { it.packet.opportunityId==opportunity } ?: terminationHidden(),actor)
    }

    @Transactional(readOnly=true)
    fun review(actor: UUID,approval: UUID): FinanceTerminationPacket {
        val request=approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType==SUBJECT && it.policyKey==POLICY && it.subjectVersion==1L &&
                it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: terminationHidden()
        reads.one(actor,approval)
        val p=source.proposal(request.organizationId,request.subjectId) ?: terminationHidden()
        if(source.current(p)?.reviewer!=actor) terminationStale()
        return p.packet.copy(state="PENDING",approvalId=approval)
    }

    private fun status(p: TerminationProposal,actor: UUID): FinanceTerminationPacket {
        if(p.packet.state=="RECORDED") return p.packet
        val decision=engine.subjectStatus(p.subject,POLICY)
        val policy=source.current(p)
        val state=if(policy==null) "STALE" else decision?.state?.name ?: "IN_REVIEW"
        return p.packet.copy(state=state,canRecord=state=="APPROVED" && policy?.reviewer!=actor,approvalId=decision?.approvalRequestId)
    }

    private fun lock(org: UUID,opportunity: UUID) {
        jdbc.query("SELECT id FROM commercial_opportunity WHERE organization_id=? AND id=? FOR UPDATE",
            { r,_->r.terminationUuid("id") },org,opportunity).singleOrNull() ?: terminationHidden()
    }

    private fun command(actor: UUID,id: UUID,operation: UUID,action: String,input: String,correlation: String,body: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,SUBJECT,id,IdempotencyKeyContract.fingerprint(input),correlation)) {
                body()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=SUBJECT,targetId=id,
                    occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { terminationStale() }
    }

    private data class TerminationScope(val contract: UUID,val code: String,val ended: Boolean,val work: Long,val unsettled: Long)
}

@RestController
class FinanceContractTerminationController(private val service: FinanceContractTermination) {
    @GetMapping("/v1/finance/organizations/{org}/awards/{opportunity}/termination")
    fun page(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID) =
        privateResponse(service.page(actor(http),org,opportunity))

    @PostMapping("/v1/finance/organizations/{org}/awards/{opportunity}/termination")
    fun request(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID,@RequestBody input: FinanceTerminationRequest) =
        privateResponse(service.request(actor(http),org,opportunity,input,correlation(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/awards/{opportunity}/termination/{id}/record")
    fun record(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID,@PathVariable id: UUID,
               @RequestBody input: FinanceTerminationOperation) =
        privateResponse(service.record(actor(http),org,opportunity,id,input,correlation(http,input.operationId)))

    @GetMapping("/v1/finance/contract-termination-reviews/{approval}")
    fun review(http: HttpServletRequest,@PathVariable approval: UUID) = privateResponse(service.review(actor(http),approval))

    private fun correlation(http: HttpServletRequest,id: UUID) =
        HiltechRequestContext.current(http).also {IdempotencyKeyContract.requireMatches(it.idempotencyKey,id)}.correlationId

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun <T> privateResponse(body: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)
}

private fun ResultSet.terminationUuid(name: String)=getObject(name,UUID::class.java)
private fun terminationHidden(): Nothing =
    throw ProductApiException("FINANCE_CONTRACT_TERMINATION_UNAVAILABLE","Contract termination is unavailable.",HttpStatus.NOT_FOUND)
private fun terminationStale(): Nothing =
    throw ProductApiException("FINANCE_CONTRACT_TERMINATION_STALE","Review the signed agreement, work and settled invoices.",HttpStatus.CONFLICT)

internal fun requireOpenContractBilling(jdbc: JdbcTemplate,org: UUID,contract: UUID) {
    if(jdbc.queryForObject("SELECT finance_contract_billing_open(?,?)",Boolean::class.java,org,contract)!=true)
        throw ProductApiException("FINANCE_CONTRACT_BILLING_CLOSED","The recorded contract termination closed further billing.",HttpStatus.CONFLICT)
}

internal fun requireCurrentContractInvoice(jdbc: JdbcTemplate,org: UUID,candidate: UUID,at: java.time.OffsetDateTime) {
    val contract=jdbc.query("""
        SELECT signed_contract_id FROM finance_ar_invoice_candidate WHERE organization_id=? AND id=?
    """.trimIndent(),{ r,_->r.terminationUuid("signed_contract_id") },org,candidate).singleOrNull() ?: terminationHidden()
    requireOpenContractBilling(jdbc,org,contract)
    if(jdbc.queryForObject("""
        SELECT finance_renewal_invoice_allowed(c,?) FROM finance_ar_invoice_candidate c WHERE organization_id=? AND id=?
    """.trimIndent(),Boolean::class.java,at,org,candidate)!=true)
        throw ProductApiException("FINANCE_RENEWAL_BILLING_STALE","The approved renewal milestone changed. Verify it before issuing the invoice.",HttpStatus.CONFLICT)
}
