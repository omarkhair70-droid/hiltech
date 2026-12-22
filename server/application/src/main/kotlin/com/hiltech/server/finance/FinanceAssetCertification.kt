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
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

const val FINANCE_ASSET_CERTIFICATION = "FINANCE_ASSET_CERTIFICATION"
private const val CERTIFICATION_POLICY = "FINANCE_ASSET_CERTIFICATION_REVIEW"
private const val CERTIFICATION_AUTHORITY = "FINANCE_ASSET_CERTIFICATION_REVIEWER"

data class AssetCertificationAmount(
    val account: String, val currency: String, val kind: String, val registerAmount: String, val ledgerAmount: String,
)
data class AssetCertificationTotal(val currency: String, val gross: String, val accumulated: String, val net: String)
data class AssetCertificationView(
    val organizationId: UUID, val periodId: UUID, val dateStart: String, val dateEnd: String,
    val snapshot: String, val balanced: Boolean, val canRequest: Boolean, val state: String,
    val rows: List<AssetCertificationAmount>, val totals: List<AssetCertificationTotal>,
    val approvalId: UUID? = null, val approvalSubjectId: UUID? = null,
)
data class AssetCertificationRequest(val operationId: UUID, val snapshot: String)

internal data class AssetCertificationAccount(
    val accountId: UUID, val currency: String, val kind: String,
)
internal data class AssetRegisterAmount(val key: AssetCertificationAccount, val amount: BigDecimal)

internal fun matchAssetRegister(
    register: List<AssetRegisterAmount>, ledger: List<FinanceDeskAccountBalance>,
): Pair<List<AssetCertificationAmount>,Boolean> {
    val fixed = ledger.filter { it.accountKind in setOf("FIXED_ASSET","ACCUMULATED_DEPRECIATION") }
        .associateBy { AssetCertificationAccount(it.accountId,it.currency,it.accountKind) }
    val book = register.associate { it.key to it.amount }
    val keys = (fixed.keys+book.keys).sortedWith(compareBy({it.currency},{it.kind},{it.accountId}))
    var balanced = keys.isNotEmpty()
    val rows = keys.map { key ->
        val row = fixed[key]
        val registered = book[key] ?: BigDecimal.ZERO
        val debitNet = row?.let { it.closingDebit.toBigDecimal()-it.closingCredit.toBigDecimal() } ?: BigDecimal.ZERO
        val ledgerNet = if (key.kind=="FIXED_ASSET") debitNet else -debitNet
        if (registered.compareTo(ledgerNet)!=0 || registered.signum()<0) balanced=false
        AssetCertificationAmount(row?.let { "${it.accountCode} · ${it.accountName}" } ?: key.accountId.toString(),
            key.currency,key.kind,registered.stripTrailingZeros().toPlainString(),ledgerNet.stripTrailingZeros().toPlainString())
    }
    return rows to balanced
}

internal data class AssetCertificationPolicy(val version: Int, val binding: UUID, val revision: Long, val reviewer: UUID)
internal data class AssetCertificationProposal(
    val id: UUID, val org: UUID, val period: UUID, val stamp: String, val requester: UUID,
    val policyVersion: Int, val binding: UUID, val bindingVersion: Long,
) {
    val subject get() = ApprovalSubjectRef(org,FINANCE_ASSET_CERTIFICATION,id,1)
}

@Component
class FinanceAssetCertificationSource(
    private val jdbc: JdbcTemplate,
    private val desk: FinanceAccountingDeskService,
    private val approvals: ApprovalPersistencePort,
    private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun policy(org: UUID, requester: UUID): AssetCertificationPolicy? {
        val now = clock.instant()
        val configured = approvals.loadActivePolicy(org,CERTIFICATION_POLICY,now)?.takeIf {
            it.organizationId==org && it.approvalRequired && it.mode==ApprovalPolicyMode.SINGLE &&
                it.authorityKey==CERTIFICATION_AUTHORITY
        } ?: return null
        val reviewer = approvals.resolveCurrentAuthority(org,CERTIFICATION_AUTHORITY,now)?.takeIf {
            it.organizationId==org && it.authorityKey==CERTIFICATION_AUTHORITY && it.principalType.name=="USER" &&
                it.principalId!=requester && approvals.isActiveOrganizationMember(org,it.principalId,now)
        } ?: return null
        return AssetCertificationPolicy(configured.versionNumber,reviewer.id,reviewer.version,reviewer.principalId)
    }

    internal fun proposal(org: UUID, id: UUID): AssetCertificationProposal? = jdbc.query("""
        SELECT period_id,snapshot_sha256,prepared_by,policy_version,reviewer_binding_id,reviewer_binding_version
        FROM finance_asset_certification_proposal WHERE organization_id=? AND id=?
    """.trimIndent(), { row,_ -> AssetCertificationProposal(id,org,row.getObject(1,UUID::class.java),row.getString(2),
        row.getObject(3,UUID::class.java),row.getInt(4),row.getObject(5,UUID::class.java),row.getLong(6)) },org,id).singleOrNull()

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun snapshot(org: UUID, period: UUID): AssetCertificationView? {
        val target = jdbc.query("""
            SELECT p.date_start,p.date_end,
                CASE WHEN EXISTS (
                    SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=p.organization_id AND c.period_id=p.id
                ) THEN 'CLOSED' ELSE p.state END
            FROM finance_gl_period p WHERE p.organization_id=? AND p.id=?
        """.trimIndent(), { row,_ -> Triple(row.getDate(1).toLocalDate(),row.getDate(2).toLocalDate(),row.getString(3)) },org,period)
            .singleOrNull() ?: return null
        val ledger = FinanceAccountingDeskReadStore(jdbc).balances(org,period,true,true,true)
        val register = jdbc.query("""
            WITH as_of AS (
                SELECT m.* FROM finance_asset_register_movement m
                LEFT JOIN finance_gl_period p ON p.organization_id=m.organization_id AND p.id=m.period_id
                WHERE m.organization_id=? AND (p.date_end<=? OR m.period_id IS NULL)
            ), amounts AS (
                SELECT cost_account_id AS account_id,currency,'FIXED_ASSET' AS kind,gross_delta AS amount FROM as_of
                UNION ALL
                SELECT contra_account_id,currency,'ACCUMULATED_DEPRECIATION',accumulated_delta FROM as_of
            )
            SELECT account_id,currency,kind,coalesce(sum(amount),0) FROM amounts GROUP BY 1,2,3
        """.trimIndent(), { row,_ -> AssetRegisterAmount(AssetCertificationAccount(row.getObject(1,UUID::class.java),
            row.getString(2).trim(),row.getString(3)),row.getBigDecimal(4)) },org,target.second)
        val (rows,matches) = matchAssetRegister(register,ledger.rows)
        val missing = jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM finance_asset_register_movement WHERE organization_id=? AND
                (period_id IS NULL OR ((cost_account_id IS NULL OR contra_account_id IS NULL OR accumulated_delta IS NULL)
                    AND EXISTS (SELECT 1 FROM finance_gl_period p WHERE p.organization_id=finance_asset_register_movement.organization_id
                        AND p.id=finance_asset_register_movement.period_id AND p.date_end<=?))))
        """.trimIndent(),Boolean::class.java,org,target.second)==true
        val totals = rows.groupBy { it.currency }.map { (currency,amounts) ->
            val gross = amounts.filter { it.kind=="FIXED_ASSET" }.sumOf { it.registerAmount.toBigDecimal() }
            val accumulated = amounts.filter { it.kind=="ACCUMULATED_DEPRECIATION" }.sumOf { it.registerAmount.toBigDecimal() }
            AssetCertificationTotal(currency,gross.toPlainString(),accumulated.toPlainString(),(gross-accumulated).toPlainString())
        }
        val balanced = matches && !missing && !ledger.priorCoverageHasGaps && totals.all { it.net.toBigDecimal().signum()>=0 }
        val digest = jdbc.queryForObject("""
            SELECT encode(sha256(convert_to(coalesce(string_agg(x.input,'|' ORDER BY x.input),''),'UTF8')),'hex')
            FROM (
                SELECT concat_ws(':','GL',i.period_id,i.journal_family,i.journal_id,i.currency,i.posted_at,
                    i.line_count,i.debit,i.credit,i.invalid_line_count) AS input
                FROM finance_gl_period_journal_integrity i JOIN finance_gl_period p
                    ON p.organization_id=i.organization_id AND p.id=i.period_id
                WHERE i.organization_id=? AND p.date_end<=?
                UNION ALL
                SELECT concat_ws(':','ASSET',m.record_id,m.asset_id,m.period_id,m.cost_account_id,m.contra_account_id,
                    m.currency,m.gross_delta,m.accumulated_delta)
                FROM finance_asset_register_movement m
                JOIN finance_gl_period p ON p.organization_id=m.organization_id AND p.id=m.period_id
                WHERE m.organization_id=? AND p.date_end<=?
            ) x
        """.trimIndent(),String::class.java,org,target.second,org,target.second) ?: return null
        val stamp = IdempotencyKeyContract.fingerprint(listOf(org,period,target.first,target.second,digest,rows,balanced).joinToString("|"))
        val finishedPeriod = target.third=="OPEN" && LocalDate.ofInstant(clock.instant(),ZoneOffset.UTC)>target.second
        return AssetCertificationView(org,period,target.first.toString(),target.second.toString(),stamp,balanced,
            balanced && finishedPeriod,if(balanced) "RECONCILED" else "REVIEW_REQUIRED",rows,totals)
    }

    internal fun current(proposal: AssetCertificationProposal): AssetCertificationView? {
        val policy = policy(proposal.org,proposal.requester) ?: return null
        if (policy.version!=proposal.policyVersion || policy.binding!=proposal.binding || policy.revision!=proposal.bindingVersion) return null
        try {
            desk.authorize(proposal.requester,proposal.org,true)
        } catch (_: ProductApiException) {
            return null
        }
        return snapshot(proposal.org,proposal.period)?.takeIf { it.balanced && it.snapshot==proposal.stamp }
    }

    override fun supports(subjectType: String) = subjectType==FINANCE_ASSET_CERTIFICATION
    override fun isCurrent(subject: ApprovalSubjectRef): Boolean =
        supports(subject.subjectType) && subject.subjectVersion==1L &&
            proposal(subject.organizationId,subject.subjectId)?.let { current(it)?.canRequest }==true

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType): Boolean =
        context.policyKey==CERTIFICATION_POLICY && policy(context.organizationId,context.requesterUserId)?.reviewer==actor &&
            isCurrent(ApprovalSubjectRef(context.organizationId,context.subjectType,context.subjectId,context.subjectVersion))
}

@Service
class FinanceAssetCertification(
    private val jdbc: JdbcTemplate,
    private val desk: FinanceAccountingDeskService,
    private val source: FinanceAssetCertificationSource,
    private val engine: ApprovalEngineService,
    private val approvals: ApprovalPersistencePort,
    private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,
    private val clock: Clock,
) {
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun view(actor: UUID, org: UUID, period: UUID): AssetCertificationView {
        desk.authorize(actor,org,true)
        val snapshot=source.snapshot(org,period) ?: missingCertification()
        if (!snapshot.balanced) return snapshot
        val proposals=jdbc.query("""
            SELECT p.id FROM finance_asset_certification_proposal p
            JOIN approval_request a ON a.organization_id=p.organization_id AND a.subject_id=p.id
                AND a.subject_type='FINANCE_ASSET_CERTIFICATION' AND a.policy_key='FINANCE_ASSET_CERTIFICATION_REVIEW'
                AND a.subject_version=1 AND a.requester_user_id=p.prepared_by AND a.policy_version=p.policy_version
            WHERE p.organization_id=? AND p.period_id=? AND p.snapshot_sha256=? AND a.state IN ('APPROVED','PENDING','REJECTED','CHANGE_REQUESTED')
              AND (a.state<>'APPROVED' OR EXISTS (SELECT 1 FROM approval_decision d WHERE d.approval_request_id=a.id
                    AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id<>p.prepared_by))
            ORDER BY CASE WHEN a.state='APPROVED' THEN 0 ELSE 1 END,p.prepared_at DESC,p.id
        """.trimIndent(), { row,_ -> row.getObject(1,UUID::class.java) },org,period,snapshot.snapshot)
        val current = proposals.asSequence().mapNotNull { source.proposal(org,it) }.firstOrNull {
            val policy = source.policy(org,it.requester)
            policy!=null && policy.version==it.policyVersion && policy.binding==it.binding && policy.revision==it.bindingVersion
        }
        val approval = current?.let { engine.subjectStatus(it.subject,CERTIFICATION_POLICY) }
        return snapshot.copy(canRequest=snapshot.canRequest && approval==null && source.policy(org,actor)!=null,
            state=when(approval?.state) {
                ApprovalRequestState.APPROVED -> "CERTIFIED"
                ApprovalRequestState.PENDING -> "PENDING"
                ApprovalRequestState.REJECTED, ApprovalRequestState.CHANGE_REQUESTED -> "REVIEW_REQUIRED"
                else -> snapshot.state
            },approvalId=approval?.approvalRequestId,approvalSubjectId=current?.id)
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ)
    fun request(actor: UUID, org: UUID, period: UUID, input: AssetCertificationRequest, correlation: String): AssetCertificationView {
        desk.authorize(actor,org,true)
        if (!input.snapshot.matches(Regex("[0-9a-f]{64}"))) staleCertification()
        val id = UUID.nameUUIDFromBytes("finance-asset-certification:${input.operationId}".encodeToByteArray())
        try {
            commands.execute(IdempotentCommandSpec(input.operationId,actor,"FINANCE_ASSET_CERTIFICATION_REQUESTED",
                FINANCE_ASSET_CERTIFICATION,id,IdempotencyKeyContract.fingerprint("$org|$period|${input.snapshot}"),correlation)) {
                jdbc.query("SELECT id FROM finance_gl_period WHERE organization_id=? AND id=? FOR UPDATE",
                    { row,_ -> row.getObject(1,UUID::class.java) },org,period).singleOrNull() ?: missingCertification()
                val state = view(actor,org,period)
                if(!state.canRequest || state.snapshot!=input.snapshot) staleCertification()
                val policy = source.policy(org,actor) ?: missingCertification()
                val at = clock.instant()
                check(jdbc.update("""
                    INSERT INTO finance_asset_certification_proposal(id,organization_id,period_id,operation_id,snapshot_sha256,
                        prepared_by,prepared_at,policy_version,reviewer_binding_id,reviewer_binding_version)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(),id,org,period,input.operationId,input.snapshot,actor,at.atOffset(ZoneOffset.UTC),
                    policy.version,policy.binding,policy.revision)==1)
                val approval = engine.requestException(actor,UUID.nameUUIDFromBytes("finance-asset-certification-review:$id".encodeToByteArray()),
                    ApprovalSubjectRef(org,FINANCE_ASSET_CERTIFICATION,id,1),CERTIFICATION_POLICY,CERTIFICATION_POLICY,
                    null,correlation,allowAuthorityBypass=false)
                if(approval.state!=ApprovalRequestState.PENDING || approval.approvalRequestId==null ||
                    approval.policyVersion!=policy.version) staleCertification()
                audit.append(AuditEventRecord(actorUserId=actor,action="FINANCE_ASSET_CERTIFICATION_REQUESTED",
                    targetType=FINANCE_ASSET_CERTIFICATION,targetId=id,occurredAt=at,correlationId=correlation))
                IdempotentCommandOutcome("FINANCE_ASSET_CERTIFICATION_REQUESTED")
            }
        } catch (_: DataIntegrityViolationException) {
            staleCertification()
        }
        return view(actor,org,period)
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun review(actor: UUID, approval: UUID): AssetCertificationView {
        val request = approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType==FINANCE_ASSET_CERTIFICATION && it.policyKey==CERTIFICATION_POLICY &&
                it.subjectVersion==1L && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: missingCertification()
        reads.one(actor,approval)
        val proposal = source.proposal(request.organizationId,request.subjectId) ?: missingCertification()
        val reviewer = source.policy(proposal.org,proposal.requester)
        if (reviewer?.reviewer!=actor) missingCertification()
        val current = source.current(proposal)?.takeIf { it.canRequest } ?: staleCertification()
        return current.copy(canRequest=false,state="PENDING",approvalId=approval,approvalSubjectId=proposal.id)
    }
}

@RestController
class FinanceAssetCertificationController(private val service: FinanceAssetCertification) {
    @GetMapping("/v1/finance/organizations/{org}/asset-certification/{period}")
    fun view(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable period: UUID) =
        privateResponse(service.view(actor(http),org,period))

    @PostMapping("/v1/finance/organizations/{org}/asset-certification/{period}")
    fun request(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable period: UUID,@RequestBody input: AssetCertificationRequest) =
        privateResponse(service.request(actor(http),org,period,input,HiltechRequestContext.current(http).also {
            IdempotencyKeyContract.requireMatches(it.idempotencyKey,input.operationId)
        }.correlationId))

    @GetMapping("/v1/finance/asset-certification-reviews/{approval}")
    fun review(http: HttpServletRequest,@PathVariable approval: UUID) = privateResponse(service.review(actor(http),approval))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun privateResponse(view: AssetCertificationView) =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view)
}

private fun missingCertification(): Nothing =
    throw ProductApiException("FINANCE_ASSET_CERTIFICATION_UNAVAILABLE","Asset certification unavailable.",HttpStatus.NOT_FOUND)
private fun staleCertification(): Nothing =
    throw ProductApiException("FINANCE_ASSET_CERTIFICATION_STALE","Review the current asset and ledger balances.",HttpStatus.CONFLICT)
