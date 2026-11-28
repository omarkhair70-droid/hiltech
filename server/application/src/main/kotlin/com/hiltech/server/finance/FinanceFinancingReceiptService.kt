package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalRequestState
import com.hiltech.server.approval.ApprovalSubjectRef
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.IdempotencyKeyContract
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.IdempotentCommandOutcome
import com.hiltech.server.platform.IdempotentCommandSpec
import com.hiltech.server.platform.ProductApiException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

data class FinancingReceiptBegin(val operationId:UUID,val financingSourceId:UUID,val bankStatementLineId:UUID,val amount:String,val movementKind:String="RECEIPT")
data class FinancingReceiptPrepare(val operationId:UUID,val evidenceId:UUID,val evidenceSha256:String)
data class FinancingReceiptOperation(val operationId:UUID)
data class FinancingSourceChoice(val id:UUID,val agreementReference:String,val funderReference:String,val financingKind:String,
    val currency:String,val remainingAmount:String)
data class FinancingSourcePage(val organizationId:UUID,val offset:Int,val records:List<FinancingSourceChoice>,val hasMore:Boolean,val movementKind:String="RECEIPT")
data class FinancingBankChoice(val id:UUID,val reference:String,val bookedOn:String,val bankName:String,val currency:String,val availableAmount:String)
data class FinancingBankPage(val organizationId:UUID,val sourceId:UUID,val offset:Int,val records:List<FinancingBankChoice>,val hasMore:Boolean,val movementKind:String="RECEIPT")
data class FinancingReceiptStatus(val draft:FinancingReceiptDraft,val state:String,val approvalRequestId:UUID?=null,
    val recordId:UUID?=null,val evidenceId:UUID?=null,val replayed:Boolean=false,
    val bankTransferInitiated:Boolean=false)
@Service
class FinanceFinancingReceiptService(private val jdbc:JdbcTemplate,private val subject:FinanceFinancingReceiptSubject,
    private val engine:ApprovalEngineService,private val commands:IdempotentCommandExecutor,
    private val audit:AuditEventWriter,private val clock:Clock) {
    private fun unavailable():Nothing=throw ProductApiException("FINANCE_FINANCING_RECEIPT_UNAVAILABLE",
        "Current finance source, document or authority unavailable.",HttpStatus.NOT_FOUND)
    private fun stale():Nothing=throw ProductApiException("FINANCE_FINANCING_RECEIPT_STALE",
        "Financing agreement, bank capacity, proof or review changed.",HttpStatus.CONFLICT)
    private fun requireAccess(actor:UUID,org:UUID,operator:Boolean){if(!subject.allowed(actor,org,operator))unavailable()}
    private fun ownDraft(actor:UUID,org:UUID,id:UUID):FinancingReceiptDraft{
        requireAccess(actor,org,false)
        return subject.draft(org,id)?.takeIf{it.preparedBy==actor}?:unavailable()
    }
    private fun lock(d:FinancingReceiptDraft){
        if(jdbc.query("SELECT id FROM finance_financing_source WHERE organization_id=? AND id=? FOR UPDATE",
            {r,_->r.getObject(1,UUID::class.java)},d.organizationId,d.sourceId).singleOrNull()!=d.sourceId)stale()
        if(jdbc.query("SELECT id FROM finance_bank_statement_intake_line WHERE organization_id=? AND id=? FOR UPDATE",
            {r,_->r.getObject(1,UUID::class.java)},d.organizationId,d.bankLineId).singleOrNull()!=d.bankLineId)stale()
    }
    private fun recordAudit(actor:UUID,id:UUID,action:String,correlation:String){
        audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType="FINANCE_FINANCING_RECEIPT",targetId=id,
            occurredAt=clock.instant(),correlationId=correlation,reason="SOURCE_BOUND_FINANCING_RECEIPT_NO_TRANSFER"))
    }
    @Transactional(readOnly=true)
    fun sources(actor:UUID,org:UUID,offset:Int,movement:String="RECEIPT"):FinancingSourcePage{
        requireAccess(actor,org,false)
        if(subject.reviewBinding(org,actor)==null||offset !in 0..1_000_000)unavailable()
        val cap=when(movement){"RECEIPT"->"f.remaining_authorized_amount";"PRINCIPAL_REPAY"->"f.repayable_amount";else->unavailable()}
        val rows=jdbc.query("""SELECT f.id,f.agreement_reference,f.funder_reference,f.source_kind,f.currency,$cap
            FROM finance_financing_receipt_balance f JOIN finance_gl_account g ON g.organization_id=f.organization_id AND g.id=f.control_account_id
            WHERE f.organization_id=? AND $cap>0 AND g.state='APPROVED'
              AND g.account_kind=CASE WHEN f.source_kind='OWNER_CAPITAL' THEN 'EQUITY' ELSE 'OTHER_LIABILITY' END
              AND (g.currency IS NULL OR g.currency=f.currency)
            ORDER BY f.agreement_reference,f.id LIMIT 51 OFFSET ?""",{r,_->FinancingSourceChoice(r.getObject(1,UUID::class.java),
            r.getString(2),r.getString(3),r.getString(4),r.getString(5).trim(),r.getBigDecimal(6).stripTrailingZeros().toPlainString())},org,offset)
        return FinancingSourcePage(org,offset,rows.take(50),rows.size>50,movement)
    }
    @Transactional(readOnly=true)
    fun banks(actor:UUID,org:UUID,source:UUID,offset:Int,movement:String="RECEIPT"):FinancingBankPage{
        requireAccess(actor,org,false)
        if(subject.reviewBinding(org,actor)==null||offset !in 0..1_000_000)unavailable()
        val flow=when(movement){"RECEIPT"->"CREDIT";"PRINCIPAL_REPAY"->"DEBIT";else->unavailable()}
        val cap=if(movement=="RECEIPT")"f.remaining_authorized_amount"
            else "CASE WHEN f.source_kind IN('OWNER_LOAN','EXTERNAL_LOAN') THEN finance_financing_repayable_principal(f.organization_id,f.id,b.booked_on,ts.at_time) ELSE 0 END"
        val rows=jdbc.query("""SELECT b.id,b.external_transaction_id,b.booked_on,a.bank_name,b.currency,
             least($cap,b.amount-coalesce(x.used,0)) AS available
            FROM finance_financing_receipt_balance f
            JOIN finance_gl_account g ON g.organization_id=f.organization_id AND g.id=f.control_account_id
            JOIN finance_bank_statement_intake_line b ON b.organization_id=f.organization_id AND b.currency=f.currency AND b.flow=?
            CROSS JOIN (SELECT ?::timestamptz AS at_time) ts
            LEFT JOIN LATERAL (SELECT sum(u.amount) AS used FROM finance_bank_committed_usage u
                WHERE u.organization_id=b.organization_id AND u.bank_statement_line_id=b.id) x ON true
            JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id AND a.state='APPROVED'
            JOIN finance_bank_statement_intake h ON h.organization_id=b.organization_id AND h.id=b.intake_id
            JOIN evidence e ON e.organization_id=h.organization_id AND e.id=h.statement_evidence_id
            JOIN evidence_upload_session u ON u.evidence_id=e.id
            WHERE f.organization_id=? AND f.id=? AND ($cap)>0 AND b.amount-coalesce(x.used,0)>0
              AND g.state='APPROVED' AND g.account_kind=CASE WHEN f.source_kind='OWNER_CAPITAL' THEN 'EQUITY' ELSE 'OTHER_LIABILITY' END
              AND (g.currency IS NULL OR g.currency=f.currency)
              AND b.booked_on<=? AND h.imported_at<=?
              AND e.target_type='FINANCE_BANK_STATEMENT_INTAKE' AND e.target_id=h.proposal_id
              AND e.storage_state='READY' AND u.state='READY' AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
              AND e.object_key_ref IS NOT NULL AND e.sha256=h.statement_sha256 AND e.sha256=u.expected_sha256
              AND e.size_bytes=u.expected_size_bytes AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY'
              AND e.evidence_type_code='FINANCE_BANK_STATEMENT_INTAKE' AND e.security_scan_class='BANK_CANONICAL_CSV' AND e.content_type='text/csv'
              AND NOT EXISTS(SELECT 1 FROM finance_bank_reconciliation_record r WHERE r.organization_id=b.organization_id AND r.intake_id=b.intake_id)
              AND NOT EXISTS(SELECT 1 FROM finance_gl_opening_journal o WHERE o.organization_id=f.organization_id AND o.currency=f.currency AND b.booked_on<o.opening_date)
            ORDER BY b.booked_on DESC,b.id LIMIT 51 OFFSET ?""",{r,_->FinancingBankChoice(r.getObject(1,UUID::class.java),
            r.getString(2),r.getDate(3).toLocalDate().toString(),r.getString(4),r.getString(5).trim(),
            r.getBigDecimal(6).stripTrailingZeros().toPlainString())},flow,clock.instant().atOffset(ZoneOffset.UTC),org,source,
            java.time.LocalDate.ofInstant(clock.instant(),ZoneOffset.UTC),clock.instant().atOffset(ZoneOffset.UTC),offset)
        return FinancingBankPage(org,source,offset,rows.take(50),rows.size>50,movement)
    }
    @Transactional(readOnly=true)
    fun ownReceipts(actor:UUID,org:UUID):List<FinancingReceiptStatus>{
        requireAccess(actor,org,false)
        return jdbc.query("""SELECT id FROM finance_financing_receipt_draft WHERE organization_id=? AND prepared_by_user_id=?
            ORDER BY created_at DESC,id LIMIT 100""",{r,_->r.getObject(1,UUID::class.java)},org,actor).map{status(actor,org,it)}
    }
    @Transactional
    fun begin(actor:UUID,org:UUID,input:FinancingReceiptBegin,correlation:String):FinancingReceiptDraft{
        requireAccess(actor,org,false)
        if(subject.reviewBinding(org,actor)==null)unavailable()
        val amount=financingReceiptAmount(input.amount)?:unavailable()
        if(input.movementKind !in setOf("RECEIPT","PRINCIPAL_REPAY"))unavailable()
        val target=UUID.nameUUIDFromBytes(("hiltech:financing-receipt-draft:"+input.operationId).toByteArray(Charsets.UTF_8))
        val fingerprint=IdempotencyKeyContract.fingerprint((listOf<Any>(org,input.financingSourceId,input.bankStatementLineId,amount.toPlainString())+(if(input.movementKind=="RECEIPT")emptyList() else listOf(input.movementKind))).joinToString("|"))
        commands.execute(IdempotentCommandSpec(input.operationId,actor,"FINANCE_FINANCING_RECEIPT_DRAFTED",
            "FINANCE_FINANCING_RECEIPT",target,fingerprint,correlation)){
            val first=subject.basis(org,input.financingSourceId,input.bankStatementLineId,amount,input.movementKind)?:stale()
            val d=FinancingReceiptDraft(target,org,input.financingSourceId,input.bankStatementLineId,amount.toPlainString(),first.currency,actor,movementKind=input.movementKind)
            lock(d)
            if(subject.basis(org,d.sourceId,d.bankLineId,amount,d.movementKind)!=first||subject.reviewBinding(org,actor)==null)stale()
            check(jdbc.update("""INSERT INTO finance_financing_receipt_draft(id,operation_id,organization_id,financing_source_id,
                bank_statement_line_id,amount,currency,prepared_by_user_id,created_at,movement_kind) VALUES(?,?,?,?,?,?,?,?,?,?)""",
                target,input.operationId,org,d.sourceId,d.bankLineId,amount,d.currency,actor,clock.instant().atOffset(ZoneOffset.UTC),d.movementKind)==1)
            recordAudit(actor,target,"FINANCE_FINANCING_RECEIPT_DRAFTED",correlation)
            IdempotentCommandOutcome("FINANCE_FINANCING_RECEIPT_DRAFTED","""{"id":"$target"}""")
        }
        return ownDraft(actor,org,target)
    }
    @Transactional
    fun prepare(actor:UUID,org:UUID,id:UUID,input:FinancingReceiptPrepare,correlation:String):FinancingReceiptStatus{
        val d=ownDraft(actor,org,id)
        val fingerprint=IdempotencyKeyContract.fingerprint(listOf(org,id,input.evidenceId,input.evidenceSha256).joinToString("|"))
        val result=commands.execute(IdempotentCommandSpec(input.operationId,actor,"FINANCE_FINANCING_RECEIPT_PROPOSED",
            "FINANCE_FINANCING_RECEIPT",id,fingerprint,correlation)){
            lock(d)
            val snap=subject.verified(d,input.evidenceId,input.evidenceSha256)?:stale()
            if(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM finance_financing_receipt_proposal WHERE organization_id=? AND id=?)",
                Boolean::class.java,org,id)==true)stale()
            check(jdbc.update("""INSERT INTO finance_financing_receipt_proposal(id,operation_id,organization_id,financing_source_id,
                bank_statement_line_id,evidence_id,evidence_sha256,amount,currency,review_version,policy_key,prepared_by_user_id,created_at,movement_kind)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",id,input.operationId,org,d.sourceId,d.bankLineId,input.evidenceId,input.evidenceSha256,
                BigDecimal(d.amount),d.currency,snap.version,snap.policyKey,actor,clock.instant().atOffset(ZoneOffset.UTC),d.movementKind)==1)
            recordAudit(actor,id,"FINANCE_FINANCING_RECEIPT_PROPOSED",correlation)
            IdempotentCommandOutcome("FINANCE_FINANCING_RECEIPT_PROPOSED","""{"id":"$id"}""")
        }
        return status(actor,org,id).copy(replayed=result.replayed)
    }
    fun review(actor:UUID,org:UUID,id:UUID,op:UUID,correlation:String):FinancingReceiptStatus{
        val d=ownDraft(actor,org,id)
        val snap=subject.current(org,id)?:stale()
        val ref=ApprovalSubjectRef(org,FINANCING_RECEIPT_SUBJECT,id,snap.version)
        val old=engine.subjectStatus(ref,snap.policyKey)
        if(old!=null)return FinancingReceiptStatus(d,old.state.name,old.approvalRequestId,evidenceId=snap.evidenceId,replayed=true)
        val requested=engine.requestException(actorUserId=actor,operationId=op,subject=ref,policyKey=snap.policyKey,
            reasonCode="FINANCE_FINANCING_RECEIPT_REVIEW",safeReasonSummary=null,correlationId=correlation,allowAuthorityBypass=false)
        if(!requested.approvalRequired||requested.approvalRequestId==null||requested.state!=ApprovalRequestState.PENDING||
            requested.policyKey!=snap.policyKey||requested.policyVersion!=snap.policyVersion)unavailable()
        return FinancingReceiptStatus(d,"PENDING",requested.approvalRequestId,evidenceId=snap.evidenceId,replayed=requested.replayed)
    }
    @Transactional
    fun record(actor:UUID,org:UUID,id:UUID,op:UUID,correlation:String):FinancingReceiptStatus{
        requireAccess(actor,org,true)
        val d=subject.draft(org,id)?:unavailable()
        if(d.preparedBy==actor)unavailable()
        val rid=UUID.nameUUIDFromBytes(("hiltech:financing-receipt-record:"+op).toByteArray(Charsets.UTF_8))
        val fingerprint=IdempotencyKeyContract.fingerprint(listOf(org,id).joinToString("|"))
        val outcome=commands.execute(IdempotentCommandSpec(op,actor,"FINANCE_FINANCING_RECEIPT_RECORDED",
            "FINANCE_FINANCING_RECEIPT_RECORD",rid,fingerprint,correlation)){
            lock(d)
            val snap=subject.current(org,id)?:stale()
            val approved=engine.subjectStatus(ApprovalSubjectRef(org,FINANCING_RECEIPT_SUBJECT,id,snap.version),snap.policyKey)
                ?.takeIf{it.state==ApprovalRequestState.APPROVED&&it.subjectVersion==snap.version}?:unavailable()
            val approval=approved.approvalRequestId?:unavailable()
            // SubjectStatus deliberately contains no policy version. Recheck the persisted
            // approval against the current binding as well as the exact subject version.
            if(jdbc.queryForObject("""SELECT EXISTS(SELECT 1 FROM approval_request
                WHERE organization_id=? AND id=? AND subject_type=? AND subject_id=?
                  AND subject_version=? AND policy_key=? AND policy_version=? AND state='APPROVED')""",
                Boolean::class.java,org,approval,FINANCING_RECEIPT_SUBJECT,id,snap.version,snap.policyKey,snap.policyVersion)!=true)stale()
            check(jdbc.update("""INSERT INTO finance_financing_receipt_record(id,operation_id,organization_id,proposal_id,financing_source_id,
                bank_statement_line_id,evidence_id,approval_request_id,amount,currency,recorded_by_user_id,recorded_at,correlation_id,movement_kind)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",rid,op,org,id,d.sourceId,d.bankLineId,snap.evidenceId,approval,
                BigDecimal(d.amount),d.currency,actor,clock.instant().atOffset(ZoneOffset.UTC),correlation,d.movementKind)==1)
            recordAudit(actor,rid,"FINANCE_FINANCING_RECEIPT_RECORDED",correlation)
            IdempotentCommandOutcome("FINANCE_FINANCING_RECEIPT_RECORDED","""{"id":"$rid"}""")
        }
        return status(actor,org,id).takeIf{it.recordId==rid}?.copy(replayed=outcome.replayed)?:stale()
    }
    @Transactional(readOnly=true)
    fun status(actor:UUID,org:UUID,id:UUID):FinancingReceiptStatus{
        val d=subject.draft(org,id)?:unavailable()
        if(!(d.preparedBy==actor&&subject.allowed(actor,org,false))&&!subject.allowed(actor,org,true))unavailable()
        jdbc.query("""SELECT id,approval_request_id,evidence_id FROM finance_financing_receipt_record WHERE organization_id=? AND proposal_id=?""",
            {r,_->FinancingReceiptStatus(d,"RECORDED",r.getObject("approval_request_id",UUID::class.java),
                r.getObject("id",UUID::class.java),r.getObject("evidence_id",UUID::class.java))},org,id).singleOrNull()?.let{return it}
        val snap=subject.current(org,id)
        if(snap==null){
            val exists=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM finance_financing_receipt_proposal WHERE organization_id=? AND id=?)",Boolean::class.java,org,id)==true
            return FinancingReceiptStatus(d,if(exists)"STALE" else "DRAFT")
        }
        val a=engine.subjectStatus(ApprovalSubjectRef(org,FINANCING_RECEIPT_SUBJECT,id,snap.version),snap.policyKey)
        return FinancingReceiptStatus(d,a?.state?.name?:"PROPOSED",a?.approvalRequestId,evidenceId=snap.evidenceId)
    }
    @Transactional(readOnly=true)
    fun operatorQueue(actor:UUID,org:UUID):List<FinancingReceiptStatus>{
        requireAccess(actor,org,true)
        return jdbc.query("""SELECT d.id FROM finance_financing_receipt_draft d JOIN finance_financing_receipt_proposal p
            ON p.organization_id=d.organization_id AND p.id=d.id WHERE d.organization_id=? AND d.prepared_by_user_id<>?
            AND NOT EXISTS(SELECT 1 FROM finance_financing_receipt_record r WHERE r.organization_id=p.organization_id AND r.proposal_id=p.id)
            AND EXISTS(SELECT 1 FROM approval_request a WHERE a.organization_id=p.organization_id AND a.subject_type=? AND a.subject_id=p.id
                AND a.subject_version=p.review_version AND a.policy_key=p.policy_key AND a.state='APPROVED')
            ORDER BY p.created_at,p.id LIMIT 100""",{r,_->r.getObject(1,UUID::class.java)},org,actor,FINANCING_RECEIPT_SUBJECT)
            .map{status(actor,org,it)}.filter{it.state=="APPROVED"}
    }
}
@RestController
class FinanceFinancingReceiptController(private val service:FinanceFinancingReceiptService){
    private fun actor(http:HttpServletRequest)=HiltechRequestContext.current(http).identityId?.let{runCatching{UUID.fromString(it)}.getOrNull()}
        ?:throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun correlation(http:HttpServletRequest,op:UUID):String{
        val ctx=HiltechRequestContext.current(http);IdempotencyKeyContract.requireMatches(ctx.idempotencyKey,op);return ctx.correlationId
    }
    @GetMapping("/v1/finance/organizations/{orgId}/financing-receipts/source-choices")
    fun sources(http:HttpServletRequest,@PathVariable orgId:UUID,@RequestParam(defaultValue="0") offset:Int,@RequestParam(defaultValue="RECEIPT") movementKind:String)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.sources(actor(http),orgId,offset,movementKind))
    @GetMapping("/v1/finance/organizations/{orgId}/financing-receipts/bank-choices")
    fun banks(http:HttpServletRequest,@PathVariable orgId:UUID,@RequestParam sourceId:UUID,@RequestParam(defaultValue="0") offset:Int,@RequestParam(defaultValue="RECEIPT") movementKind:String)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.banks(actor(http),orgId,sourceId,offset,movementKind))
    @GetMapping("/v1/finance/organizations/{orgId}/financing-receipts/mine")
    fun mine(http:HttpServletRequest,@PathVariable orgId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.ownReceipts(actor(http),orgId))
    @PostMapping("/v1/finance/organizations/{orgId}/financing-receipts")
    fun begin(http:HttpServletRequest,@PathVariable orgId:UUID,@RequestBody body:FinancingReceiptBegin)=
        service.begin(actor(http),orgId,body,correlation(http,body.operationId))
    @PostMapping("/v1/finance/organizations/{orgId}/financing-receipts/{id}/prepare")
    fun prepare(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable id:UUID,@RequestBody body:FinancingReceiptPrepare)=
        service.prepare(actor(http),orgId,id,body,correlation(http,body.operationId))
    @PostMapping("/v1/finance/organizations/{orgId}/financing-receipts/{id}/request-review")
    fun review(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable id:UUID,@RequestBody body:FinancingReceiptOperation)=
        service.review(actor(http),orgId,id,body.operationId,correlation(http,body.operationId))
    @PostMapping("/v1/finance/organizations/{orgId}/financing-receipts/{id}/record")
    fun record(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable id:UUID,@RequestBody body:FinancingReceiptOperation)=
        service.record(actor(http),orgId,id,body.operationId,correlation(http,body.operationId))
    @GetMapping("/v1/finance/organizations/{orgId}/financing-receipts/{id}")
    fun status(http:HttpServletRequest,@PathVariable orgId:UUID,@PathVariable id:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.status(actor(http),orgId,id))
    @GetMapping("/v1/finance/organizations/{orgId}/financing-receipts/operator-queue")
    fun queue(http:HttpServletRequest,@PathVariable orgId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.operatorQueue(actor(http),orgId))
}
