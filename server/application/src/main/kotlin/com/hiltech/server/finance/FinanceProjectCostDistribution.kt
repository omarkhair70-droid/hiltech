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
import org.springframework.core.env.Environment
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

private const val SUBJECT = "FINANCE_PROJECT_COST_DISTRIBUTION"
private const val POLICY = "FINANCE_PROJECT_COST_DISTRIBUTION_REVIEW"
private const val REVIEWER = "FINANCE_PROJECT_COST_DISTRIBUTION_REVIEWER"
private const val PREPARER = "hiltech.finance.project-cost-distribution.preparer-authority-key"
private const val OPERATOR = "hiltech.finance.project-cost-distribution.operator-authority-key"

data class ProjectCostLineKey(val periodId: UUID, val family: String, val journalId: UUID, val lineNumber: Int)
data class ProjectCostLine(
    val key: ProjectCostLineKey, val accountCode: String, val currency: String, val amount: String,
    val direction: Int, val periodLabel: String, val currentDistributionId: UUID?,
)
data class ProjectCostSplitInput(val projectId: UUID, val amount: String)
data class ProjectCostSplit(val projectId: UUID, val projectName: String, val amount: String)
data class ProjectCostDistributionRequest(
    val operationId: UUID, val line: ProjectCostLineKey, val replaces: UUID?,
    val policyReference: String, val reason: String, val splits: List<ProjectCostSplitInput>,
)
data class ProjectCostDistributionOperation(val operationId: UUID)
data class ProjectCostDistributionView(
    val id: UUID, val organizationId: UUID, val line: ProjectCostLine, val reason: String, val policyReference: String,
    val replaces: UUID?, val splits: List<ProjectCostSplit>, val state: String, val canPost: Boolean = false,
)
data class ProjectCostDistributionPage(
    val organizationId: UUID, val canPrepare: Boolean, val lines: List<ProjectCostLine>, val records: List<ProjectCostDistributionView>, val hasMore: Boolean,
)
internal data class ProjectCostDistributionSubject(
    val org: UUID, val view: ProjectCostDistributionView, val preparer: UUID, val policyVersion: Int, val binding: UUID,
    val bindingVersion: Long, val ready: Boolean,
) {
    val ref get() = ApprovalSubjectRef(org,SUBJECT,view.id,1L)
}

@Component
class FinanceProjectCostDistributionSource(
    private val jdbc: JdbcTemplate, private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun policy(org: UUID,maker: UUID) = contractBillingReviewPolicy(approvals,org,maker,POLICY,REVIEWER,clock.instant())

    internal fun load(org: UUID,id: UUID): ProjectCostDistributionSubject? {
        val splits = jdbc.query("""
            SELECT s.project_id,p.project_code,p.name,s.amount FROM finance_project_cost_distribution_split s
            JOIN project p ON p.id=s.project_id AND p.organization_id=s.organization_id
            WHERE s.organization_id=? AND s.proposal_id=? ORDER BY p.project_code
        """.trimIndent(),{r,_->ProjectCostSplit(r.costUuid("project_id"),r.getString("project_code")+" · "+r.getString("name"),
            r.getBigDecimal("amount").toPlainString())},org,id)
        return jdbc.query("""
            SELECT p.*,p.source_family family,p.source_amount amount,a.account_code,f.date_start,f.date_end,
                   a1.proposal_id AS posted,cur.id AS current_distribution_id,finance_project_cost_distribution_ready(p) AS ready
            FROM finance_project_cost_distribution_proposal p
            JOIN finance_gl_account a ON a.organization_id=p.organization_id AND a.id=p.account_id
            JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id
            LEFT JOIN finance_project_cost_distribution_posted a1 ON a1.organization_id=p.organization_id AND a1.proposal_id=p.id
            LEFT JOIN finance_project_cost_distribution_current cur ON
                (cur.organization_id,cur.period_id,cur.source_family,cur.journal_id,cur.line_number)=
                (p.organization_id,p.period_id,p.source_family,p.journal_id,p.line_number)
            WHERE p.organization_id=? AND p.id=?
        """.trimIndent(),{r,_->
            val line = costLine(r)
            val state = when (r.getObject("posted",UUID::class.java)) {
                null -> "IN_REVIEW"
                line.currentDistributionId -> if(splits.isEmpty()) "VOIDED" else "ACTIVE"
                else -> "REPLACED"
            }
            ProjectCostDistributionSubject(org,ProjectCostDistributionView(id,org,line,r.getString("reason"),r.getString("policy_reference"),
                r.getObject("corrects_id",UUID::class.java),splits,state),r.costUuid("prepared_by"),r.getInt("policy_version"),
                r.costUuid("reviewer_binding_id"),r.getLong("reviewer_binding_version"),r.getBoolean("ready"))
        },org,id).singleOrNull()
    }

    internal fun current(row: ProjectCostDistributionSubject) =
        policy(row.org,row.preparer)?.takeIf { row.ready && row.view.state=="IN_REVIEW" &&
            it.version==row.policyVersion && it.binding==row.binding && it.revision==row.bindingVersion }

    override fun supports(subjectType: String) = subjectType==SUBJECT
    override fun isCurrent(subject: ApprovalSubjectRef) = supports(subject.subjectType) && subject.subjectVersion==1L &&
        load(subject.organizationId,subject.subjectId)?.let(::current)!=null
    override fun canDecide(actor: UUID,context: ApprovalDecisionContext,decision: ApprovalDecisionType) =
        context.subjectType==SUBJECT && context.policyKey==POLICY && context.subjectVersion==1L &&
            load(context.organizationId,context.subjectId)?.takeIf {it.preparer==context.requesterUserId}?.let(::current)?.reviewer==actor
}

@Service
class FinanceProjectCostDistribution(
    private val jdbc: JdbcTemplate, private val source: FinanceProjectCostDistributionSource,
    private val approvals: ApprovalPersistencePort, private val reads: ApprovalReadService, private val engine: ApprovalEngineService,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
    private val environment: Environment, private val authority: OperationalAuthorityPort,
) {
    @Transactional(readOnly=true)
    fun page(actor: UUID,org: UUID,offset: Int): ProjectCostDistributionPage {
        val preparer=allowed(actor,org,PREPARER)
        val operator=allowed(actor,org,OPERATOR)
        if ((!preparer && !operator) || offset !in 0..100_000) costHidden()
        val lines=if(!preparer) emptyList() else jdbc.query("""
            SELECT l.*,f.date_start,f.date_end,cur.id AS current_distribution_id
            FROM finance_project_cost_ledger_line l
            JOIN finance_gl_period f ON f.organization_id=l.organization_id AND f.id=l.period_id
            LEFT JOIN finance_project_cost_distribution_current cur ON
                (cur.organization_id,cur.period_id,cur.source_family,cur.journal_id,cur.line_number)=
                (l.organization_id,l.period_id,l.family,l.journal_id,l.line_number)
            WHERE l.organization_id=? AND l.direct_attributions=0 AND f.state='OPEN' AND l.family<>'SERVICE_AP_REVERSAL'
              AND (l.family<>'SERVICE_AP' OR NOT EXISTS(SELECT FROM finance_service_payable_posted r
                  WHERE r.organization_id=l.organization_id AND r.original_id=l.journal_id))
              AND NOT EXISTS (SELECT FROM finance_gl_period_close c WHERE c.organization_id=f.organization_id AND c.period_id=f.id)
            ORDER BY f.date_end DESC,l.family,l.journal_id,l.line_number LIMIT 26 OFFSET ?
        """.trimIndent(),{r,_->costLine(r)},org,offset)
        val rows=jdbc.query("""
            SELECT p.id FROM finance_project_cost_distribution_proposal p WHERE p.organization_id=?
                AND (? OR p.prepared_by=?)
            ORDER BY p.prepared_at DESC,p.id LIMIT 35
        """.trimIndent(),{r,_->r.costUuid("id")},org,operator,actor)
        return ProjectCostDistributionPage(org,preparer && source.policy(org,actor)!=null,lines.take(25),
            rows.mapNotNull {source.load(org,it)}.map {view(it,actor,operator)},lines.size>25)
    }

    @Transactional
    fun request(actor: UUID,org: UUID,input: ProjectCostDistributionRequest,correlation: String): ProjectCostDistributionView {
        if (!allowed(actor,org,PREPARER)) costHidden()
        val key=input.line
        val policyReference=input.policyReference.trim().takeIf { it.length in 4..180 } ?: costStale()
        val reason=input.reason.trim().takeIf { it.length in 8..500 } ?: costStale()
        if (input.splits.size>50 || input.splits.map {it.projectId}.distinct().size!=input.splits.size) costStale()
        val splits=input.splits.associate {it.projectId to exactProjectCost(it.amount)}.toSortedMap()
        val id=costId("project-cost:${input.operationId}")
        execute(actor,id,input.operationId,"FINANCE_PROJECT_COST_DISTRIBUTION_REQUESTED",
            "$org|$key|${input.replaces}|$policyReference|$reason|$splits",correlation) {
            val policy=source.policy(org,actor) ?: costHidden()
            val now=clock.instant().atOffset(ZoneOffset.UTC)
            if(jdbc.update("""
                INSERT INTO finance_project_cost_distribution_proposal(id,organization_id,operation_id,period_id,
                    source_family,journal_id,line_number,account_id,currency,source_amount,direction,policy_reference,reason,
                    corrects_id,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                SELECT ?,l.organization_id,?,l.period_id,l.family,l.journal_id,l.line_number,l.account_id,l.currency,l.amount,
                    l.direction,?,?,?,?,?,?,?,?
                FROM finance_project_cost_ledger_line l
                WHERE l.organization_id=? AND l.period_id=? AND l.family=? AND l.journal_id=? AND l.line_number=?
                    AND l.direct_attributions=0
            """.trimIndent(),id,input.operationId,policyReference,reason,input.replaces,policy.version,policy.binding,
                policy.revision,actor,now,org,key.periodId,key.family,key.journalId,key.lineNumber)!=1) costStale()
            splits.forEach { (projectId,amount) ->
                jdbc.update("INSERT INTO finance_project_cost_distribution_split VALUES (?,?,?,?)",org,id,projectId,amount)
            }
            val row=source.load(org,id)?.takeIf {source.current(it)!=null} ?: costStale()
            val result=engine.requestException(actor,costId("project-cost-review:$id"),row.ref,POLICY,POLICY,null,correlation,
                allowAuthorityBypass=false)
            if(result.approvalRequestId==null || result.state!=ApprovalRequestState.PENDING ||
                result.policyVersion!=policy.version) costStale()
        }
        return view(source.load(org,id) ?: costHidden(),actor,allowed(actor,org,OPERATOR))
    }

    @Transactional
    fun post(actor: UUID,org: UUID,id: UUID,operation: UUID,correlation: String): ProjectCostDistributionView {
        if(!allowed(actor,org,OPERATOR)) costHidden()
        execute(actor,id,operation,"FINANCE_PROJECT_COST_DISTRIBUTION_POSTED","$org|$id",correlation) {
            val row=source.load(org,id) ?: costHidden()
            source.current(row)?.takeIf {it.reviewer!=actor} ?: costStale()
            val approval=engine.subjectStatus(row.ref,POLICY)?.takeIf {it.state==ApprovalRequestState.APPROVED} ?: costStale()
            jdbc.update("INSERT INTO finance_project_cost_distribution_posted VALUES (?,?,?,?,?,?)",
                id,org,operation,approval.approvalRequestId,actor,clock.instant().atOffset(ZoneOffset.UTC))
        }
        return view(source.load(org,id) ?: costHidden(),actor,true)
    }

    @Transactional(readOnly=true)
    fun review(actor: UUID,id: UUID): ProjectCostDistributionView {
        val request=approvals.loadPendingAssignedRequest(id)?.takeIf { it.subjectType==SUBJECT && it.policyKey==POLICY &&
            it.subjectVersion==1L && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor } ?: costHidden()
        reads.one(actor,id)
        val row=source.load(request.organizationId,request.subjectId) ?: costHidden()
        if(source.current(row)?.reviewer!=actor) costStale()
        return row.view.copy(state="PENDING")
    }

    private fun view(row: ProjectCostDistributionSubject,actor: UUID,operator: Boolean): ProjectCostDistributionView {
        if(row.view.state!="IN_REVIEW") return row.view
        val policy=source.current(row) ?: return row.view.copy(state="STALE")
        val state=engine.subjectStatus(row.ref,POLICY)?.state?.name ?: row.view.state
        return row.view.copy(state=state,canPost=operator && policy.reviewer!=actor && state=="APPROVED")
    }

    private fun allowed(actor: UUID,org: UUID,property: String) =
        environment.getProperty("hiltech.finance.project-sources.enabled",Boolean::class.java,false) &&
            currentOperationalAuthority(authority,approvals,actor,org,property,environment.getProperty(property),clock.instant())!=null

    private fun execute(actor: UUID,id: UUID,operation: UUID,action: String,input: String,correlation: String,body: ()->Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,SUBJECT,id,IdempotencyKeyContract.fingerprint(input),correlation)) {
                body()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=SUBJECT,targetId=id,
                    occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_:DataIntegrityViolationException) { costStale() }
    }
}

@RestController
class FinanceProjectCostDistributionController(private val service: FinanceProjectCostDistribution) {
    @GetMapping("/v1/finance/organizations/{org}/project-cost-distributions")
    fun page(http: HttpServletRequest,@PathVariable org: UUID,@RequestParam(defaultValue="0") offset: Int) =
        privateCostResponse(service.page(actor(http),org,offset))

    @PostMapping("/v1/finance/organizations/{org}/project-cost-distributions")
    fun request(http: HttpServletRequest,@PathVariable org: UUID,@RequestBody input: ProjectCostDistributionRequest) =
        privateCostResponse(service.request(actor(http),org,input,correlation(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/project-cost-distributions/{id}/post")
    fun post(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable id: UUID,@RequestBody input: ProjectCostDistributionOperation) =
        privateCostResponse(service.post(actor(http),org,id,input.operationId,correlation(http,input.operationId)))

    @GetMapping("/v1/finance/project-cost-distribution-reviews/{id}")
    fun review(http: HttpServletRequest,@PathVariable id: UUID) = privateCostResponse(service.review(actor(http),id))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun correlation(http: HttpServletRequest,id: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey,id)
    }.correlationId
    private fun <T> privateCostResponse(data: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data)
}

private fun exactProjectCost(raw: String): BigDecimal = raw.takeIf { it.matches(Regex("[0-9]{1,18}(\\.[0-9]{1,6})?")) }
    ?.toBigDecimal()?.takeIf {it.signum()>0} ?: costStale()
private fun costLine(r: ResultSet) = ProjectCostLine(
    ProjectCostLineKey(r.costUuid("period_id"),r.getString("family"),r.costUuid("journal_id"),r.getInt("line_number")),
    r.getString("account_code"),r.getString("currency").trim(),r.getBigDecimal("amount").toPlainString(),
    r.getInt("direction"),r.getDate("date_start").toString()+" – "+r.getDate("date_end"),
    r.getObject("current_distribution_id",UUID::class.java),
)
private fun ResultSet.costUuid(name: String) = getObject(name,UUID::class.java)
private fun costId(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun costHidden(): Nothing = throw ProductApiException("FINANCE_PROJECT_COST_DISTRIBUTION_UNAVAILABLE",
    "Project cost distribution is unavailable.",HttpStatus.NOT_FOUND)
private fun costStale(): Nothing = throw ProductApiException("FINANCE_PROJECT_COST_DISTRIBUTION_STALE",
    "Review the posted cost, project amounts and the current company allocation approval.",HttpStatus.CONFLICT)
