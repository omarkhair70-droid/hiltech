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

internal const val STOCK_CONSUMPTION_SUBJECT="FINANCE_STOCK_CONSUMPTION"
private const val ROUTE="hiltech.finance.stock-consumption"
private fun stockConsumptionDenied():Nothing=throw ProductApiException("FINANCE_STOCK_CONSUMPTION_UNAVAILABLE",
    "Current consumption source and assigned finance authority are required.",HttpStatus.NOT_FOUND)
private fun stockConsumptionChanged():Nothing=throw ProductApiException("FINANCE_STOCK_CONSUMPTION_CHANGED",
    "The current cost, approved accounts, review policy or accounting period changed.",HttpStatus.CONFLICT)
internal fun stockConsumptionReferenceValid(ref:String)=ref.length in 8..240&&ref==ref.trim()&&ref.none{it.code<32||it.code==127}

data class StockConsumptionBasis(val organizationId:UUID,val flowId:UUID,val movementId:UUID,val rootJournalId:UUID,
    val projectId:UUID,val siteId:UUID,val workOrderId:UUID,val itemCode:String,val itemName:String,
    val quantity:String,val unit:String,val amount:String,val currency:String,val inventoryAccountId:UUID,val inventoryAccountName:String,
    val occurredOn:String,val sourceReference:String)
data class StockConsumptionProposal(val id:UUID,val basis:StockConsumptionBasis,val periodId:UUID,
    val expenseAccountId:UUID,val expenseAccountName:String,val treatmentReference:String,val preparedBy:UUID,
    val subjectVersion:Long,val policyKey:String,val policyVersion:Int)
data class StockConsumptionBinding(val policyKey:String,val policyVersion:Int,val reviewerId:UUID,val reviewerVersion:Long)
data class StockConsumptionPrepare(val operationId:UUID,val basis:StockConsumptionBasis,val periodId:UUID,
    val expenseAccountId:UUID,val treatmentReference:String)
data class StockConsumptionReviewCommand(val operationId:UUID)
data class StockConsumptionWork(val basis:StockConsumptionBasis,val period:FinanceDeskPeriod?,
    val expenseChoices:List<FinanceSettlementAccountChoice>,val hasMoreExpenseChoices:Boolean,
    val proposal:StockConsumptionProposal?,val state:String,val approvalRequestId:UUID?,val journalId:UUID?)
data class StockConsumptionReviewDetail(val approvalRequestId:UUID,val proposal:StockConsumptionProposal)

internal fun stockConsumptionVersion(b:StockConsumptionBasis,id:UUID,period:UUID,expense:UUID,reference:String,
    preparer:UUID,policy:StockConsumptionBinding):Long {
    val fields=listOf("HILTECH_STOCK_CONSUMPTION_V1",id,b.organizationId,b.flowId,b.movementId,b.rootJournalId,
        b.projectId,b.siteId,b.workOrderId,b.quantity,b.unit,b.amount,b.currency,b.inventoryAccountId,b.occurredOn,b.sourceReference,
        period,expense,reference,preparer,policy.policyKey,policy.policyVersion,policy.reviewerId,policy.reviewerVersion)
    val material=fields.joinToString(""){val s=it.toString();s.length.toString()+":"+s}
    return (ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8)),0,8).long and Long.MAX_VALUE).coerceAtLeast(1L)
}

@Component
class FinanceStockConsumptionSubject @org.springframework.beans.factory.annotation.Autowired constructor(
    private val jdbc:JdbcTemplate,private val approvals:ApprovalPersistencePort,private val environment:Environment,
    private val clock:Clock,private val operationalAuthority:OperationalAuthorityPort?=null):ApprovalSubjectVersionSource {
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
    fun binding(org:UUID,preparer:UUID):StockConsumptionBinding?{
        if(!allowed(preparer,org,false))return null
        val key=environment.getProperty(ROUTE+".policy-key")?.trim()?.takeIf{it.matches(Regex("[A-Z][A-Z0-9_]{2,79}"))}?:return null
        val now=clock.instant()
        val p=approvals.loadActivePolicy(org,key,now)?.takeIf{it.organizationId==org&&it.policyKey==key&&
            it.approvalRequired&&it.mode==ApprovalPolicyMode.SINGLE&&!it.authorityKey.isNullOrBlank()}?:return null
        val a=approvals.resolveCurrentAuthority(org,p.authorityKey!!,now)?:return null
        if(a.organizationId!=org||approvals.actorMatchesAuthority(preparer,a,now))return null
        return StockConsumptionBinding(key,p.versionNumber,a.id,a.version)
    }
    private fun basisRow(r:ResultSet):StockConsumptionBasis {
        fun id(col:String)=r.getObject(col,UUID::class.java)
        fun amount(col:String)=r.getBigDecimal(col).stripTrailingZeros().toPlainString()
        return StockConsumptionBasis(id("organization_id"),id("flow_id"),id("movement_id"),id("root_journal_id"),
            id("project_id"),id("site_id"),id("work_order_id"),r.getString("item_code"),r.getString("item_name"),
            amount("quantity"),r.getString("unit_code"),amount("amount"),r.getString("currency").trim(),
            id("inventory_account_id"),r.getString("inventory_name"),
            r.getTimestamp("occurred_at").toInstant().atOffset(ZoneOffset.UTC).toLocalDate().toString(),r.getString("authorization_reference"))
    }
    fun basis(org:UUID,flow:UUID):StockConsumptionBasis?=jdbc.query("""
        SELECT b.*,g.account_name AS inventory_name FROM finance_stock_consumption_basis b
        JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.id=b.inventory_account_id
        WHERE b.organization_id=? AND b.flow_id=?
    """.trimIndent(),{r,_->basisRow(r)},org,flow).singleOrNull()
    fun proposal(org:UUID,id:UUID):StockConsumptionProposal?=jdbc.query("""
        SELECT p.*,g.account_name AS inventory_name,e.account_name AS expense_name
        FROM finance_stock_consumption_proposal_current p
        JOIN finance_gl_account g ON g.organization_id=p.organization_id AND g.id=p.inventory_account_id
        JOIN finance_gl_account e ON e.organization_id=p.organization_id AND e.id=p.expense_account_id
        WHERE p.organization_id=? AND p.id=?
    """.trimIndent(),{r,_->StockConsumptionProposal(r.getObject("id",UUID::class.java),basisRow(r),
        r.getObject("period_id",UUID::class.java),r.getObject("expense_account_id",UUID::class.java),r.getString("expense_name"),
        r.getString("treatment_reference"),r.getObject("prepared_by_user_id",UUID::class.java),
        r.getLong("subject_version"),r.getString("policy_key"),r.getInt("policy_version"))},org,id).singleOrNull()
    fun current(org:UUID,id:UUID):StockConsumptionProposal?{
        val p=proposal(org,id)?:return null
        val binding=binding(org,p.preparedBy)?:return null
        if(p.policyKey!=binding.policyKey||p.policyVersion!=binding.policyVersion||
            p.subjectVersion!=stockConsumptionVersion(p.basis,p.id,p.periodId,p.expenseAccountId,p.treatmentReference,p.preparedBy,binding))return null
        if(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM finance_settlement_gl_journal WHERE organization_id=? AND source_type='STOCK_CONSUMPTION' AND source_id=?)",Boolean::class.java,org,id)==true)return null
        return p
    }
    override fun supports(subjectType:String)=subjectType==STOCK_CONSUMPTION_SUBJECT
    override fun isCurrent(subject:ApprovalSubjectRef)=supports(subject.subjectType)&&
        current(subject.organizationId,subject.subjectId)?.subjectVersion==subject.subjectVersion
}

@Service
class FinanceStockConsumptionService(private val jdbc:JdbcTemplate,private val subject:FinanceStockConsumptionSubject,
    private val approvals:ApprovalPersistencePort,private val engine:ApprovalEngineService,private val read:ApprovalReadService,
    private val commands:IdempotentCommandExecutor,private val audit:AuditEventWriter,private val clock:Clock) {
    private val ledger=FinanceSettlementLedgerStore(jdbc)
    private fun period(org:UUID,b:StockConsumptionBasis):FinanceDeskPeriod?=
        ledger.period(org,LocalDate.ofInstant(clock.instant(),ZoneOffset.UTC))?.takeIf{b.occurredOn>=it.dateStart&&b.occurredOn<=it.dateEnd}
    private fun requirePrepare(actor:UUID,org:UUID){
        if(!subject.allowed(actor,org,false))stockConsumptionDenied()
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun work(actor:UUID,org:UUID,flow:UUID):StockConsumptionWork {
        requirePrepare(actor,org)
        val b=subject.basis(org,flow)?:stockConsumptionChanged()
        val existing=jdbc.query("SELECT id FROM finance_stock_consumption_proposal WHERE organization_id=? AND flow_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,flow).singleOrNull()
        val journal=existing?.let{jdbc.query("SELECT id FROM finance_settlement_gl_journal WHERE organization_id=? AND source_type='STOCK_CONSUMPTION' AND source_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,it).singleOrNull()}
        val proposal=existing?.let{subject.proposal(org,it)}
        val current=existing?.let{subject.current(org,it)}
        val state=current?.let{engine.subjectStatus(ApprovalSubjectRef(org,STOCK_CONSUMPTION_SUBJECT,it.id,it.subjectVersion),it.policyKey)}
        val status=when{
            journal!=null->"POSTED"
            existing!=null&&current==null->"STALE"
            state!=null->state.state.name
            current!=null->"PREPARED"
            period(org,b)==null||subject.binding(org,actor)==null->"BLOCKED"
            else->"AVAILABLE"
        }
        val choices=if(status=="AVAILABLE")ledger.debitChoices(org,b.currency,"EXPENSE") else emptyList()
        return StockConsumptionWork(b,period(org,b),choices.take(100),choices.size>100,proposal,status,state?.approvalRequestId,journal)
    }
    @Transactional
    fun prepare(actor:UUID,org:UUID,flow:UUID,input:StockConsumptionPrepare,correlation:String):StockConsumptionWork{
        requirePrepare(actor,org)
        if(input.basis.organizationId!=org||input.basis.flowId!=flow||!stockConsumptionReferenceValid(input.treatmentReference))stockConsumptionChanged()
        val id=UUID.nameUUIDFromBytes(("finance-stock-consumption:"+input.operationId).toByteArray(Charsets.UTF_8))
        val fingerprint=IdempotencyKeyContract.fingerprint(listOf(org,flow,input.basis,input.periodId,input.expenseAccountId,input.treatmentReference)
            .joinToString(""){val s=it.toString();s.length.toString()+":"+s})
        try{
            commands.execute(IdempotentCommandSpec(input.operationId,actor,"FINANCE_STOCK_CONSUMPTION_PREPARED","FINANCE_STOCK_CONSUMPTION",
                id,fingerprint,correlation)){
                val b=subject.basis(org,flow)?:stockConsumptionChanged()
                val p=period(org,b)?:stockConsumptionChanged()
                val binding=subject.binding(org,actor)?:stockConsumptionDenied()
                if(b!=input.basis||p.id!=input.periodId)stockConsumptionChanged()
                val version=stockConsumptionVersion(b,id,p.id,input.expenseAccountId,input.treatmentReference,actor,binding)
                val now=clock.instant()
                check(jdbc.update("""INSERT INTO finance_stock_consumption_proposal(id,operation_id,organization_id,flow_id,movement_id,period_id,
                    expense_account_id,inventory_account_id,project_id,site_id,work_order_id,amount,currency,treatment_reference,subject_version,
                    policy_key,policy_version,prepared_by_user_id,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                    id,input.operationId,org,flow,b.movementId,p.id,input.expenseAccountId,b.inventoryAccountId,b.projectId,b.siteId,b.workOrderId,
                    b.amount.toBigDecimal(),b.currency,input.treatmentReference,version,binding.policyKey,binding.policyVersion,actor,now.atOffset(ZoneOffset.UTC))==1)
                audit.append(AuditEventRecord(actorUserId=actor,action="FINANCE_STOCK_CONSUMPTION_PREPARED",targetType=STOCK_CONSUMPTION_SUBJECT,
                    targetId=id,previousStateRef=null,newStateRef="PREPARED",safeDiffJson="{}",occurredAt=now,correlationId=correlation,
                    reason="Exact project consumption expense proposal; no GL posting"))
                IdempotentCommandOutcome("FINANCE_STOCK_CONSUMPTION_PREPARED","""{"id":"$id"}""")
            }
        }catch(_:DataIntegrityViolationException){stockConsumptionChanged()}
        return work(actor,org,flow).also{if(it.proposal?.id!=id&&it.state!="POSTED")stockConsumptionChanged()}
    }
    fun requestReview(actor:UUID,org:UUID,id:UUID,input:StockConsumptionReviewCommand,correlation:String):StockConsumptionWork{
        requirePrepare(actor,org)
        val p=subject.current(org,id)?.takeIf{it.preparedBy==actor}?:stockConsumptionChanged()
        val ref=ApprovalSubjectRef(org,STOCK_CONSUMPTION_SUBJECT,id,p.subjectVersion)
        if(engine.subjectStatus(ref,p.policyKey)==null){
            val result=engine.requestException(actorUserId=actor,operationId=input.operationId,subject=ref,policyKey=p.policyKey,
                reasonCode="FINANCE_STOCK_CONSUMPTION_REVIEW",safeReasonSummary=null,correlationId=correlation,allowAuthorityBypass=false)
            if(!result.approvalRequired||result.approvalRequestId==null||result.state!=ApprovalRequestState.PENDING||
                result.policyKey!=p.policyKey||result.policyVersion!=p.policyVersion)stockConsumptionDenied()
        }
        return work(actor,org,p.basis.flowId)
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun review(actor:UUID,approvalId:UUID):StockConsumptionReviewDetail{
        val assigned=approvals.loadPendingAssignedRequest(approvalId)?.takeIf{it.subjectType==STOCK_CONSUMPTION_SUBJECT&&
            it.state==ApprovalRequestState.PENDING&&it.requesterUserId!=actor}?:stockConsumptionDenied()
        val visible=read.one(actor,approvalId)
        val p=subject.current(assigned.organizationId,assigned.subjectId)?.takeIf{it.subjectVersion==assigned.subjectVersion&&
            it.policyKey==assigned.policyKey&&it.policyVersion==assigned.policyVersion&&it.preparedBy==assigned.requesterUserId&&
            visible.subjectVersion==it.subjectVersion&&visible.subjectId==it.id.toString()}?:stockConsumptionDenied()
        return StockConsumptionReviewDetail(approvalId,p)
    }
}

@RestController
class FinanceStockConsumptionController(private val service:FinanceStockConsumptionService,private val sessions:IdentitySessionService){
    private fun actor(http:HttpServletRequest):UUID=HiltechRequestContext.current(http).identityId?.let{runCatching{UUID.fromString(it)}.getOrNull()}
        ?:throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun auth(jwt:Jwt,installation:UUID,key:String,op:UUID){
        IdempotencyKeyContract.requireMatches(key,op)
        sessions.requireRecentReauthentication(sessions.requireCurrentAccess(jwt,installation))
    }
    @GetMapping("/v1/finance/organizations/{orgId}/stock-consumption/{flowId}")
    fun work(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable flowId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.work(actor(http),orgId,flowId))
    @PostMapping("/v1/finance/organizations/{orgId}/stock-consumption/{flowId}")
    fun prepare(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable flowId:UUID,@AuthenticationPrincipal jwt:Jwt,
        @RequestHeader("X-Device-Installation-Id") installation:UUID,@RequestHeader("Idempotency-Key") key:String,@RequestBody body:StockConsumptionPrepare):ResponseEntity<StockConsumptionWork>{
        auth(jwt,installation,key,body.operationId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.prepare(actor(http),orgId,flowId,body,HiltechRequestContext.current(http).correlationId))
    }
    @PostMapping("/v1/finance/organizations/{orgId}/stock-consumption-proposals/{proposalId}/request-review")
    fun requestReview(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable proposalId:UUID,@AuthenticationPrincipal jwt:Jwt,
        @RequestHeader("X-Device-Installation-Id") installation:UUID,@RequestHeader("Idempotency-Key") key:String,@RequestBody body:StockConsumptionReviewCommand):ResponseEntity<StockConsumptionWork>{
        auth(jwt,installation,key,body.operationId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.requestReview(actor(http),orgId,proposalId,body,HiltechRequestContext.current(http).correlationId))
    }
    @GetMapping("/v1/finance/stock-consumption-reviews/{approvalId}")
    fun review(http:HttpServletRequest,@PathVariable approvalId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.review(actor(http),approvalId))
}
