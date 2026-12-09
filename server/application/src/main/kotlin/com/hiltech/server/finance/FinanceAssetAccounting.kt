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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

private const val ASSET_ACCOUNTING = "FINANCE_ASSET_ACCOUNTING"
private const val ASSET_POLICY = "FINANCE_ASSET_ACCOUNTING_REVIEW"
private const val ASSET_REVIEWER = "FINANCE_ASSET_ACCOUNTING_REVIEWER"

enum class AssetAccountingAction { CAPITALIZE, DEPRECIATE, DERECOGNIZE, DEPR_REVERSAL, SALE_RETIREMENT }
enum class AssetCostSourceKind { AP, OPENING }

data class AssetAccountingCostSource(
    val kind: String, val journalId: UUID, val line: Int, val accountId: UUID, val reference: String,
    val amount: String, val currency: String, val postedOn: String,
)
data class AssetOpeningContraSource(
    val journalId: UUID, val line: Int, val accountId: UUID, val amount: String, val currency: String,
)
data class AssetSaleSource(
    val journalId: UUID, val invoiceNumber: String, val currency: String, val netProceeds: String,
    val receivable: String, val allocated: String, val outstanding: String,
)
data class AssetAccountingChoice(
    val id: UUID, val code: String, val name: String, val ownership: String, val nextAction: String?,
    val gross: String?, val accumulated: String?, val residual: String?, val currency: String?, val retiredOn: String?,
    val sale: AssetSaleSource?,
)
data class AssetAccountingRow(
    val id: UUID, val assetCode: String, val assetName: String, val ownership: String, val action: String,
    val effectiveOn: String, val documentReference: String, val reason: String,
    val currency: String, val gross: String, val accumulated: String, val amount: String?,
    val residual: String?, val source: String?, val cost: String, val contra: String, val expense: String,
    val retirementExpense: String, val state: String, val canPost: Boolean, val journalId: UUID?,
    val assetId: UUID, val originalDepreciationId: UUID?, val canRequestDepreciationReversal: Boolean,
    val openingContraLine: Int?, val openingAccumulated: String?,
    val sale: AssetSaleSource?, val saleGainAccount: String?, val saleNetResult: String?,
)
data class AssetAccountingPage(
    val canPrepare: Boolean, val assets: List<AssetAccountingChoice>, val costSources: List<AssetAccountingCostSource>,
    val accounts: List<SupplierClaimAccount>, val periods: List<SupplierCreditPeriod>, val rows: List<AssetAccountingRow>,
    val openingContraSources: List<AssetOpeningContraSource>,
)
data class AssetCapitalizationTreatment(
    val sourceKind: AssetCostSourceKind, val journalId: UUID, val sourceLine: Int,
    val costAccountId: UUID, val contraAccountId: UUID, val depreciationAccountId: UUID, val retirementAccountId: UUID,
    val residualAmount: String, val openingGrossAmount: String? = null,
    val openingContraLine: Int? = null, val openingAccumulatedAmount: String? = null,
)
data class AssetSaleTreatment(val journalId: UUID, val gainAccountId: UUID)
data class AssetAccountingDraft(
    val operationId: UUID, val assetId: UUID, val periodId: UUID, val action: AssetAccountingAction,
    val effectiveOn: LocalDate, val documentReference: String, val reason: String,
    val capitalization: AssetCapitalizationTreatment? = null, val depreciationAmount: String? = null,
    val originalDepreciationId: UUID? = null, val sale: AssetSaleTreatment? = null,
)
data class PostAssetAccounting(val operationId: UUID)
internal data class AssetReviewBinding(val version: Int, val id: UUID, val bindingVersion: Long)
internal data class AssetReviewSubject(val ref: ApprovalSubjectRef, val preparer: UUID, val binding: AssetReviewBinding)

@Component
class AssetAccountingReviewSource(
    private val jdbc: JdbcTemplate,
    private val desk: FinanceAccountingDeskService,
    private val approvals: ApprovalPersistencePort,
    private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun binding(org: UUID, actor: UUID): AssetReviewBinding? {
        val now = clock.instant()
        val policy = approvals.loadActivePolicy(org, ASSET_POLICY, now)?.takeIf {
            it.organizationId == org && it.approvalRequired && it.mode == ApprovalPolicyMode.SINGLE &&
                it.authorityKey == ASSET_REVIEWER
        } ?: return null
        val reviewer = approvals.resolveCurrentAuthority(org, ASSET_REVIEWER, now)?.takeIf {
            it.organizationId == org && it.authorityKey == ASSET_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != actor && approvals.isActiveOrganizationMember(org, it.principalId, now)
        } ?: return null
        return AssetReviewBinding(policy.versionNumber, reviewer.id, reviewer.version)
    }

    internal fun loadSubject(org: UUID, id: UUID) = jdbc.query("""
        SELECT prepared_by,policy_version,reviewer_binding_id,reviewer_binding_version
        FROM finance_asset_accounting_proposal WHERE organization_id=? AND id=?
    """.trimIndent(), { r,_ ->
        AssetReviewSubject(ApprovalSubjectRef(org,ASSET_ACCOUNTING,id,1),r.getObject(1,UUID::class.java),
            AssetReviewBinding(r.getInt(2),r.getObject(3,UUID::class.java),r.getLong(4)))
    },org,id).singleOrNull()

    override fun supports(subjectType: String) = subjectType == ASSET_ACCOUNTING

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val row = loadSubject(subject.organizationId,subject.subjectId)?.takeIf { it.ref==subject } ?: return false
        if (binding(subject.organizationId,row.preparer)!=row.binding) return false
        try {
            desk.authorize(row.preparer,subject.organizationId,true)
        } catch (_: ProductApiException) {
            return false
        }
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        return jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM finance_asset_accounting_ready r
            JOIN finance_gl_period f ON f.organization_id=r.organization_id AND f.id=r.period_id
            WHERE r.organization_id=? AND r.proposal_id=? AND r.opened_at<=?
                AND r.effective_on<=? AND ? BETWEEN f.date_start AND f.date_end)
        """.trimIndent(),Boolean::class.java,subject.organizationId,subject.subjectId,now,now.toLocalDate(),now.toLocalDate()) == true
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor!=context.requesterUserId && context.policyKey==ASSET_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId,context.subjectType,context.subjectId,context.subjectVersion))

}

@Service
class FinanceAssetAccounting(
    private val jdbc: JdbcTemplate,
    private val desk: FinanceAccountingDeskService,
    private val posting: FinanceSupplierCreditPosting,
    private val source: AssetAccountingReviewSource,
    private val engine: ApprovalEngineService,
    private val approvals: ApprovalPersistencePort,
    private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun page(actor: UUID, org: UUID, query: String, sourceQuery: String): AssetAccountingPage {
        desk.authorize(actor,org,true)
        val filter = query.trim().takeIf { it.length<=100 } ?: staleAssetAccounting()
        val sourceFilter = sourceQuery.trim().takeIf { it.length<=100 } ?: staleAssetAccounting()
        val periods = posting.periods(org)
        val assets = jdbc.query("""
            SELECT a.id,a.asset_code,coalesce(a.display_name,a.asset_code),a.ownership_type_code,
                CASE WHEN b.id IS NULL AND a.lifecycle_state IN('ACTIVE','RETIREMENT_REQUESTED') THEN 'CAPITALIZE'
                     WHEN b.id IS NOT NULL AND NOT b.derecognized AND a.lifecycle_state IN('ACTIVE','RETIREMENT_REQUESTED')
                         AND b.gross_amount>b.residual_amount+b.accumulated THEN 'DEPRECIATE'
                     WHEN b.id IS NOT NULL AND NOT b.derecognized AND a.lifecycle_state='RETIRED' AND ro.result='RETIRED'
                         THEN CASE WHEN req.proposed_disposition IN('SCRAP','WRITE_OFF') THEN 'DERECOGNIZE'
                                   WHEN req.proposed_disposition='SALE' THEN 'SALE_RETIREMENT' END END,
                b.gross_amount,b.accumulated,b.residual_amount,b.currency,(ro.recorded_at AT TIME ZONE 'UTC')::date,
                ro.finance_sale_journal_id
            FROM asset a
            LEFT JOIN finance_asset_accounting_basis b ON b.organization_id=a.organization_id AND b.asset_id=a.id
            LEFT JOIN asset_retirement_outcome ro ON ro.organization_id=a.organization_id AND ro.asset_id=a.id AND ro.result='RETIRED'
            LEFT JOIN asset_retirement_request req ON req.organization_id=a.organization_id AND req.id=ro.request_id
            WHERE a.organization_id=? AND strpos(lower(concat_ws(' ',a.asset_code,a.display_name)),lower(?))>0
            ORDER BY a.asset_code,a.id LIMIT 50
        """.trimIndent(), { r,_ -> AssetAccountingChoice(r.getObject(1,UUID::class.java),r.getString(2),r.getString(3),r.getString(4),
            r.getString(5),r.getBigDecimal(6)?.toPlainString(),r.getBigDecimal(7)?.toPlainString(),r.getBigDecimal(8)?.toPlainString(),
            r.getString(9)?.trim(),r.getString(10),null) to r.getObject(11,UUID::class.java) },org,filter)
            .map { (asset,journal) ->
                val sale = journal?.takeIf { asset.nextAction=="SALE_RETIREMENT" }?.let { saleSource(org,it) }
                asset.copy(sale=sale?.takeIf { it.currency==asset.currency })
            }
        val sources = jdbc.query("""
            SELECT x.source_kind,x.journal_id,x.line_number,x.gl_account_id,
                coalesce(p.invoice_number,o.source_reference),x.amount-coalesce(allocated.amount,0),
                x.currency,(x.posted_at AT TIME ZONE 'UTC')::date
            FROM finance_asset_cost_source x
            LEFT JOIN finance_payable_candidate p ON x.source_kind='AP' AND p.organization_id=x.organization_id AND p.id=x.source_id
            LEFT JOIN finance_gl_opening_journal o ON x.source_kind='OPENING' AND o.organization_id=x.organization_id AND o.id=x.source_id
            LEFT JOIN finance_asset_accounting_basis b ON b.organization_id=x.organization_id AND x.source_kind='AP'
                AND (b.source_kind,b.source_journal_id,b.source_line_number)=(x.source_kind,x.journal_id,x.line_number)
            LEFT JOIN finance_asset_opening_allocation allocated ON allocated.organization_id=x.organization_id
                AND allocated.journal_id=x.journal_id AND allocated.line_number=x.line_number AND allocated.side='DEBIT'
                AND x.source_kind='OPENING'
            WHERE x.organization_id=? AND b.id IS NULL AND x.amount>coalesce(allocated.amount,0)
                AND strpos(lower(coalesce(p.invoice_number,o.source_reference)),lower(?))>0
            ORDER BY x.posted_at DESC,x.journal_id,x.line_number LIMIT 50
        """.trimIndent(), { r,_ -> AssetAccountingCostSource(r.getString(1),r.getObject(2,UUID::class.java),r.getInt(3),
            r.getObject(4,UUID::class.java),r.getString(5),r.getBigDecimal(6).toPlainString(),r.getString(7).trim(),r.getString(8)) },org,sourceFilter)
        val openingJournals = sources.filter { it.kind=="OPENING" }.map { it.journalId }.distinct()
        val openingContra = openingJournals.flatMap { journal ->
            jdbc.query("""
                SELECT x.line_number,x.gl_account_id,x.amount-coalesce(a.amount,0),x.currency
                FROM finance_asset_opening_contra_source x
                LEFT JOIN finance_asset_opening_allocation a ON a.organization_id=x.organization_id
                    AND a.journal_id=x.journal_id AND a.line_number=x.line_number AND a.side='CREDIT'
                WHERE x.organization_id=? AND x.journal_id=? AND x.amount>coalesce(a.amount,0)
                ORDER BY x.line_number
            """.trimIndent(), { r,_ ->
                AssetOpeningContraSource(journal,r.getInt(1),r.getObject(2,UUID::class.java),
                    r.getBigDecimal(3).toPlainString(),r.getString(4).trim())
            },org,journal)
        }
        val accounts = jdbc.query("""
            SELECT id,account_code,account_name,account_kind,currency FROM finance_gl_account
            WHERE organization_id=? AND state='APPROVED' AND account_kind IN('EXPENSE','ACCUMULATED_DEPRECIATION','OTHER_INCOME')
            ORDER BY account_code,id
        """.trimIndent(),{ r,_ -> SupplierClaimAccount(r.getObject(1,UUID::class.java),r.getString(2),r.getString(3),r.getString(4),r.getString(5)?.trim()) },org)
        val proposals = jdbc.query("""
            SELECT p.id FROM finance_asset_accounting_proposal p JOIN asset a ON a.organization_id=p.organization_id AND a.id=p.asset_id
            WHERE p.organization_id=? AND strpos(lower(concat_ws(' ',a.asset_code,a.display_name) || ' ' || p.document_reference),lower(?))>0
            ORDER BY p.prepared_at DESC,p.id LIMIT 50
        """.trimIndent(), { r,_ -> r.getObject(1,UUID::class.java) },org,filter)
        val operator = posting.canOperate(actor,org)
        return AssetAccountingPage(periods.isNotEmpty() && source.binding(org,actor)!=null,assets,sources,accounts,periods,
            proposals.map { detail(actor,org,it,operator) },openingContra)
    }

    @Transactional(readOnly = true)
    fun postedSource(actor: UUID, org: UUID, proposal: UUID): AssetAccountingRow {
        desk.authorize(actor,org,true)
        return detail(actor,org,proposal,false).takeIf { it.state=="POSTED" } ?: unavailableAssetAccounting()
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): AssetAccountingRow {
        val request = approvals.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType==ASSET_ACCOUNTING && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: unavailableAssetAccounting()
        reads.one(actor,approval)
        if (!source.isCurrent(ApprovalSubjectRef(request.organizationId,request.subjectType,request.subjectId,request.subjectVersion))) {
            staleAssetAccounting()
        }
        return detail(actor,request.organizationId,request.subjectId,false)
    }

    @Transactional
    fun prepare(actor: UUID, org: UUID, input: AssetAccountingDraft, correlation: String): AssetAccountingRow {
        desk.authorize(actor,org,true)
        val id = assetAccountingId("finance-asset-accounting:${input.operationId}")
        val reference = assetDocument(input.documentReference,3,180)
        val reason = assetDocument(input.reason,8,500)
        val treatment = input.capitalization
        if ((input.action==AssetAccountingAction.CAPITALIZE)!=(treatment!=null) ||
            (input.action==AssetAccountingAction.DEPRECIATE)!=(input.depreciationAmount!=null) ||
            (input.action==AssetAccountingAction.DEPR_REVERSAL)!=(input.originalDepreciationId!=null) ||
            (input.action==AssetAccountingAction.SALE_RETIREMENT)!=(input.sale!=null)) staleAssetAccounting()
        val residual = treatment?.let { assetAmount(it.residualAmount) }
        val depreciation = input.depreciationAmount?.let { assetAmount(it) }
        val openingGross = treatment?.openingGrossAmount?.let { assetAmount(it) }
        val openingAccumulated = treatment?.openingAccumulatedAmount?.let { assetAmount(it) }
        if ((treatment?.openingContraLine!=null)!=(openingAccumulated!=null) ||
            openingGross!=null && treatment.sourceKind!=AssetCostSourceKind.OPENING ||
            openingAccumulated!=null && openingGross==null) staleAssetAccounting()
        write(actor,id,input.operationId,"FINANCE_ASSET_ACCOUNTING_REQUESTED","$org|$input",correlation) {
            val configured = source.binding(org,actor) ?: unavailableAssetAccounting()
            jdbc.update("""
                INSERT INTO finance_asset_accounting_proposal(
                    id,organization_id,operation_id,asset_id,period_id,action,effective_on,source_kind,source_journal_id,source_line_number,
                    cost_account_id,contra_account_id,depreciation_account_id,retirement_account_id,residual_amount,depreciation_amount,
                    document_reference,reason,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at,original_depreciation_id,
                    opening_gross_amount,opening_contra_line_number,opening_accumulated_amount,sale_journal_id,sale_gain_account_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),id,org,input.operationId,input.assetId,input.periodId,input.action.name,input.effectiveOn,treatment?.sourceKind?.name,
                treatment?.journalId,treatment?.sourceLine,treatment?.costAccountId,treatment?.contraAccountId,treatment?.depreciationAccountId,
                treatment?.retirementAccountId,residual,depreciation,reference,reason,configured.version,configured.id,configured.bindingVersion,actor,
                clock.instant().atOffset(ZoneOffset.UTC),input.originalDepreciationId,openingGross,treatment?.openingContraLine,openingAccumulated,
                input.sale?.journalId,input.sale?.gainAccountId)
            val ref = ApprovalSubjectRef(org,ASSET_ACCOUNTING,id,1)
            if (!source.isCurrent(ref)) staleAssetAccounting()
            val result = engine.requestException(actor,assetAccountingId("finance-asset-accounting-review:$id"),ref,ASSET_POLICY,
                ASSET_POLICY,null,correlation,allowAuthorityBypass=false)
            if (result.state!=ApprovalRequestState.PENDING || result.approvalRequestId==null || result.policyVersion!=configured.version) {
                staleAssetAccounting()
            }
        }
        return detail(actor,org,id,false)
    }

    @Transactional
    fun post(actor: UUID, org: UUID, id: UUID, input: PostAssetAccounting, correlation: String): AssetAccountingRow {
        desk.authorize(actor,org,true)
        if (!posting.canOperate(actor,org)) unavailableAssetAccounting()
        val journal = assetAccountingId("finance-asset-accounting-post:${input.operationId}")
        write(actor,id,input.operationId,"FINANCE_ASSET_ACCOUNTING_POSTED","$org|$id|$input",correlation) {
            val row = source.loadSubject(org,id) ?: unavailableAssetAccounting()
            val approval = engine.subjectStatus(row.ref,ASSET_POLICY)
            if (!postable(actor,row,approval?.approvalRequestId,approval?.state)) staleAssetAccounting()
            jdbc.update("""
                INSERT INTO finance_asset_accounting_posted(id,organization_id,operation_id,proposal_id,approval_request_id,posted_by,posted_at,correlation_id)
                VALUES(?,?,?,?,?,?,?,?)
            """.trimIndent(),journal,org,input.operationId,id,approval?.approvalRequestId,actor,clock.instant().atOffset(ZoneOffset.UTC),correlation)
        }
        return detail(actor,org,id,false).takeIf { it.journalId==journal } ?: staleAssetAccounting()
    }

    private fun postable(actor: UUID, row: AssetReviewSubject, approval: UUID?, state: ApprovalRequestState?): Boolean =
        approval!=null && state==ApprovalRequestState.APPROVED && row.preparer!=actor && source.isCurrent(row.ref) &&
            jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM approval_decision WHERE approval_request_id=? AND subject_version=1
                    AND decision='APPROVE' AND actor_user_id<>?)
            """.trimIndent(),Boolean::class.java,approval,actor)==true

    private fun detail(actor: UUID, org: UUID, id: UUID, operator: Boolean): AssetAccountingRow {
        val review = source.loadSubject(org,id) ?: unavailableAssetAccounting()
        val approval = engine.subjectStatus(review.ref,ASSET_POLICY)
        return jdbc.query("""
            SELECT a.asset_code,coalesce(a.display_name,a.asset_code),a.ownership_type_code,p.action,p.effective_on,p.document_reference,p.reason,
              coalesce(j.currency,b.currency,source.currency),coalesce(j.gross_amount,b.gross_amount,p.opening_gross_amount,source.amount),
              coalesce(j.accumulated_amount,p.opening_accumulated_amount,b.accumulated,0),
              CASE p.action WHEN 'DEPRECIATE' THEN p.depreciation_amount WHEN 'DEPR_REVERSAL' THEN original.depreciation_amount WHEN 'DERECOGNIZE'
                THEN coalesce(j.gross_amount,b.gross_amount)-coalesce(j.accumulated_amount,b.accumulated) END,
              coalesce(p.residual_amount,b.residual_amount),
              coalesce(p.source_kind,b.source_kind) || ' ' ||
                  coalesce(invoice.invoice_number,opening.source_reference,coalesce(p.source_journal_id,b.source_journal_id)::text) ||
                  ' / ' || coalesce(p.source_line_number,b.source_line_number),
              cost.account_code || ' ' || cost.account_name,contra.account_code || ' ' || contra.account_name,
              dep.account_code || ' ' || dep.account_name,ret.account_code || ' ' || ret.account_name,j.id,
              p.asset_id,p.original_depreciation_id,
              p.action='DEPRECIATE' AND j.id IS NOT NULL AND NOT b.derecognized AND
                  a.lifecycle_state IN ('ACTIVE','RETIREMENT_REQUESTED') AND NOT EXISTS(
                  SELECT 1 FROM finance_asset_accounting_history correction
                  WHERE correction.organization_id=p.organization_id AND correction.original_depreciation_id=j.id),
              p.opening_contra_line_number,p.opening_accumulated_amount,p.sale_journal_id,gain.account_code || ' ' || gain.account_name
            FROM finance_asset_accounting_proposal p
            JOIN asset a ON a.organization_id=p.organization_id AND a.id=p.asset_id
            LEFT JOIN finance_asset_accounting_posted j ON j.organization_id=p.organization_id AND j.proposal_id=p.id
            LEFT JOIN finance_asset_accounting_basis b ON b.organization_id=p.organization_id AND b.asset_id=p.asset_id
            LEFT JOIN finance_asset_accounting_history original ON original.organization_id=p.organization_id
                AND original.asset_id=p.asset_id AND original.id=p.original_depreciation_id AND original.action='DEPRECIATE'
            LEFT JOIN finance_asset_cost_source source ON source.organization_id=p.organization_id AND
              (source.source_kind,source.journal_id,source.line_number)=(p.source_kind,p.source_journal_id,p.source_line_number)
            LEFT JOIN finance_ap_posted_journal payable ON coalesce(p.source_kind,b.source_kind)='AP'
                AND payable.organization_id=p.organization_id AND payable.id=coalesce(p.source_journal_id,b.source_journal_id)
            LEFT JOIN finance_payable_candidate invoice ON invoice.organization_id=payable.organization_id AND invoice.id=payable.payable_candidate_id
            LEFT JOIN finance_gl_opening_journal opening ON coalesce(p.source_kind,b.source_kind)='OPENING'
                AND opening.organization_id=p.organization_id AND opening.id=coalesce(p.source_journal_id,b.source_journal_id)
            JOIN finance_gl_account cost ON cost.organization_id=p.organization_id AND cost.id=coalesce(p.cost_account_id,b.cost_account_id)
            JOIN finance_gl_account contra ON contra.organization_id=p.organization_id AND contra.id=coalesce(p.contra_account_id,b.contra_account_id)
            JOIN finance_gl_account dep ON dep.organization_id=p.organization_id AND dep.id=coalesce(p.depreciation_account_id,b.depreciation_account_id)
            JOIN finance_gl_account ret ON ret.organization_id=p.organization_id AND ret.id=coalesce(p.retirement_account_id,b.retirement_account_id)
            LEFT JOIN finance_gl_account gain ON gain.organization_id=p.organization_id AND gain.id=p.sale_gain_account_id
            WHERE p.organization_id=? AND p.id=?
        """.trimIndent(),{ r,_ ->
            val journal = r.getObject(18,UUID::class.java)
            AssetAccountingRow(id,r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),
                r.getString(8)?.trim().orEmpty(),r.getBigDecimal(9)?.toPlainString().orEmpty(),r.getBigDecimal(10).toPlainString(),
                r.getBigDecimal(11)?.toPlainString(),r.getBigDecimal(12)?.toPlainString(),r.getString(13),r.getString(14),r.getString(15),
                r.getString(16),r.getString(17),if(journal!=null) "POSTED" else approval?.state?.name ?: "UNAVAILABLE",
                journal==null && operator && postable(actor,review,approval?.approvalRequestId,approval?.state),journal,
                r.getObject(19,UUID::class.java),r.getObject(20,UUID::class.java),r.getBoolean(21),
                r.getObject(22,Int::class.javaObjectType),r.getBigDecimal(23)?.toPlainString(),
                null,r.getString(25),null) to r.getObject(24,UUID::class.java)
        },org,id).singleOrNull()?.let { (row,saleJournal) ->
            val sale = saleJournal?.let { saleSource(org,it) }
            val result = sale?.let { BigDecimal(it.netProceeds)-BigDecimal(row.gross)+BigDecimal(row.accumulated) }
            row.copy(sale=sale,saleNetResult=result?.toPlainString())
        } ?: unavailableAssetAccounting()
    }

    private fun saleSource(org: UUID, journal: UUID): AssetSaleSource? =
        jdbc.query("""
            SELECT s.invoice_number,s.currency,s.net_proceeds,s.gross_amount,b.allocated_amount,b.outstanding_amount
            FROM finance_asset_sale_proceeds s
            JOIN finance_ap_ar_source_balance b ON b.organization_id=s.organization_id AND b.journal_id=s.id AND b.source_kind='AR'
            WHERE s.organization_id=? AND s.id=?
        """.trimIndent(), { r,_ ->
            AssetSaleSource(journal,r.getString(1),r.getString(2).trim(),r.getBigDecimal(3).toPlainString(),
                r.getBigDecimal(4).toPlainString(),r.getBigDecimal(5).toPlainString(),r.getBigDecimal(6).toPlainString())
        },org,journal).singleOrNull()

    private fun write(actor: UUID, id: UUID, operation: UUID, action: String, fingerprint: String, correlation: String, change: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,ASSET_ACCOUNTING,id,
                IdempotencyKeyContract.fingerprint(fingerprint),correlation)) {
                change()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=ASSET_ACCOUNTING,
                    targetId=id,occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            staleAssetAccounting()
        }
    }
}

@RestController
class FinanceAssetAccountingController(private val service: FinanceAssetAccounting) {
    @GetMapping("/v1/finance/organizations/{org}/fixed-asset-accounting")
    fun page(http: HttpServletRequest,@PathVariable org: UUID,@RequestParam(defaultValue="") q: String,
        @RequestParam(defaultValue="") source: String) =
        assetNoStore(service.page(assetActor(http),org,q,source))

    @GetMapping("/v1/finance/organizations/{org}/fixed-asset-accounting/{proposal}")
    fun postedSource(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable proposal: UUID) =
        assetNoStore(service.postedSource(assetActor(http),org,proposal))

    @PostMapping("/v1/finance/organizations/{org}/fixed-asset-accounting")
    fun prepare(http: HttpServletRequest,@PathVariable org: UUID,@RequestBody input: AssetAccountingDraft) =
        assetNoStore(service.prepare(assetActor(http),org,input,assetCorrelation(http,input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/fixed-asset-accounting/{proposal}/post")
    fun post(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable proposal: UUID,@RequestBody input: PostAssetAccounting) =
        assetNoStore(service.post(assetActor(http),org,proposal,input,assetCorrelation(http,input.operationId)))

    @GetMapping("/v1/finance/fixed-asset-accounting-reviews/{approval}")
    fun review(http: HttpServletRequest,@PathVariable approval: UUID) = assetNoStore(service.review(assetActor(http),approval))

    private fun assetActor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun assetCorrelation(http: HttpServletRequest, operation: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey,operation)
    }.correlationId
    private fun <T> assetNoStore(body: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)
}

private fun assetAccountingId(text: String) = UUID.nameUUIDFromBytes(text.encodeToByteArray())
private fun assetDocument(text: String,minimum: Int,maximum: Int) =
    text.trim().takeIf { it.length in minimum..maximum && it.none(Char::isISOControl) } ?: staleAssetAccounting()
private fun assetAmount(text: String): BigDecimal =
    text.trim().takeIf { it.matches(Regex("[0-9]{1,18}(\\.[0-9]{1,6})?")) }?.toBigDecimalOrNull() ?: staleAssetAccounting()
private fun unavailableAssetAccounting(): Nothing =
    throw ProductApiException("ASSET_ACCOUNTING_UNAVAILABLE","Authorized fixed asset accounting action required.",HttpStatus.NOT_FOUND)
private fun staleAssetAccounting(): Nothing =
    throw ProductApiException("ASSET_ACCOUNTING_STALE","Check the posted cost source, approved treatment, asset and open period.",HttpStatus.CONFLICT)
