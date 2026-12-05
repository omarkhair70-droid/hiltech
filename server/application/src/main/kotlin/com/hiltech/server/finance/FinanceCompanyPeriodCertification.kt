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
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.currentOperationalAuthority
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.IdempotencyKeyContract
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.IdempotentCommandOutcome
import com.hiltech.server.platform.IdempotentCommandSpec
import com.hiltech.server.platform.ProductApiException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.env.Environment
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.sql.ResultSet
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

private const val SUBJECT = "FINANCE_COMPANY_PERIOD_CERTIFICATION"
private const val POLICY = "FINANCE_COMPANY_PERIOD_CERTIFICATION_REVIEW"
private const val REVIEWER = "FINANCE_COMPANY_PERIOD_CERTIFICATION_REVIEWER"
private const val PREPARER = "hiltech.finance.gl-period-close.preparer-authority-key"
private const val OPERATOR = "hiltech.finance.gl-period-close.operator-authority-key"

internal val companyPeriodCertificationChecks = listOf(
    "PERIOD_ENDED","POSTED_JOURNAL_INTEGRITY","PRIOR_JOURNAL_INTEGRITY","PERIOD_CONTINUITY",
    "POSTED_TRIAL_BALANCE","RECORDED_OPENING_BASIS","PERIOD_END_AP","PERIOD_END_AR","PERIOD_END_PAYROLL","PERIOD_END_EMPLOYEE",
    "PERIOD_END_TREASURY","PERIOD_END_AP_CONTROL_ACCOUNT","PERIOD_END_AR_CONTROL_ACCOUNT","PERIOD_END_INVENTORY",
    "PERIOD_END_BANK_BALANCE","PERIOD_END_CASH_COUNT","PERIOD_END_ASSET_CERTIFICATION","PERIOD_END_ACCEPTED_SERVICES",
)

data class CompanyPeriodCertificationRequest(val operationId: UUID,val snapshot: String,val reviewReference: String)
data class CompanyPeriodCertificationOperation(val operationId: UUID)
data class CompanyPeriodCertificationView(
    val organizationId: UUID,val periodId: UUID,val dateStart: String,val dateEnd: String,
    val checks: List<FinancePeriodReadinessCheck>, val snapshot: String?,val state: String,
    val canRequest: Boolean=false,val canRecord: Boolean=false,val proposalId: UUID?=null,
    val recordedId: UUID?=null,val reviewReference: String?=null,
)

internal data class PeriodCertificateBasis(
    val view: CompanyPeriodCertificationView,val ledger: String?,val assetProposal: UUID?,val assetApproval: UUID?,
)
internal data class PeriodCertificateProposal(
    val id: UUID,val org: UUID,val period: UUID,val ledger: String,val snapshot: String,val assetProposal: UUID,val assetApproval: UUID,
    val preparer: UUID,val policyVersion: Int,val binding: UUID,val bindingVersion: Long,val reference: String,val recorded: Boolean,
) {
    val subject get() = ApprovalSubjectRef(org,SUBJECT,id,1L)
}

@Component
class FinanceCompanyPeriodCertificationSource(
    private val jdbc: JdbcTemplate,private val desk: FinanceAccountingDeskService,private val assets: ObjectProvider<FinanceAssetCertification>,
    private val approvals: ApprovalPersistencePort,private val authorities: OperationalAuthorityPort,
    private val environment: Environment,private val clock: Clock,
): ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    private val balances=FinanceAccountingDeskReadStore(jdbc)
    private val inventory=FinancePeriodInventoryStore(jdbc)

    internal fun permitted(actor: UUID,org: UUID,property: String) =
        currentOperationalAuthority(authorities,approvals,actor,org,property,environment.getProperty(property),clock.instant())!=null

    internal fun policy(org: UUID,maker: UUID) = contractBillingReviewPolicy(approvals,org,maker,POLICY,REVIEWER,clock.instant())

    internal fun basis(actor: UUID,org: UUID,period: UUID): PeriodCertificateBasis {
        val report=desk.periodReadiness(actor,org,period)
        if(!report.fullPostedScope) companyPeriodHidden()
        val currentAsset=assets.getObject().view(actor,org,period)
        val assetApproved=currentAsset.state=="CERTIFIED" && currentAsset.balanced &&
            currentAsset.approvalId!=null && currentAsset.approvalSubjectId!=null
        val checkedAt=clock.instant()
        val serviceBasis=jdbc.query("""
            SELECT unrecognized_count,fingerprint FROM finance_period_service_acceptance_basis(?,?,?)
        """.trimIndent(),{r,_->r.getLong("unrecognized_count") to r.getString("fingerprint")},
            org,period,checkedAt.atOffset(ZoneOffset.UTC)).singleOrNull() ?: companyPeriodStale()
        val acceptedServices=FinancePeriodReadinessCheck("PERIOD_END_ACCEPTED_SERVICES",
            if(serviceBasis.first==0L) "PASS" else "BLOCKED",serviceBasis.first)
        val checks=report.checks.filter {it.code in companyPeriodCertificationChecks || it.code=="PERIOD_END_SUPPLIER_SETTLEMENTS"}+
            listOf(FinancePeriodReadinessCheck("PERIOD_END_ASSET_CERTIFICATION",if(assetApproved) "PASS" else "NOT_VERIFIED"),
                acceptedServices)
        val controlled = checks.map { it.code }.containsAll(companyPeriodCertificationChecks) && checks.all {it.state=="PASS"}
        val journal=report.snapshotSha256
        val sources=report.sourceEvidenceSha256
        val liveSnapshot=if(controlled && journal!=null && sources!=null) {
            val stock=inventory.evidence(balances.balances(org,period,true,true,true),checkedAt)
            if(stock.first.state!="PASS") null else {
                val prior=jdbc.queryForObject("""
                    SELECT encode(sha256(convert_to(coalesce(string_agg(i.period_id::text||':'||i.snapshot_sha256,
                        '|' ORDER BY i.period_id),''),'UTF8')),'hex')
                    FROM finance_gl_period_integrity i
                    JOIN finance_gl_period p ON p.organization_id=i.organization_id AND p.id=?
                    WHERE i.organization_id=? AND i.date_end<p.date_start
                """.trimIndent(),String::class.java,period,org) ?: companyPeriodStale()
                IdempotencyKeyContract.fingerprint(listOf(org,period,journal,prior,sources,stock.second,serviceBasis.second,
                    currentAsset.snapshot,currentAsset.approvalId,currentAsset.approvalSubjectId,
                    checks.sortedBy {it.code}).joinToString("|"))
            }
        } else null
        val ready=liveSnapshot!=null && report.periodState=="OPEN"
        return PeriodCertificateBasis(CompanyPeriodCertificationView(org,period,report.dateStart,report.dateEnd,checks,
            liveSnapshot,if(ready)"RECONCILED" else "REVIEW_REQUIRED",canRequest=ready),
            journal,currentAsset.approvalSubjectId,currentAsset.approvalId)
    }

    internal fun proposal(org: UUID,id: UUID): PeriodCertificateProposal? = jdbc.query("""
        SELECT p.*,r.proposal_id IS NOT NULL AS recorded FROM finance_period_certification_proposal p
        LEFT JOIN finance_period_certification_record r ON r.organization_id=p.organization_id AND r.proposal_id=p.id
        WHERE p.organization_id=? AND p.id=?
    """.trimIndent(),{r,_->
        PeriodCertificateProposal(id,org,r.certUuid("period_id"),r.getString("ledger_sha256"),r.getString("reconciliation_sha256"),
            r.certUuid("asset_certification_proposal_id"),r.certUuid("asset_approval_id"),r.certUuid("prepared_by"),
            r.getInt("policy_version"),r.certUuid("reviewer_binding_id"),r.getLong("reviewer_binding_version"),
            r.getString("company_review_reference"),r.getBoolean("recorded"))
    },org,id).singleOrNull()

    internal fun matchedPolicy(p: PeriodCertificateProposal): ContractBillingReviewPolicy? =
        policy(p.org,p.preparer)?.takeIf {it.version==p.policyVersion && it.binding==p.binding && it.revision==p.bindingVersion}

    internal fun current(p: PeriodCertificateProposal): PeriodCertificateBasis? {
        if(p.recorded || matchedPolicy(p)==null || !permitted(p.preparer,p.org,PREPARER)) return null
        val live=try {basis(p.preparer,p.org,p.period)} catch(_:ProductApiException){return null}
        return live.takeIf {it.view.canRequest && it.view.snapshot==p.snapshot && it.ledger==p.ledger &&
            it.assetProposal==p.assetProposal && it.assetApproval==p.assetApproval}
    }

    internal fun currentRecorded(org: UUID,period: UUID,ledger: String): PeriodCertificateProposal? {
        val candidates=jdbc.query("""
            SELECT p.id FROM finance_period_certification_proposal p
            JOIN finance_period_certification_record r ON r.organization_id=p.organization_id AND r.proposal_id=p.id
            WHERE p.organization_id=? AND p.period_id=? AND p.ledger_sha256=?
            ORDER BY r.recorded_at DESC,p.id
        """.trimIndent(),{r,_->r.certUuid("id")},org,period,ledger)
        return candidates.asSequence().mapNotNull {proposal(org,it)}.firstOrNull { row->
            if(matchedPolicy(row)==null) return@firstOrNull false
            val live=try {basis(row.preparer,org,period)} catch(_:ProductApiException){return@firstOrNull false}
            live.view.canRequest && live.view.snapshot==row.snapshot && live.ledger==row.ledger &&
                live.assetProposal==row.assetProposal && live.assetApproval==row.assetApproval
        }
    }

    override fun supports(subjectType: String) = subjectType==SUBJECT
    override fun isCurrent(subject: ApprovalSubjectRef) = supports(subject.subjectType) && subject.subjectVersion==1L &&
        proposal(subject.organizationId,subject.subjectId)?.let(::current)!=null
    override fun canDecide(actor: UUID,context: ApprovalDecisionContext,decision: ApprovalDecisionType): Boolean {
        if(context.subjectType!=SUBJECT || context.policyKey!=POLICY || context.subjectVersion!=1L) return false
        val row=proposal(context.organizationId,context.subjectId)?.takeIf { it.preparer==context.requesterUserId } ?: return false
        if(matchedPolicy(row)?.reviewer!=actor || current(row)==null) return false
        return try {basis(actor,row.org,row.period).view.snapshot==row.snapshot} catch(_:ProductApiException){false}
    }
}

@Service
class FinanceCompanyPeriodCertification(
    private val jdbc: JdbcTemplate,private val source: FinanceCompanyPeriodCertificationSource,private val engine: ApprovalEngineService,
    private val approvals: ApprovalPersistencePort,private val reads: ApprovalReadService,private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,private val clock: Clock,
) {
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun view(actor: UUID,org: UUID,period: UUID): CompanyPeriodCertificationView {
        val live=source.basis(actor,org,period).view
        val snapshot=live.snapshot ?: return live.copy(canRequest=false)
        val prior=jdbc.query("""
            SELECT p.id FROM finance_period_certification_proposal p
            WHERE p.organization_id=? AND p.period_id=? AND p.reconciliation_sha256=?
            ORDER BY EXISTS (SELECT FROM finance_period_certification_record r WHERE r.proposal_id=p.id) DESC,
                p.prepared_at DESC,p.id
        """.trimIndent(),{r,_->r.certUuid("id")},org,period,snapshot)
            .asSequence().mapNotNull {source.proposal(org,it)}.firstOrNull {source.matchedPolicy(it)!=null}
        val approval=prior?.let {engine.subjectStatus(it.subject,POLICY)}
        val state=if(prior?.recorded==true) "CERTIFIED" else approval?.state?.name ?: live.state
        return live.copy(state=state,proposalId=prior?.id,recordedId=prior?.takeIf { it.recorded }?.id,
            reviewReference=prior?.reference,canRequest=live.canRequest && state in setOf("RECONCILED","REJECTED","CHANGE_REQUESTED") &&
                source.permitted(actor,org,PREPARER) && source.policy(org,actor)!=null,
            canRecord=live.canRequest && state=="APPROVED" && prior!=null && source.matchedPolicy(prior)?.reviewer!=actor &&
                source.permitted(actor,org,OPERATOR))
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    fun request(actor: UUID,org: UUID,period: UUID,input: CompanyPeriodCertificationRequest,correlation: String): CompanyPeriodCertificationView {
        if(!source.permitted(actor,org,PREPARER)) companyPeriodHidden()
        val reference=input.reviewReference.trim().takeIf {it.length in 4..180} ?: companyPeriodStale()
        if(!input.snapshot.matches(Regex("[a-f0-9]{64}"))) companyPeriodStale()
        val id=companyPeriodId("company-period-certification:${input.operationId}")
        runCommand(actor,id,input.operationId,"FINANCE_COMPANY_PERIOD_CERTIFICATION_REQUESTED",
            "$org|$period|${input.snapshot}|$reference",correlation) {
            lock(org,period)
            val original=view(actor,org,period)
            if(!original.canRequest || original.snapshot!=input.snapshot) companyPeriodStale()
            val basis=source.basis(actor,org,period)
            if(basis.view.snapshot!=input.snapshot) companyPeriodStale()
            val policy=source.policy(org,actor) ?: companyPeriodHidden()
            jdbc.update("""
                INSERT INTO finance_period_certification_proposal VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),id,input.operationId,org,period,basis.ledger,input.snapshot,basis.assetProposal,basis.assetApproval,
                reference,policy.version,policy.binding,policy.revision,actor,clock.instant().atOffset(ZoneOffset.UTC))
            val review=engine.requestException(actor,companyPeriodId("company-period-review:$id"),
                ApprovalSubjectRef(org,SUBJECT,id,1L),POLICY,POLICY,null,correlation,allowAuthorityBypass=false)
            if(review.approvalRequestId==null || review.state!=ApprovalRequestState.PENDING ||
                review.policyVersion!=policy.version) companyPeriodStale()
        }
        return view(actor,org,period)
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    fun record(actor: UUID,org: UUID,period: UUID,id: UUID,operation: UUID,correlation: String): CompanyPeriodCertificationView {
        if(!source.permitted(actor,org,OPERATOR)) companyPeriodHidden()
        runCommand(actor,id,operation,"FINANCE_COMPANY_PERIOD_CERTIFIED","$org|$period|$id",correlation) {
            lock(org,period)
            val row=source.proposal(org,id)?.takeIf {it.period==period} ?: companyPeriodHidden()
            val live=source.basis(actor,org,period)
            if(source.current(row)==null || source.matchedPolicy(row)?.reviewer==actor ||
                live.view.snapshot!=row.snapshot || !live.view.canRequest) companyPeriodStale()
            val review=engine.subjectStatus(row.subject,POLICY)?.takeIf {it.state==ApprovalRequestState.APPROVED} ?: companyPeriodStale()
            jdbc.update("INSERT INTO finance_period_certification_record VALUES (?,?,?,?,?,?)",
                id,operation,org,review.approvalRequestId,actor,clock.instant().atOffset(ZoneOffset.UTC))
        }
        return view(actor,org,period)
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun review(actor: UUID,id: UUID): CompanyPeriodCertificationView {
        val request=approvals.loadPendingAssignedRequest(id)?.takeIf {it.subjectType==SUBJECT && it.policyKey==POLICY &&
            it.subjectVersion==1L && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor } ?: companyPeriodHidden()
        reads.one(actor,id)
        val row=source.proposal(request.organizationId,request.subjectId) ?: companyPeriodHidden()
        if(source.matchedPolicy(row)?.reviewer!=actor || source.current(row)==null) companyPeriodStale()
        val live=source.basis(actor,row.org,row.period).view
        if(live.snapshot!=row.snapshot) companyPeriodStale()
        return live.copy(state="PENDING",canRequest=false,proposalId=row.id,reviewReference=row.reference)
    }

    private fun lock(org: UUID,period: UUID) {
        jdbc.query("SELECT id FROM finance_gl_period WHERE organization_id=? AND id=? FOR UPDATE",
            {r,_->r.certUuid("id")},org,period).singleOrNull() ?: companyPeriodHidden()
    }

    private fun runCommand(actor: UUID,id: UUID,operation: UUID,action: String,fingerprint: String,correlation: String,write: ()->Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,SUBJECT,id,
                IdempotencyKeyContract.fingerprint(fingerprint),correlation)) {
                write()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=SUBJECT,targetId=id,
                    occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch(_:DataIntegrityViolationException) {companyPeriodStale()}
    }
}

@RestController
class FinanceCompanyPeriodCertificationController(private val service: FinanceCompanyPeriodCertification) {
    @GetMapping("/v1/finance/organizations/{org}/periods/{period}/company-certification")
    fun view(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable period: UUID) =
        privateCertificationResponse(service.view(actor(http),org,period))

    @PostMapping("/v1/finance/organizations/{org}/periods/{period}/company-certification")
    fun request(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable period: UUID,@RequestBody input: CompanyPeriodCertificationRequest) =
        privateCertificationResponse(service.request(actor(http),org,period,input,correlation(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/periods/{period}/company-certification/{id}/record")
    fun record(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable period: UUID,@PathVariable id: UUID,
        @RequestBody input: CompanyPeriodCertificationOperation) =
        privateCertificationResponse(service.record(actor(http),org,period,id,input.operationId,correlation(http,input.operationId)))

    @GetMapping("/v1/finance/company-period-certification-reviews/{id}")
    fun review(http: HttpServletRequest,@PathVariable id: UUID) = privateCertificationResponse(service.review(actor(http),id))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun correlation(http: HttpServletRequest,id: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey,id)
    }.correlationId
    private fun <T> privateCertificationResponse(data: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data)
}

private fun ResultSet.certUuid(name: String) = getObject(name,UUID::class.java)
private fun companyPeriodId(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun companyPeriodHidden(): Nothing = throw ProductApiException("FINANCE_COMPANY_PERIOD_CERTIFICATION_UNAVAILABLE",
    "Company period certification is unavailable.",HttpStatus.NOT_FOUND)
private fun companyPeriodStale(): Nothing = throw ProductApiException("FINANCE_COMPANY_PERIOD_CERTIFICATION_STALE",
    "Review the current reconciliations and certification approval.",HttpStatus.CONFLICT)
