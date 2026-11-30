package com.hiltech.server.finance

import com.hiltech.server.approval.*
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.identity.IdentitySessionService
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.currentOperationalAuthority
import com.hiltech.server.platform.*
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.env.Environment
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.annotation.Isolation
import org.springframework.web.bind.annotation.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

internal const val STOCKTAKE_POSTING_SUBJECT="FINANCE_STOCKTAKE_POSTING"
private const val ROUTE="hiltech.finance.stocktake-posting"
private fun stocktakeShortageDenied():Nothing=throw ProductApiException("FINANCE_STOCKTAKE_POSTING_UNAVAILABLE",
    "Current stocktake shortage source and assigned finance authority are required.",HttpStatus.NOT_FOUND)
private fun stocktakeShortageChanged():Nothing=throw ProductApiException("FINANCE_STOCKTAKE_POSTING_CHANGED",
    "The current shortage cost, approved accounts, review policy or accounting period changed.",HttpStatus.CONFLICT)
internal fun stocktakeShortageReferenceValid(ref:String)=ref.length in 8..240&&ref==ref.trim()&&ref.none{it.code<32||it.code==127}

// V0159 operator entrypoint for proven shortages only. Surplus requires a
// separate restricted evidence workflow. The single registered version source
// delegates positive proposals to their own exact-proof resolver.
data class StocktakeShortageBasis(val organizationId:UUID,val adjustmentId:UUID,val movementId:UUID,val flowId:UUID,
    val physicalApprovalId:UUID,val stockItemId:UUID,val storageLocationId:UUID,val appliedBy:UUID,
    val rootJournalId:UUID,val itemCode:String,val itemName:String,val expectedQuantity:String,val countedQuantity:String,
    val deltaQuantity:String,val unit:String,val amount:String,val currency:String,val inventoryAccountId:UUID,
    val inventoryAccountName:String,val occurredOn:String,val sourceReference:String)
data class StocktakeShortageProposal(val id:UUID,val basis:StocktakeShortageBasis,val periodId:UUID,
    val expenseAccountId:UUID,val expenseAccountName:String,val treatmentReference:String,val preparedBy:UUID,
    val subjectVersion:Long,val policyKey:String,val policyVersion:Int)
data class StocktakeShortageBinding(val policyKey:String,val policyVersion:Int,val reviewerId:UUID,val reviewerVersion:Long)
data class StocktakeShortagePrepare(val operationId:UUID,val basis:StocktakeShortageBasis,val periodId:UUID,
    val expenseAccountId:UUID,val treatmentReference:String)
data class StocktakeShortageReviewCommand(val operationId:UUID)
data class StocktakeShortageWork(val basis:StocktakeShortageBasis,val period:FinanceDeskPeriod?,
    val expenseChoices:List<FinanceSettlementAccountChoice>,val hasMoreExpenseChoices:Boolean,
    val proposal:StocktakeShortageProposal?,val state:String,val approvalRequestId:UUID?,val journalId:UUID?)
data class StocktakeShortageReviewDetail(val approvalRequestId:UUID,val proposal:StocktakeShortageProposal)

internal fun stocktakeShortageVersion(b:StocktakeShortageBasis,id:UUID,period:UUID,expense:UUID,reference:String,
    preparer:UUID,policy:StocktakeShortageBinding):Long {
    val fields=listOf("HILTECH_STOCKTAKE_SHORTAGE_V1",id,b.organizationId,b.adjustmentId,b.movementId,b.flowId,
        b.physicalApprovalId,b.stockItemId,b.storageLocationId,b.appliedBy,b.rootJournalId,b.expectedQuantity,b.countedQuantity,
        b.deltaQuantity,b.unit,b.amount,b.currency,b.inventoryAccountId,b.occurredOn,b.sourceReference,
        period,expense,reference,preparer,policy.policyKey,policy.policyVersion,policy.reviewerId,policy.reviewerVersion)
    val material=fields.joinToString(""){val s=it.toString();s.length.toString()+":"+s}
    return (ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8)),0,8).long and Long.MAX_VALUE).coerceAtLeast(1L)
}

@Component
class FinanceStocktakeShortageSubject @org.springframework.beans.factory.annotation.Autowired constructor(
    private val jdbc:JdbcTemplate,private val approvals:ApprovalPersistencePort,private val environment:Environment,
    private val clock:Clock,private val operationalAuthority:OperationalAuthorityPort?=null,
    private val surplusProvider:org.springframework.beans.factory.ObjectProvider<FinanceStocktakeSurplusSubject>?=null):ApprovalSubjectVersionSource {
    private fun enabled()=environment.getProperty(ROUTE+".enabled",Boolean::class.java,false)&&
        environment.getProperty("hiltech.finance.ap-posting.enabled",Boolean::class.java,false)
    fun allowed(actor:UUID,org:UUID,operator:Boolean):Boolean{
        if(!enabled())return false
        val suffix=if(operator)".operator-authority-key" else ".preparer-authority-key"
        // This optional route is not part of the closed operational responsibility
        // catalog. Require its explicitly configured, current company binding in
        // addition to the canonical AP responsibility; never use a default role.
        val explicitKey=environment.getProperty(ROUTE+suffix)?.trim()
            ?.takeIf{it.matches(Regex("[A-Z][A-Z0-9_]{2,79}"))}?:return false
        val now=clock.instant()
        if(!approvals.isActiveOrganizationMember(org,actor,now))return false
        val binding=approvals.resolveCurrentAuthority(org,explicitKey,now)?:return false
        if(binding.organizationId!=org||binding.authorityKey!=explicitKey||
            !approvals.actorMatchesAuthority(actor,binding,now))return false
        val canonical="hiltech.finance.ap-posting"+suffix
        return currentOperationalAuthority(operationalAuthority,approvals,actor,org,canonical,
            environment.getProperty(canonical),now)!=null
    }
    fun binding(org:UUID,preparer:UUID):StocktakeShortageBinding?{
        if(!allowed(preparer,org,false))return null
        val key=environment.getProperty(ROUTE+".policy-key")?.trim()?.takeIf{it.matches(Regex("[A-Z][A-Z0-9_]{2,79}"))}?:return null
        val now=clock.instant()
        val p=approvals.loadActivePolicy(org,key,now)?.takeIf{it.organizationId==org&&it.policyKey==key&&
            it.approvalRequired&&it.mode==ApprovalPolicyMode.SINGLE&&!it.authorityKey.isNullOrBlank()}?:return null
        val a=approvals.resolveCurrentAuthority(org,p.authorityKey!!,now)?:return null
        if(a.organizationId!=org||approvals.actorMatchesAuthority(preparer,a,now))return null
        return StocktakeShortageBinding(key,p.versionNumber,a.id,a.version)
    }
    private fun basisRow(r:ResultSet):StocktakeShortageBasis {
        fun id(col:String)=r.getObject(col,UUID::class.java)
        fun amount(col:String)=r.getBigDecimal(col).stripTrailingZeros().toPlainString()
        return StocktakeShortageBasis(id("organization_id"),id("adjustment_id"),id("movement_id"),id("flow_id"),
            id("physical_approval_id"),id("stock_item_id"),id("storage_location_id"),id("applied_by"),
            id("root_journal_id"),r.getString("item_code"),r.getString("item_name"),amount("expected_quantity"),
            amount("counted_quantity"),amount("delta_quantity"),r.getString("unit_code"),amount("amount"),
            r.getString("currency").trim(),id("inventory_account_id"),r.getString("inventory_name"),
            r.getTimestamp("occurred_at").toInstant().atOffset(ZoneOffset.UTC).toLocalDate().toString(),r.getString("authorization_reference"))
    }
    fun basis(org:UUID,adjustment:UUID):StocktakeShortageBasis?=jdbc.query("""
        SELECT a.*,a.approval_request_id AS physical_approval_id,f.id AS flow_id,f.root_journal_id,
          f.amount,f.currency,f.inventory_account_id,f.authorization_reference,i.item_code,i.name AS item_name,
          g.account_name AS inventory_name
        FROM finance_stocktake_applied_adjustment a
        JOIN finance_stock_cost_flow_current f ON f.organization_id=a.organization_id AND f.movement_id=a.movement_id
          AND f.quantity=abs(a.delta_quantity)
        JOIN stock_item i ON i.organization_id=a.organization_id AND i.id=a.stock_item_id
        JOIN finance_gl_account g ON g.organization_id=a.organization_id AND g.id=f.inventory_account_id
          AND g.state='APPROVED' AND g.account_kind='INVENTORY_ASSET' AND (g.currency IS NULL OR g.currency=f.currency)
        WHERE a.organization_id=? AND a.adjustment_id=? AND a.delta_quantity<0 AND f.amount>0
    """.trimIndent(),{r,_->basisRow(r)},org,adjustment).singleOrNull()
    fun proposal(org:UUID,id:UUID):StocktakeShortageProposal? {
        val adjustment=jdbc.query("""
            SELECT adjustment_id FROM finance_stocktake_posting_proposal_current
            WHERE organization_id=? AND id=? AND delta_quantity<0
        """.trimIndent(),{r,_->r.getObject(1,UUID::class.java)},org,id).singleOrNull()?:return null
        val b=basis(org,adjustment)?:return null
        return jdbc.query("""
            SELECT p.*,e.account_name AS expense_name
            FROM finance_stocktake_posting_proposal_current p
            JOIN finance_gl_account e ON e.organization_id=p.organization_id AND e.id=p.counterpart_account_id
            WHERE p.organization_id=? AND p.id=? AND p.adjustment_id=? AND p.cost_flow_id=? AND p.movement_id=?
              AND p.delta_quantity=? AND p.amount=? AND p.currency=? AND p.inventory_account_id=?
              AND p.valuation_reference=?
        """.trimIndent(),{r,_->StocktakeShortageProposal(r.getObject("id",UUID::class.java),b,
            r.getObject("period_id",UUID::class.java),r.getObject("counterpart_account_id",UUID::class.java),r.getString("expense_name"),
            r.getString("treatment_reference"),r.getObject("prepared_by_user_id",UUID::class.java),
            r.getLong("subject_version"),r.getString("policy_key"),r.getInt("policy_version"))},org,id,adjustment,
            b.flowId,b.movementId,b.deltaQuantity.toBigDecimal(),b.amount.toBigDecimal(),b.currency,b.inventoryAccountId,b.sourceReference).singleOrNull()
    }
    fun current(org:UUID,id:UUID):StocktakeShortageProposal?{
        val p=proposal(org,id)?:return null
        val binding=binding(org,p.preparedBy)?:return null
        if(p.policyKey!=binding.policyKey||p.policyVersion!=binding.policyVersion||
            p.subjectVersion!=stocktakeShortageVersion(p.basis,p.id,p.periodId,p.expenseAccountId,p.treatmentReference,p.preparedBy,binding))return null
        if(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM finance_settlement_gl_journal WHERE organization_id=? AND source_type='STOCKTAKE_ADJUSTMENT' AND source_id=?)",Boolean::class.java,org,id)==true)return null
        return p
    }
    override fun supports(subjectType:String)=subjectType==STOCKTAKE_POSTING_SUBJECT
    override fun isCurrent(subject:ApprovalSubjectRef)=supports(subject.subjectType)&&
        (current(subject.organizationId,subject.subjectId)?.subjectVersion
            ?:surplusProvider?.ifAvailable?.current(subject.organizationId,subject.subjectId)?.subjectVersion)==subject.subjectVersion
}

@Service
class FinanceStocktakeShortageService(private val jdbc:JdbcTemplate,private val subject:FinanceStocktakeShortageSubject,
    private val approvals:ApprovalPersistencePort,private val engine:ApprovalEngineService,private val read:ApprovalReadService,
    private val commands:IdempotentCommandExecutor,private val audit:AuditEventWriter,private val clock:Clock) {
    private val ledger=FinanceSettlementLedgerStore(jdbc)
    private fun period(org:UUID,b:StocktakeShortageBasis):FinanceDeskPeriod?=
        ledger.period(org,LocalDate.ofInstant(clock.instant(),ZoneOffset.UTC))?.takeIf{b.occurredOn>=it.dateStart&&b.occurredOn<=it.dateEnd}
    private fun requirePrepare(actor:UUID,org:UUID){
        if(!subject.allowed(actor,org,false))stocktakeShortageDenied()
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun work(actor:UUID,org:UUID,adjustment:UUID):StocktakeShortageWork {
        requirePrepare(actor,org)
        val b=subject.basis(org,adjustment)?:stocktakeShortageChanged()
        val existing=jdbc.query("SELECT id FROM finance_stocktake_posting_proposal WHERE organization_id=? AND adjustment_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,adjustment).singleOrNull()
        val journal=existing?.let{jdbc.query("SELECT id FROM finance_settlement_gl_journal WHERE organization_id=? AND source_type='STOCKTAKE_ADJUSTMENT' AND source_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,it).singleOrNull()}
        val proposal=existing?.let{subject.proposal(org,it)}
        val current=existing?.let{subject.current(org,it)}
        val state=current?.let{engine.subjectStatus(ApprovalSubjectRef(org,STOCKTAKE_POSTING_SUBJECT,it.id,it.subjectVersion),it.policyKey)}
        val status=when{
            journal!=null->"POSTED"
            existing!=null&&current==null->"STALE"
            state!=null->state.state.name
            current!=null->"PREPARED"
            b.appliedBy==actor||period(org,b)==null||subject.binding(org,actor)==null->"BLOCKED"
            else->"AVAILABLE"
        }
        val choices=if(status=="AVAILABLE")ledger.debitChoices(org,b.currency,"EXPENSE") else emptyList()
        return StocktakeShortageWork(b,period(org,b),choices.take(100),choices.size>100,proposal,status,state?.approvalRequestId,journal)
    }
    @Transactional
    fun prepare(actor:UUID,org:UUID,adjustment:UUID,input:StocktakeShortagePrepare,correlation:String):StocktakeShortageWork{
        requirePrepare(actor,org)
        if(input.basis.organizationId!=org||input.basis.adjustmentId!=adjustment||!stocktakeShortageReferenceValid(input.treatmentReference))stocktakeShortageChanged()
        val id=UUID.nameUUIDFromBytes(("finance-stocktake-shortages:"+input.operationId).toByteArray(Charsets.UTF_8))
        val fingerprint=IdempotencyKeyContract.fingerprint(listOf(org,adjustment,input.basis,input.periodId,input.expenseAccountId,input.treatmentReference)
            .joinToString(""){val s=it.toString();s.length.toString()+":"+s})
        try{
            commands.execute(IdempotentCommandSpec(input.operationId,actor,"FINANCE_STOCKTAKE_POSTING_PREPARED","FINANCE_STOCKTAKE_POSTING",
                id,fingerprint,correlation)){
                val b=subject.basis(org,adjustment)?:stocktakeShortageChanged()
                val p=period(org,b)?:stocktakeShortageChanged()
                val binding=subject.binding(org,actor)?:stocktakeShortageDenied()
                if(b!=input.basis||p.id!=input.periodId||b.appliedBy==actor)stocktakeShortageChanged()
                val version=stocktakeShortageVersion(b,id,p.id,input.expenseAccountId,input.treatmentReference,actor,binding)
                val now=clock.instant()
                check(jdbc.update("""INSERT INTO finance_stocktake_posting_proposal(id,operation_id,organization_id,adjustment_id,movement_id,
                    cost_flow_id,delta_quantity,amount,currency,period_id,inventory_account_id,counterpart_account_id,valuation_reference,
                    treatment_reference,subject_version,policy_key,policy_version,prepared_by_user_id,created_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                    id,input.operationId,org,adjustment,b.movementId,b.flowId,b.deltaQuantity.toBigDecimal(),b.amount.toBigDecimal(),b.currency,
                    p.id,b.inventoryAccountId,input.expenseAccountId,b.sourceReference,input.treatmentReference,version,
                    binding.policyKey,binding.policyVersion,actor,now.atOffset(ZoneOffset.UTC))==1)
                audit.append(AuditEventRecord(actorUserId=actor,action="FINANCE_STOCKTAKE_POSTING_PREPARED",targetType=STOCKTAKE_POSTING_SUBJECT,
                    targetId=id,previousStateRef=null,newStateRef="PREPARED",safeDiffJson="{}",occurredAt=now,correlationId=correlation,
                    reason="Exact stocktake shortage expense proposal; no GL posting or stock movement"))
                IdempotentCommandOutcome("FINANCE_STOCKTAKE_POSTING_PREPARED","""{"id":"$id"}""")
            }
        }catch(_:DataIntegrityViolationException){stocktakeShortageChanged()}
        val stored=jdbc.query("SELECT id FROM finance_stocktake_posting_proposal WHERE organization_id=? AND adjustment_id=? AND operation_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,adjustment,input.operationId).singleOrNull()
        if(stored!=id)stocktakeShortageChanged()
        return work(actor,org,adjustment)
    }
    fun requestReview(actor:UUID,org:UUID,id:UUID,input:StocktakeShortageReviewCommand,correlation:String):StocktakeShortageWork{
        requirePrepare(actor,org)
        val p=subject.current(org,id)?.takeIf{it.preparedBy==actor}?:stocktakeShortageChanged()
        val ref=ApprovalSubjectRef(org,STOCKTAKE_POSTING_SUBJECT,id,p.subjectVersion)
        if(engine.subjectStatus(ref,p.policyKey)==null){
            val result=engine.requestException(actorUserId=actor,operationId=input.operationId,subject=ref,policyKey=p.policyKey,
                reasonCode="FINANCE_STOCKTAKE_POSTING_REVIEW",safeReasonSummary=null,correlationId=correlation,allowAuthorityBypass=false)
            if(!result.approvalRequired||result.approvalRequestId==null||result.state!=ApprovalRequestState.PENDING||
                result.policyKey!=p.policyKey||result.policyVersion!=p.policyVersion)stocktakeShortageDenied()
        }
        return work(actor,org,p.basis.adjustmentId)
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun review(actor:UUID,approvalId:UUID):StocktakeShortageReviewDetail{
        val assigned=approvals.loadPendingAssignedRequest(approvalId)?.takeIf{it.subjectType==STOCKTAKE_POSTING_SUBJECT&&
            it.state==ApprovalRequestState.PENDING&&it.requesterUserId!=actor}?:stocktakeShortageDenied()
        val visible=read.one(actor,approvalId)
        val p=subject.current(assigned.organizationId,assigned.subjectId)?.takeIf{it.subjectVersion==assigned.subjectVersion&&
            it.policyKey==assigned.policyKey&&it.policyVersion==assigned.policyVersion&&it.preparedBy==assigned.requesterUserId&&
            visible.subjectVersion==it.subjectVersion&&visible.subjectId==it.id.toString()}?:stocktakeShortageDenied()
        return StocktakeShortageReviewDetail(approvalId,p)
    }
}

@RestController
class FinanceStocktakeShortageController(private val service:FinanceStocktakeShortageService,private val sessions:IdentitySessionService){
    private fun actor(http:HttpServletRequest):UUID=HiltechRequestContext.current(http).identityId?.let{runCatching{UUID.fromString(it)}.getOrNull()}
        ?:throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun auth(jwt:Jwt,installation:UUID,key:String,op:UUID){
        IdempotencyKeyContract.requireMatches(key,op)
        sessions.requireRecentReauthentication(sessions.requireCurrentAccess(jwt,installation))
    }
    @GetMapping("/v1/finance/organizations/{orgId}/stocktake-shortages/{adjustmentId}")
    fun work(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable adjustmentId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.work(actor(http),orgId,adjustmentId))
    @PostMapping("/v1/finance/organizations/{orgId}/stocktake-shortages/{adjustmentId}")
    fun prepare(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable adjustmentId:UUID,@AuthenticationPrincipal jwt:Jwt,
        @RequestHeader("X-Device-Installation-Id") installation:UUID,@RequestHeader("Idempotency-Key") key:String,@RequestBody body:StocktakeShortagePrepare):ResponseEntity<StocktakeShortageWork>{
        auth(jwt,installation,key,body.operationId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.prepare(actor(http),orgId,adjustmentId,body,HiltechRequestContext.current(http).correlationId))
    }
    @PostMapping("/v1/finance/organizations/{orgId}/stocktake-shortage-proposals/{proposalId}/request-review")
    fun requestReview(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable proposalId:UUID,@AuthenticationPrincipal jwt:Jwt,
        @RequestHeader("X-Device-Installation-Id") installation:UUID,@RequestHeader("Idempotency-Key") key:String,@RequestBody body:StocktakeShortageReviewCommand):ResponseEntity<StocktakeShortageWork>{
        auth(jwt,installation,key,body.operationId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.requestReview(actor(http),orgId,proposalId,body,HiltechRequestContext.current(http).correlationId))
    }
    @GetMapping("/v1/finance/stocktake-shortage-reviews/{approvalId}")
    fun review(http:HttpServletRequest,@PathVariable approvalId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.review(actor(http),approvalId))
}
