package com.hiltech.server.finance

import com.hiltech.server.approval.*
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.documents.EvidenceStorageAccessPort
import com.hiltech.server.identity.IdentitySessionService
import com.hiltech.server.platform.*
import jakarta.servlet.http.HttpServletRequest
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
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

private const val VALUATION_MAX=10485760L
private fun surplusDenied():Nothing=throw ProductApiException("FINANCE_STOCKTAKE_SURPLUS_UNAVAILABLE",
    "Current authorized surplus source or assigned review required.",HttpStatus.NOT_FOUND)
private fun surplusChanged():Nothing=throw ProductApiException("FINANCE_STOCKTAKE_SURPLUS_CHANGED",
    "The source, evidence, account, period or review policy changed.",HttpStatus.CONFLICT)

data class StocktakeSurplusBasis(val organizationId:UUID,val adjustmentId:UUID,val movementId:UUID,val physicalApprovalId:UUID,
    val stockItemId:UUID,val storageLocationId:UUID,val appliedBy:UUID,val itemCode:String,val itemName:String,
    val expectedQuantity:String,val countedQuantity:String,val deltaQuantity:String,val unit:String,val occurredOn:String)
data class StocktakeSurplusPrepare(val operationId:UUID,val basis:StocktakeSurplusBasis,val periodId:UUID,val amount:String,
    val currency:String,val inventoryAccountId:UUID,val incomeAccountId:UUID,val valuationReference:String,
    val treatmentReference:String,val evidenceId:UUID,val evidenceSha256:String)
data class StocktakeSurplusProposal(val id:UUID,val basis:StocktakeSurplusBasis,val periodId:UUID,val amount:String,
    val currency:String,val inventoryAccountId:UUID,val inventoryAccountName:String,val incomeAccountId:UUID,val incomeAccountName:String,
    val valuationReference:String,val treatmentReference:String,val evidenceId:UUID,val evidenceSha256:String,
    val preparedBy:UUID,val subjectVersion:Long,val policyKey:String,val policyVersion:Int)
data class StocktakeSurplusWork(val basis:StocktakeSurplusBasis,val currency:String,val period:FinanceDeskPeriod?,
    val inventoryChoices:List<FinanceSettlementAccountChoice>,val incomeChoices:List<FinanceSettlementAccountChoice>,
    val hasMoreInventoryChoices:Boolean,val hasMoreIncomeChoices:Boolean,val proposal:StocktakeSurplusProposal?,
    val state:String,val approvalRequestId:UUID?,val journalId:UUID?)
data class StocktakeSurplusReviewDetail(val approvalRequestId:UUID,val proposal:StocktakeSurplusProposal,val contentType:String,val sizeBytes:Long)
data class StocktakeSurplusReviewDocument(val approvalRequestId:UUID,val subjectVersion:Long,val evidenceId:UUID,val sha256:String,
    val contentType:String,val sizeBytes:Long,val base64:String)
private data class SurplusReviewSource(val detail:StocktakeSurplusReviewDetail,val objectKey:String)

internal fun stocktakeSurplusInputValid(input:StocktakeSurplusPrepare):Boolean=
    settlementAmount(input.amount)!=null&&input.currency.matches(Regex("[A-Z]{3}"))&&
        input.inventoryAccountId!=input.incomeAccountId&&stocktakeShortageReferenceValid(input.valuationReference)&&
        stocktakeShortageReferenceValid(input.treatmentReference)&&input.evidenceSha256.matches(Regex("[0-9a-f]{64}"))

internal fun stocktakeSurplusVersion(b:StocktakeSurplusBasis,id:UUID,period:UUID,amount:String,currency:String,inventory:UUID,income:UUID,
    valuation:String,treatment:String,evidence:UUID,sha:String,preparer:UUID,policy:StocktakeShortageBinding):Long {
    val fields=listOf("HILTECH_STOCKTAKE_SURPLUS_V1",id,b.organizationId,b.adjustmentId,b.movementId,b.physicalApprovalId,
        b.stockItemId,b.storageLocationId,b.appliedBy,b.expectedQuantity,b.countedQuantity,b.deltaQuantity,b.unit,b.occurredOn,
        period,amount,currency,inventory,income,valuation,treatment,evidence,sha,preparer,
        policy.policyKey,policy.policyVersion,policy.reviewerId,policy.reviewerVersion)
    val material=fields.joinToString(""){val s=it.toString();s.length.toString()+":"+s}
    return (ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8)),0,8).long and Long.MAX_VALUE).coerceAtLeast(1L)
}

/** The single existing stocktake approval version source delegates positive proposals here. */
@Component
class FinanceStocktakeSurplusSubject(private val jdbc:JdbcTemplate,private val authority:FinanceStocktakeShortageSubject,
    private val evidence:FinanceStocktakeValuationEvidence) {
    fun basis(org:UUID,adjustment:UUID):StocktakeSurplusBasis?=jdbc.query("""
        SELECT a.*,i.item_code,i.name AS item_name FROM finance_stocktake_applied_adjustment a
        JOIN stock_item i ON i.organization_id=a.organization_id AND i.id=a.stock_item_id
        WHERE a.organization_id=? AND a.adjustment_id=? AND a.delta_quantity>0
    """.trimIndent(),{r,_->
        fun id(c:String)=r.getObject(c,UUID::class.java)
        fun qty(c:String)=r.getBigDecimal(c).stripTrailingZeros().toPlainString()
        StocktakeSurplusBasis(id("organization_id"),id("adjustment_id"),id("movement_id"),id("approval_request_id"),
            id("stock_item_id"),id("storage_location_id"),id("applied_by"),r.getString("item_code"),r.getString("item_name"),
            qty("expected_quantity"),qty("counted_quantity"),qty("delta_quantity"),r.getString("unit_code"),
            r.getTimestamp("occurred_at").toInstant().atOffset(ZoneOffset.UTC).toLocalDate().toString())
    },org,adjustment).singleOrNull()
    fun proposal(org:UUID,id:UUID):StocktakeSurplusProposal? {
        val adjustment=jdbc.query("SELECT adjustment_id FROM finance_stocktake_posting_proposal_current WHERE organization_id=? AND id=? AND delta_quantity>0",
            {r,_->r.getObject(1,UUID::class.java)},org,id).singleOrNull()?:return null
        val b=basis(org,adjustment)?:return null
        return jdbc.query("""
            SELECT p.*,inv.account_name AS inventory_name,inc.account_name AS income_name
            FROM finance_stocktake_posting_proposal_current p
            JOIN finance_gl_account inv ON inv.organization_id=p.organization_id AND inv.id=p.inventory_account_id
            JOIN finance_gl_account inc ON inc.organization_id=p.organization_id AND inc.id=p.counterpart_account_id
            WHERE p.organization_id=? AND p.id=? AND p.adjustment_id=? AND p.movement_id=? AND p.delta_quantity=? AND p.delta_quantity>0
        """.trimIndent(),{r,_->
            fun uid(c:String)=r.getObject(c,UUID::class.java)
            StocktakeSurplusProposal(uid("id"),b,uid("period_id"),r.getBigDecimal("amount").stripTrailingZeros().toPlainString(),
                r.getString("currency").trim(),uid("inventory_account_id"),r.getString("inventory_name"),uid("counterpart_account_id"),
                r.getString("income_name"),r.getString("valuation_reference"),r.getString("treatment_reference"),uid("evidence_id"),
                r.getString("evidence_sha256"),uid("prepared_by_user_id"),r.getLong("subject_version"),r.getString("policy_key"),r.getInt("policy_version"))
        },org,id,adjustment,b.movementId,b.deltaQuantity.toBigDecimal()).singleOrNull()
    }
    fun current(org:UUID,id:UUID):StocktakeSurplusProposal? {
        val p=proposal(org,id)?:return null
        val binding=authority.binding(org,p.preparedBy)?:return null
        if(p.basis.appliedBy==p.preparedBy||p.policyKey!=binding.policyKey||p.policyVersion!=binding.policyVersion||
            !evidence.evidenceReady(p.preparedBy,org,p.basis.adjustmentId,p.evidenceId,p.evidenceSha256))return null
        if(p.subjectVersion!=stocktakeSurplusVersion(p.basis,p.id,p.periodId,p.amount,p.currency,p.inventoryAccountId,p.incomeAccountId,
            p.valuationReference,p.treatmentReference,p.evidenceId,p.evidenceSha256,p.preparedBy,binding))return null
        if(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM finance_settlement_gl_journal WHERE organization_id=? AND source_type='STOCKTAKE_ADJUSTMENT' AND source_id=?)",
            Boolean::class.java,org,id)==true)return null
        return p
    }
}

@Service
class FinanceStocktakeSurplusService(private val jdbc:JdbcTemplate,private val authority:FinanceStocktakeShortageSubject,
    private val subject:FinanceStocktakeSurplusSubject,private val evidence:FinanceStocktakeValuationEvidence,
    private val engine:ApprovalEngineService,private val commands:IdempotentCommandExecutor,private val audit:AuditEventWriter,private val clock:Clock){
    private val ledger=FinanceSettlementLedgerStore(jdbc)
    private fun period(org:UUID,b:StocktakeSurplusBasis)=ledger.period(org,LocalDate.ofInstant(clock.instant(),ZoneOffset.UTC))
        ?.takeIf{b.occurredOn in it.dateStart..it.dateEnd}
    private fun requirePrepare(actor:UUID,org:UUID){if(!authority.allowed(actor,org,false))surplusDenied()}
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun work(actor:UUID,org:UUID,adjustment:UUID,currency:String):StocktakeSurplusWork {
        requirePrepare(actor,org)
        if(!currency.matches(Regex("[A-Z]{3}")))surplusChanged()
        val b=subject.basis(org,adjustment)?:surplusChanged()
        val existing=jdbc.query("SELECT id FROM finance_stocktake_posting_proposal WHERE organization_id=? AND adjustment_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,adjustment).singleOrNull()
        val journal=existing?.let{jdbc.query("SELECT id FROM finance_settlement_gl_journal WHERE organization_id=? AND source_type='STOCKTAKE_ADJUSTMENT' AND source_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,it).singleOrNull()}
        val proposal=existing?.let{subject.proposal(org,it)}
        val current=existing?.let{subject.current(org,it)}
        val state=current?.let{engine.subjectStatus(ApprovalSubjectRef(org,STOCKTAKE_POSTING_SUBJECT,it.id,it.subjectVersion),it.policyKey)}
        val target=evidence.loadTarget(adjustment)?.takeIf{it.organizationId==org}
        val status=when{
            journal!=null->"POSTED"
            existing!=null&&current==null->"STALE"
            state!=null->state.state.name
            current!=null->"PREPARED"
            target==null||!evidence.canReserve(actor,target)||period(org,b)==null->"BLOCKED"
            else->"AVAILABLE"
        }
        val inventory=if(status=="AVAILABLE")ledger.debitChoices(org,currency,"INVENTORY_ASSET")else emptyList()
        val income=if(status=="AVAILABLE")ledger.debitChoices(org,currency,"OTHER_INCOME")else emptyList()
        return StocktakeSurplusWork(b,proposal?.currency?:currency,period(org,b),inventory.take(100),income.take(100),
            inventory.size>100,income.size>100,proposal,status,state?.approvalRequestId,journal)
    }
    @Transactional
    fun prepare(actor:UUID,org:UUID,adjustment:UUID,input:StocktakeSurplusPrepare,correlation:String):StocktakeSurplusWork {
        requirePrepare(actor,org)
        if(input.basis.organizationId!=org||input.basis.adjustmentId!=adjustment||!stocktakeSurplusInputValid(input))surplusChanged()
        val amount=settlementAmount(input.amount)?.stripTrailingZeros()?.toPlainString()?:surplusChanged()
        val id=UUID.nameUUIDFromBytes(("finance-stocktake-surplus:"+input.operationId).toByteArray(Charsets.UTF_8))
        val fingerprint=IdempotencyKeyContract.fingerprint(listOf(org,adjustment,input.basis,input.periodId,amount,input.currency,
            input.inventoryAccountId,input.incomeAccountId,input.valuationReference,input.treatmentReference,input.evidenceId,input.evidenceSha256)
            .joinToString(""){val s=it.toString();s.length.toString()+":"+s})
        try{
            commands.execute(IdempotentCommandSpec(input.operationId,actor,"FINANCE_STOCKTAKE_SURPLUS_PREPARED",STOCKTAKE_POSTING_SUBJECT,id,fingerprint,correlation)){
                val b=subject.basis(org,adjustment)?:surplusChanged()
                val p=period(org,b)?:surplusChanged()
                val binding=authority.binding(org,actor)?:surplusDenied()
                if(b!=input.basis||b.appliedBy==actor||p.id!=input.periodId||
                    !evidence.evidenceReady(actor,org,adjustment,input.evidenceId,input.evidenceSha256))surplusChanged()
                val version=stocktakeSurplusVersion(b,id,p.id,amount,input.currency,input.inventoryAccountId,input.incomeAccountId,
                    input.valuationReference,input.treatmentReference,input.evidenceId,input.evidenceSha256,actor,binding)
                val now=clock.instant()
                check(jdbc.update("""INSERT INTO finance_stocktake_posting_proposal(id,operation_id,organization_id,adjustment_id,movement_id,
                    delta_quantity,amount,currency,period_id,inventory_account_id,counterpart_account_id,valuation_reference,treatment_reference,
                    evidence_id,evidence_sha256,subject_version,policy_key,policy_version,prepared_by_user_id,created_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",id,input.operationId,org,adjustment,b.movementId,b.deltaQuantity.toBigDecimal(),
                    amount.toBigDecimal(),input.currency,p.id,input.inventoryAccountId,input.incomeAccountId,input.valuationReference,input.treatmentReference,
                    input.evidenceId,input.evidenceSha256,version,binding.policyKey,binding.policyVersion,actor,now.atOffset(ZoneOffset.UTC))==1)
                audit.append(AuditEventRecord(actorUserId=actor,action="FINANCE_STOCKTAKE_SURPLUS_PREPARED",targetType=STOCKTAKE_POSTING_SUBJECT,
                    targetId=id,previousStateRef=null,newStateRef="PREPARED",safeDiffJson="{}",occurredAt=now,correlationId=correlation,
                    reason="Documented company-owned surplus gain proposal; no GL or stock movement"))
                IdempotentCommandOutcome("FINANCE_STOCKTAKE_SURPLUS_PREPARED","""{"id":"$id"}""")
            }
        }catch(_:DataIntegrityViolationException){surplusChanged()}
        val stored=jdbc.query("SELECT id FROM finance_stocktake_posting_proposal WHERE organization_id=? AND adjustment_id=? AND operation_id=? AND prepared_by_user_id=?",
            {r,_->r.getObject(1,UUID::class.java)},org,adjustment,input.operationId,actor).singleOrNull()
        if(stored!=id)surplusChanged()
        return work(actor,org,adjustment,input.currency)
    }
    fun requestReview(actor:UUID,org:UUID,id:UUID,input:StocktakeShortageReviewCommand,correlation:String):StocktakeSurplusWork {
        requirePrepare(actor,org)
        val p=subject.current(org,id)?.takeIf{it.preparedBy==actor}?:surplusChanged()
        val ref=ApprovalSubjectRef(org,STOCKTAKE_POSTING_SUBJECT,id,p.subjectVersion)
        if(engine.subjectStatus(ref,p.policyKey)==null){
            val result=engine.requestException(actorUserId=actor,operationId=input.operationId,subject=ref,policyKey=p.policyKey,
                reasonCode="FINANCE_STOCKTAKE_POSTING_REVIEW",safeReasonSummary=null,correlationId=correlation,allowAuthorityBypass=false)
            if(!result.approvalRequired||result.approvalRequestId==null||result.state!=ApprovalRequestState.PENDING||
                result.policyKey!=p.policyKey||result.policyVersion!=p.policyVersion)surplusDenied()
        }
        return work(actor,org,p.basis.adjustmentId,p.currency)
    }
}

/** Separate, assigned review route; the generic Evidence API never exposes this document to a reviewer. */
@Service
class FinanceStocktakeSurplusReviewService(private val jdbc:JdbcTemplate,private val approvals:ApprovalPersistencePort,
    private val read:ApprovalReadService,private val subject:FinanceStocktakeSurplusSubject,private val storage:EvidenceStorageAccessPort,private val clock:Clock){
    private fun source(actor:UUID,id:UUID):SurplusReviewSource {
        val assigned=approvals.loadPendingAssignedRequest(id)?.takeIf{it.subjectType==STOCKTAKE_POSTING_SUBJECT&&
            it.state==ApprovalRequestState.PENDING&&it.requesterUserId!=actor}?:surplusDenied()
        val visible=read.one(actor,id)
        if(visible.subjectId!=assigned.subjectId.toString()||visible.subjectVersion!=assigned.subjectVersion||
            visible.policyVersion!=assigned.policyVersion||!approvals.isActiveOrganizationMember(assigned.organizationId,actor,clock.instant()))surplusDenied()
        val p=subject.current(assigned.organizationId,assigned.subjectId)?.takeIf{it.subjectVersion==assigned.subjectVersion&&
            it.policyKey==assigned.policyKey&&it.policyVersion==assigned.policyVersion&&it.preparedBy==assigned.requesterUserId}?:surplusDenied()
        return jdbc.query("""SELECT object_key_ref,content_type,size_bytes FROM evidence
            WHERE organization_id=? AND id=? AND target_type='FINANCE_STOCKTAKE_VALUATION' AND target_id=? AND sha256=? AND storage_state='READY'
            AND classification_code='HIGHLY_RESTRICTED' AND client_visibility_mode='INTERNAL_ONLY' AND size_bytes BETWEEN 1 AND ?
            AND object_key_ref IS NOT NULL AND content_type IN('application/pdf','image/png','image/jpeg')""",
            {r,_->SurplusReviewSource(StocktakeSurplusReviewDetail(id,p,r.getString("content_type"),r.getLong("size_bytes")),r.getString("object_key_ref"))},
            assigned.organizationId,p.evidenceId,p.basis.adjustmentId,p.evidenceSha256,VALUATION_MAX).singleOrNull()?:surplusDenied()
    }
    @Transactional(readOnly=true)
    fun detail(actor:UUID,id:UUID)=source(actor,id).detail
    @Transactional
    fun document(actor:UUID,id:UUID):StocktakeSurplusReviewDocument {
        val s=source(actor,id);val d=s.detail;val p=d.proposal
        val bytes=runCatching{storage.readRestrictedObject(s.objectKey,d.sizeBytes)}.getOrNull()
            ?:throw ProductApiException("FINANCE_STOCKTAKE_PROOF_UNAVAILABLE","Verified valuation document unavailable.",HttpStatus.SERVICE_UNAVAILABLE,retryable=true)
        if(!financingReviewBytesMatch(bytes,d.sizeBytes,p.evidenceSha256))surplusChanged()
        if(source(actor,id)!=s)surplusDenied()
        jdbc.update("""INSERT INTO finance_stocktake_review_delivery(approval_request_id,reviewer_user_id,organization_id,proposal_id,
            subject_version,evidence_id,evidence_sha256,delivered_at) VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(approval_request_id,reviewer_user_id) DO NOTHING""",id,actor,p.basis.organizationId,p.id,p.subjectVersion,
            p.evidenceId,p.evidenceSha256,clock.instant().atOffset(ZoneOffset.UTC))
        return StocktakeSurplusReviewDocument(id,p.subjectVersion,p.evidenceId,p.evidenceSha256,d.contentType,d.sizeBytes,Base64.getEncoder().encodeToString(bytes))
    }
}

@Component
class FinanceStocktakeReviewConstraint(private val jdbc:JdbcTemplate,private val shortage:FinanceStocktakeShortageSubject,
    private val surplus:FinanceStocktakeSurplusSubject,private val approvals:ApprovalPersistencePort,private val clock:Clock):ApprovalDecisionConstraint {
    override fun supports(subjectType:String)=subjectType==STOCKTAKE_POSTING_SUBJECT
    override fun canDecide(actor:UUID,context:ApprovalDecisionContext,decision:ApprovalDecisionType):Boolean {
        if(!supports(context.subjectType)||context.requestState!=ApprovalRequestState.PENDING||actor==context.requesterUserId||
            !approvals.isActiveOrganizationMember(context.organizationId,actor,clock.instant()))return false
        val negative=shortage.current(context.organizationId,context.subjectId)
        if(negative!=null)return negative.subjectVersion==context.subjectVersion&&negative.policyKey==context.policyKey&&
            negative.policyVersion==context.policyVersion&&negative.preparedBy==context.requesterUserId
        val p=surplus.current(context.organizationId,context.subjectId)?:return false
        if(p.subjectVersion!=context.subjectVersion||p.policyKey!=context.policyKey||p.policyVersion!=context.policyVersion||
            p.preparedBy!=context.requesterUserId)return false
        if(decision!=ApprovalDecisionType.APPROVE)return true
        return jdbc.queryForObject("""SELECT EXISTS(SELECT 1 FROM finance_stocktake_review_delivery WHERE approval_request_id=? AND reviewer_user_id=?
            AND organization_id=? AND proposal_id=? AND subject_version=? AND evidence_id=? AND evidence_sha256=?)""",Boolean::class.java,
            context.requestId,actor,context.organizationId,context.subjectId,context.subjectVersion,p.evidenceId,p.evidenceSha256)==true
    }
}

@RestController
class FinanceStocktakeSurplusController(private val service:FinanceStocktakeSurplusService,private val reviews:FinanceStocktakeSurplusReviewService,
    private val sessions:IdentitySessionService) {
    private fun actor(http:HttpServletRequest):UUID=HiltechRequestContext.current(http).identityId?.let{runCatching{UUID.fromString(it)}.getOrNull()}
        ?:throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun auth(jwt:Jwt,installation:UUID,key:String,op:UUID){
        IdempotencyKeyContract.requireMatches(key,op)
        sessions.requireRecentReauthentication(sessions.requireCurrentAccess(jwt,installation))
    }
    @GetMapping("/v1/finance/organizations/{orgId}/stocktake-surpluses/{adjustmentId}")
    fun work(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable adjustmentId:UUID,@RequestParam currency:String)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.work(actor(http),orgId,adjustmentId,currency))
    @PostMapping("/v1/finance/organizations/{orgId}/stocktake-surpluses/{adjustmentId}")
    fun prepare(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable adjustmentId:UUID,@AuthenticationPrincipal jwt:Jwt,
        @RequestHeader("X-Device-Installation-Id") installation:UUID,@RequestHeader("Idempotency-Key") key:String,@RequestBody body:StocktakeSurplusPrepare):ResponseEntity<StocktakeSurplusWork>{
        auth(jwt,installation,key,body.operationId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.prepare(actor(http),orgId,adjustmentId,body,HiltechRequestContext.current(http).correlationId))
    }
    @PostMapping("/v1/finance/organizations/{orgId}/stocktake-surplus-proposals/{proposalId}/request-review")
    fun requestReview(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable proposalId:UUID,@AuthenticationPrincipal jwt:Jwt,
        @RequestHeader("X-Device-Installation-Id") installation:UUID,@RequestHeader("Idempotency-Key") key:String,@RequestBody body:StocktakeShortageReviewCommand):ResponseEntity<StocktakeSurplusWork>{
        auth(jwt,installation,key,body.operationId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.requestReview(actor(http),orgId,proposalId,body,HiltechRequestContext.current(http).correlationId))
    }
    @GetMapping("/v1/finance/stocktake-surplus-reviews/{approvalId}")
    fun detail(http:HttpServletRequest,@PathVariable approvalId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reviews.detail(actor(http),approvalId))
    @GetMapping("/v1/finance/stocktake-surplus-reviews/{approvalId}/document")
    fun document(http:HttpServletRequest,@PathVariable approvalId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reviews.document(actor(http),approvalId))
}
