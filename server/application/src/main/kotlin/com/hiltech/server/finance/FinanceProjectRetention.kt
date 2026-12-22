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
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

private const val SUBJECT = "FINANCE_PROJECT_RETENTION"
private const val POLICY = "FINANCE_PROJECT_RETENTION_REVIEW"
private const val AUTHORITY = "FINANCE_PROJECT_RETENTION_REVIEWER"

data class RetentionRequest(val operationId: UUID,val certificateId: UUID,val evidenceId: UUID,
    val heldAmount: String,val amount: String,val releaseOn: LocalDate,val reference: String)
data class RetentionOperation(val operationId: UUID)
data class RetentionCertificate(val id: UUID,val reference: String,val deduction: String,val heldAmount: String?,
    val releasedAmount: String,val currency: String)
data class RetentionPacket(val id: UUID,val organizationId: UUID,val opportunityId: UUID,val certificateId: UUID,
    val certificateReference: String,val evidenceId: UUID,val heldAmount: String,val amount: String,val currency: String,
    val releaseOn: LocalDate,val reference: String,val state: String,val canRelease: Boolean=false,
    val candidateId: UUID?=null,val approvalId: UUID?=null)
data class RetentionPage(val organizationId: UUID,val opportunityId: UUID,val canRequest: Boolean,
    val sources: List<RetentionCertificate>,val proposals: List<RetentionPacket>)
internal data class RetentionProposal(val view: RetentionPacket,val maker: UUID,val award: String,val version: Int,
    val binding: UUID,val revision: Long,val current: Boolean) {
    val subject get()=ApprovalSubjectRef(view.organizationId,SUBJECT,view.id,1)
}

@Component
class FinanceProjectRetentionSource(
    private val jdbc: JdbcTemplate,private val candidates: FinanceArInvoiceCandidateService,
    private val approvals: ApprovalPersistencePort,private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun policy(org: UUID,maker: UUID)=contractBillingReviewPolicy(approvals,org,maker,POLICY,AUTHORITY,clock.instant())
    internal fun award(actor: UUID,org: UUID,opportunity: UUID)=candidates.billingDocumentSource(actor,org,opportunity)

    internal fun proposal(org: UUID,id: UUID):RetentionProposal? = jdbc.query("""
        SELECT p.*,c.certificate_reference,c.currency,i.id AS candidate_id,r.proposal_id IS NOT NULL AS released,
            finance_retention_proposal_current(p) AS is_current
        FROM finance_project_retention_proposal p JOIN project_progress_certificate c ON c.organization_id=p.organization_id
            AND c.id=p.certificate_id
        LEFT JOIN finance_project_retention_release r ON r.organization_id=p.organization_id AND r.proposal_id=p.id
        LEFT JOIN finance_ar_invoice_candidate i ON i.organization_id=p.organization_id AND i.retention_release_id=p.id
        WHERE p.organization_id=? AND p.id=?
    """.trimIndent(),{ r,_ ->
        RetentionProposal(RetentionPacket(id,org,r.retentionUuid("opportunity_id"),r.retentionUuid("certificate_id"),
            r.getString("certificate_reference"),r.retentionUuid("evidence_id"),r.getBigDecimal("held_amount").toPlainString(),
            r.getBigDecimal("amount").toPlainString(),r.getString("currency").trim(),r.getObject("release_on",LocalDate::class.java),
            r.getString("release_reference"),if(r.getBoolean("released")) "RELEASED" else "IN_REVIEW",
            candidateId=r.getObject("candidate_id",UUID::class.java)),r.retentionUuid("prepared_by"),r.getString("award_sha256"),
            r.getInt("policy_version"),r.retentionUuid("reviewer_binding_id"),r.getLong("reviewer_binding_version"),r.getBoolean("is_current"))
    },org,id).singleOrNull()

    internal fun current(p: RetentionProposal):ContractBillingReviewPolicy? {
        val row=p.view
        if(!p.current || row.state=="RELEASED") return null
        val policy=policy(row.organizationId,p.maker)?.takeIf {
            it.version==p.version && it.binding==p.binding && it.revision==p.revision
        } ?: return null
        return try {policy.takeIf {award(p.maker,row.organizationId,row.opportunityId)==p.award}}
        catch(_:ProductApiException) {null}
    }

    override fun supports(subjectType: String)=subjectType==SUBJECT
    override fun isCurrent(subject: ApprovalSubjectRef):Boolean =
        supports(subject.subjectType) && subject.subjectVersion==1L &&
            proposal(subject.organizationId,subject.subjectId)?.let(::current)!=null
    override fun canDecide(actor: UUID,context: ApprovalDecisionContext,decision: ApprovalDecisionType):Boolean =
        context.subjectType==SUBJECT && context.policyKey==POLICY && context.subjectVersion==1L &&
            proposal(context.organizationId,context.subjectId)?.takeIf {it.maker==context.requesterUserId}?.let(::current)?.reviewer==actor

}

@Service
class FinanceProjectRetention(
    private val jdbc: JdbcTemplate,private val source: FinanceProjectRetentionSource,
    private val approvals: ApprovalPersistencePort,private val engine: ApprovalEngineService,
    private val reads: ApprovalReadService,private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,private val clock: Clock,
) {
    @Transactional(readOnly=true)
    fun page(actor: UUID,org: UUID,opportunity: UUID):RetentionPage {
        source.award(actor,org,opportunity)
        val rows=jdbc.query("""
            SELECT certificate_id,certificate_reference,deduction,held_amount,released_amount,currency
            FROM finance_project_retention_source WHERE organization_id=? AND opportunity_id=?
                AND finance_contract_billing_open(organization_id,contract_id)
            ORDER BY certificate_reference,certificate_id LIMIT 50
        """.trimIndent(),{ r,_->RetentionCertificate(r.retentionUuid("certificate_id"),r.getString("certificate_reference"),
            r.getBigDecimal("deduction").toPlainString(),r.getBigDecimal("held_amount")?.toPlainString(),
            r.getBigDecimal("released_amount").toPlainString(),r.getString("currency").trim()) },org,opportunity)
        val ids=jdbc.query("""
            SELECT id FROM finance_project_retention_proposal WHERE organization_id=? AND opportunity_id=?
            ORDER BY prepared_at DESC,id LIMIT 30
        """.trimIndent(),{ r,_->r.retentionUuid("id") },org,opportunity)
        return RetentionPage(org,opportunity,rows.isNotEmpty() && source.policy(org,actor)!=null,rows,
            ids.mapNotNull { source.proposal(org,it) }.map { status(it,actor) })
    }

    @Transactional
    fun request(actor: UUID,org: UUID,opportunity: UUID,input: RetentionRequest,correlation: String):RetentionPacket {
        val award=source.award(actor,org,opportunity)
        val held=amount(input.heldAmount)
        val amount=amount(input.amount)
        val reference=input.reference.trim().takeIf { it.length in 8..140 } ?: retentionStale()
        if(amount>held) retentionStale()
        val id=UUID.nameUUIDFromBytes("project-retention:${input.operationId}".encodeToByteArray())
        command(actor,id,input.operationId,"FINANCE_PROJECT_RETENTION_REQUESTED","$org|$opportunity|$input|$award",correlation) {
            lock(org,opportunity)
            val now=clock.instant().atOffset(ZoneOffset.UTC)
            if(input.releaseOn>now.toLocalDate() || source.award(actor,org,opportunity)!=award) retentionStale()
            val policy=source.policy(org,actor) ?: retentionHidden()
            if(jdbc.update("""
                INSERT INTO finance_project_retention_proposal(id,operation_id,organization_id,opportunity_id,contract_id,
                    certificate_id,evidence_id,evidence_sha256,award_sha256,held_amount,amount,release_on,release_reference,
                    original_journal_id,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                SELECT ?,?,s.organization_id,s.opportunity_id,s.contract_id,s.certificate_id,e.id,e.sha256,?,?,?,?,?,
                    s.journal_id,?,?,?,?,?
                FROM finance_project_retention_source s JOIN evidence e ON e.organization_id=s.organization_id AND e.id=?
                WHERE s.organization_id=? AND s.opportunity_id=? AND s.certificate_id=?
                  AND NOT EXISTS (
                    SELECT 1 FROM finance_project_retention_proposal p JOIN approval_request a ON a.organization_id=p.organization_id
                        AND a.subject_type='FINANCE_PROJECT_RETENTION' AND a.subject_id=p.id AND a.subject_version=1
                    WHERE p.organization_id=s.organization_id AND p.certificate_id=s.certificate_id
                      AND a.state IN ('PENDING','APPROVED') AND p.policy_version=? AND p.reviewer_binding_id=?
                      AND p.reviewer_binding_version=? AND finance_retention_proposal_current(p)
                  )
            """.trimIndent(),id,input.operationId,award,held,amount,input.releaseOn,reference,policy.version,policy.binding,
                policy.revision,actor,now,input.evidenceId,org,opportunity,input.certificateId,policy.version,policy.binding,policy.revision)!=1) retentionStale()
            val p=source.proposal(org,id)?.takeIf { it.current } ?: retentionStale()
            val approval=engine.requestException(actor,UUID.nameUUIDFromBytes("retention-review:$id".encodeToByteArray()),
                p.subject,POLICY,POLICY,null,correlation,allowAuthorityBypass=false)
            if(approval.approvalRequestId==null || approval.state!=ApprovalRequestState.PENDING ||
                approval.policyVersion!=policy.version) retentionStale()
        }
        return status(source.proposal(org,id) ?: retentionHidden(),actor)
    }

    @Transactional
    fun release(actor: UUID,org: UUID,opportunity: UUID,id: UUID,input: RetentionOperation,correlation: String):RetentionPacket {
        val award=source.award(actor,org,opportunity)
        command(actor,id,input.operationId,"FINANCE_PROJECT_RETENTION_RELEASED","$org|$opportunity|$id",correlation) {
            lock(org,opportunity)
            val p=source.proposal(org,id)?.takeIf { it.view.opportunityId==opportunity && it.award==award } ?: retentionHidden()
            source.current(p)?.takeIf { it.reviewer!=actor } ?: retentionStale()
            val approval=engine.subjectStatus(p.subject,POLICY)?.takeIf { it.state==ApprovalRequestState.APPROVED } ?: retentionStale()
            jdbc.update("""
                INSERT INTO finance_project_retention_release(proposal_id,organization_id,certificate_id,operation_id,
                    approval_request_id,released_at,released_by) VALUES (?,?,?,?,?,?,?)
            """.trimIndent(),id,org,p.view.certificateId,input.operationId,approval.approvalRequestId,
                clock.instant().atOffset(ZoneOffset.UTC),actor)
        }
        return status(source.proposal(org,id)?.takeIf { it.view.opportunityId==opportunity } ?: retentionHidden(),actor)
    }

    @Transactional(readOnly=true)
    fun review(actor: UUID,approval: UUID):RetentionPacket {
        val request=approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType==SUBJECT && it.policyKey==POLICY && it.subjectVersion==1L &&
                it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: retentionHidden()
        reads.one(actor,approval)
        val p=source.proposal(request.organizationId,request.subjectId) ?: retentionHidden()
        if(source.current(p)?.reviewer!=actor) retentionStale()
        return p.view.copy(state="PENDING",approvalId=approval)
    }

    private fun status(p: RetentionProposal,actor: UUID):RetentionPacket {
        if(p.view.state=="RELEASED") return p.view
        val policy=source.current(p)
        val approval=engine.subjectStatus(p.subject,POLICY)
        val state=if(policy==null) "STALE" else approval?.state?.name ?: "IN_REVIEW"
        return p.view.copy(state=state,approvalId=approval?.approvalRequestId,canRelease=state=="APPROVED" && policy?.reviewer!=actor)
    }

    private fun lock(org: UUID,opportunity: UUID) {
        jdbc.query("SELECT id FROM commercial_opportunity WHERE organization_id=? AND id=? FOR UPDATE",
            { r,_->r.retentionUuid("id") },org,opportunity).singleOrNull() ?: retentionHidden()
    }
    private fun command(actor: UUID,id: UUID,operation: UUID,action: String,input: String,correlation: String,body: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,SUBJECT,id,IdempotencyKeyContract.fingerprint(input),correlation)) {
                body()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=SUBJECT,targetId=id,
                    occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_:DataIntegrityViolationException) {retentionStale()}
    }
    private fun amount(value: String):BigDecimal =
        value.takeIf {it.matches(Regex("[0-9]{1,16}(\\.[0-9]{1,4})?")) }?.toBigDecimal()
            ?.takeIf {it.signum()>0} ?: retentionStale()
}

@RestController
class FinanceProjectRetentionController(private val service: FinanceProjectRetention) {
    @GetMapping("/v1/finance/organizations/{org}/awards/{opportunity}/retention")
    fun page(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID) =
        privateResponse(service.page(actor(http),org,opportunity))

    @PostMapping("/v1/finance/organizations/{org}/awards/{opportunity}/retention")
    fun request(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID,@RequestBody input: RetentionRequest) =
        privateResponse(service.request(actor(http),org,opportunity,input,correlation(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/awards/{opportunity}/retention/{id}/release")
    fun release(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable opportunity: UUID,@PathVariable id: UUID,@RequestBody input: RetentionOperation) =
        privateResponse(service.release(actor(http),org,opportunity,id,input,correlation(http,input.operationId)))

    @GetMapping("/v1/finance/project-retention-reviews/{approval}")
    fun review(http: HttpServletRequest,@PathVariable approval: UUID) = privateResponse(service.review(actor(http),approval))

    private fun correlation(http: HttpServletRequest,id: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey,id)
    }.correlationId
    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun <T> privateResponse(body: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)
}

private fun ResultSet.retentionUuid(name: String)=getObject(name,UUID::class.java)
private fun retentionHidden():Nothing =
    throw ProductApiException("FINANCE_PROJECT_RETENTION_UNAVAILABLE","Project retention is unavailable.",HttpStatus.NOT_FOUND)
private fun retentionStale():Nothing =
    throw ProductApiException("FINANCE_PROJECT_RETENTION_STALE","Review the certified deduction, release evidence and remaining retention.",HttpStatus.CONFLICT)
