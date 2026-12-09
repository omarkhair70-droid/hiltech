package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.identity.IdentitySessionService
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.currentOperationalAuthority
import com.hiltech.server.platform.*
import jakarta.servlet.http.HttpServletRequest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.springframework.core.env.Environment
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

data class FinanceStockFlowCandidate(val organizationId:UUID,val movementId:UUID,val sourceMovementId:UUID,
    val rootMovementId:UUID,val rootJournalId:UUID,val stockItemId:UUID,val movementType:String,val unit:String,
    val quantity:String,val amount:String,val currency:String,val inventoryAccountId:UUID,
    val rootQuantity:String,val rootAmount:String,val sourceQuantity:String,val sourceAmount:String)
data class FinanceStockFlowInput(val operationId:UUID,val source:FinanceStockFlowCandidate,val authorizationReference:String)
data class FinanceStockFlowReceipt(val organizationId:UUID,val operationId:UUID,val flowId:UUID,val movementId:UUID,
    val sourceMovementId:UUID,val amount:String,val currency:String,val replayed:Boolean,val journalPosted:Boolean=false)

private fun stockFlowDenied():Nothing=throw ProductApiException("FINANCE_STOCK_COST_FLOW_UNAVAILABLE",
    "Stock cost allocation is unavailable for this actor or source.",HttpStatus.NOT_FOUND)
private fun stockFlowChanged():Nothing=throw ProductApiException("FINANCE_STOCK_COST_FLOW_CHANGED",
    "The exact carrying source is no longer unambiguous or available. Refresh before recording.",HttpStatus.CONFLICT)
internal fun stockFlowReferenceValid(ref:String)=ref.length in 8..160&&ref==ref.trim()&&ref.none{it.code<32||it.code==127}

internal class FinanceStockFlowStore(private val jdbc:JdbcTemplate){
    fun candidate(org:UUID,movement:UUID,actor:UUID):FinanceStockFlowCandidate?=jdbc.query("""
        SELECT c.* FROM finance_stock_cost_flow_candidate c
        JOIN stock_movement m ON m.organization_id=c.organization_id AND m.id=c.movement_id
        WHERE c.organization_id=? AND c.movement_id=? AND m.recorded_by<>?
          AND NOT EXISTS(SELECT 1 FROM finance_supplier_replacement_source s
            WHERE s.organization_id=c.organization_id AND s.movement_id=c.movement_id
              AND ? IN (s.dispatched_by,s.response_recorded_by))
    """.trimIndent(),{r,_->
        fun id(column:String)=r.getObject(column,UUID::class.java)
        fun amount(column:String)=r.getBigDecimal(column).stripTrailingZeros().toPlainString()
        FinanceStockFlowCandidate(id("organization_id"),id("movement_id"),id("source_movement_id"),id("root_movement_id"),id("root_journal_id"),
            id("stock_item_id"),r.getString("movement_type"),r.getString("unit_code"),amount("quantity"),amount("amount"),
            r.getString("currency").trim(),id("inventory_account_id"),amount("root_quantity"),amount("root_amount"),
            amount("source_quantity"),amount("source_amount"))
    },org,movement,actor,actor).singleOrNull()

    fun record(actor:UUID,source:FinanceStockFlowCandidate,id:UUID,operation:UUID,reference:String,
        at:java.time.OffsetDateTime,correlation:String){
        check(jdbc.update("""INSERT INTO finance_stock_cost_flow(id,operation_id,organization_id,movement_id,source_movement_id,
            root_movement_id,root_journal_id,stock_item_id,currency,inventory_account_id,quantity,amount,root_quantity,root_amount,
            source_quantity,source_amount,authorization_reference,recorded_by_user_id,recorded_at,correlation_id)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",id,operation,source.organizationId,source.movementId,source.sourceMovementId,
            source.rootMovementId,source.rootJournalId,source.stockItemId,source.currency,source.inventoryAccountId,
            source.quantity.toBigDecimal(),source.amount.toBigDecimal(),source.rootQuantity.toBigDecimal(),source.rootAmount.toBigDecimal(),
            source.sourceQuantity.toBigDecimal(),source.sourceAmount.toBigDecimal(),reference,actor,at,correlation)==1)
    }
    fun receipt(org:UUID,operation:UUID,id:UUID,replayed:Boolean):FinanceStockFlowReceipt?=jdbc.query("""
        SELECT * FROM finance_stock_cost_flow WHERE organization_id=? AND operation_id=? AND id=?
    """.trimIndent(),{r,_->FinanceStockFlowReceipt(org,operation,id,r.getObject("movement_id",UUID::class.java),
        r.getObject("source_movement_id",UUID::class.java),r.getBigDecimal("amount").stripTrailingZeros().toPlainString(),
        r.getString("currency").trim(),replayed)},org,operation,id).singleOrNull()
}

@Service
class FinanceStockCostFlowService @org.springframework.beans.factory.annotation.Autowired constructor(
    jdbc:JdbcTemplate,private val approvals:ApprovalPersistencePort,private val environment:Environment,
    private val clock:Clock,private val commands:IdempotentCommandExecutor,private val audit:AuditEventWriter,
    private val operationalAuthority:OperationalAuthorityPort?=null){
    private val store=FinanceStockFlowStore(jdbc)
    private fun authorize(actor:UUID,org:UUID){
        if(!environment.getProperty("hiltech.finance.stock-cost-flow.enabled",Boolean::class.java,false))stockFlowDenied()
        for((flag,key) in listOf("hiltech.finance.ap-ar-balances.enabled" to "hiltech.finance.ap-ar-balances.reader-authority-key",
            "hiltech.finance.ap-reporting.enabled" to "hiltech.finance.ap-reporting.viewer-authority-key",
            "hiltech.finance.ap-posting.enabled" to "hiltech.finance.ap-posting.operator-authority-key")){
            if(!environment.getProperty(flag,Boolean::class.java,false)||
                currentOperationalAuthority(operationalAuthority,approvals,actor,org,key,environment.getProperty(key),clock.instant())==null)stockFlowDenied()
        }
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun candidate(actor:UUID,org:UUID,movement:UUID):FinanceStockFlowCandidate{
        authorize(actor,org)
        return store.candidate(org,movement,actor)?:stockFlowDenied()
    }
    fun record(actor:UUID,org:UUID,movement:UUID,input:FinanceStockFlowInput,correlation:String):FinanceStockFlowReceipt{
        authorize(actor,org)
        val source=input.source
        if(source.organizationId!=org||source.movementId!=movement||!stockFlowReferenceValid(input.authorizationReference)||
            listOf(source.quantity,source.amount,source.rootQuantity,source.rootAmount,source.sourceQuantity,source.sourceAmount)
                .any{settlementAmount(it)==null})stockFlowChanged()
        val id=UUID.nameUUIDFromBytes(("finance-stock-flow:"+input.operationId).toByteArray(Charsets.UTF_8))
        val fingerprint=IdempotencyKeyContract.fingerprint(buildJsonObject{
            put("organizationId",org.toString());put("movementId",movement.toString());put("source",source.toString())
            put("authorizationReference",input.authorizationReference)
        }.toString())
        val execution=try{
            commands.execute(IdempotentCommandSpec(input.operationId,actor,"FINANCE_STOCK_COST_ALLOCATE","FINANCE_STOCK_COST_FLOW",id,fingerprint,correlation)){
                authorize(actor,org)
                val fresh=store.candidate(org,movement,actor)?:stockFlowChanged()
                if(fresh!=source)stockFlowChanged()
                val now=clock.instant()
                store.record(actor,fresh,id,input.operationId,input.authorizationReference,now.atOffset(ZoneOffset.UTC),correlation)
                audit.append(AuditEventRecord(actorUserId=actor,action="FINANCE_STOCK_COST_ALLOCATED",targetType="FINANCE_STOCK_COST_FLOW",
                    targetId=id,previousStateRef=null,newStateRef="ALLOCATED",safeDiffJson="""{"movementType":"${source.movementType}"}""",
                    occurredAt=now,correlationId=correlation,reason="Company-attested unambiguous carrying cost allocation; no GL posting"))
                IdempotentCommandOutcome("FINANCE_STOCK_COST_ALLOCATED","""{"flowId":"$id"}""")
            }
        }catch(_:DataIntegrityViolationException){stockFlowChanged()}
        authorize(actor,org)
        return store.receipt(org,input.operationId,id,execution.replayed)?:stockFlowChanged()
    }
}

@RestController
@RequestMapping("/v1/finance/organizations/{orgId}/stock-cost-flows")
class FinanceStockCostFlowController(private val service:FinanceStockCostFlowService,private val sessions:IdentitySessionService){
    @GetMapping("/{movementId}")
    fun candidate(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable movementId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.candidate(actor(http),orgId,movementId))
    @PostMapping("/{movementId}")
    fun record(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable movementId:UUID,@AuthenticationPrincipal jwt:Jwt,
        @RequestHeader("Idempotency-Key") key:String,@RequestHeader("X-Device-Installation-Id") installation:UUID,
        @RequestBody body:FinanceStockFlowInput):ResponseEntity<FinanceStockFlowReceipt>{
        IdempotencyKeyContract.requireMatches(key,body.operationId)
        sessions.requireRecentReauthentication(sessions.requireCurrentAccess(jwt,installation))
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.record(actor(http),orgId,movementId,body,HiltechRequestContext.current(http).correlationId))
    }
    private fun actor(http:HttpServletRequest):UUID=HiltechRequestContext.current(http).identityId
        ?.let{runCatching{UUID.fromString(it)}.getOrNull()}?:throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
}
