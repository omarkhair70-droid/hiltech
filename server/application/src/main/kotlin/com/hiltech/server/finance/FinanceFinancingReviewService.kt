package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalDecisionConstraint
import com.hiltech.server.approval.ApprovalDecisionContext
import com.hiltech.server.approval.ApprovalDecisionType
import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalReadService
import com.hiltech.server.approval.ApprovalRequestState
import com.hiltech.server.documents.EvidenceStorageAccessPort
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.ProductApiException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

private const val FINANCING_PROOF_MAX=10L*1024*1024
data class FinancingReviewDetail(val approvalRequestId:UUID,val subjectVersion:Long,val policyVersion:Int,
    val draft:FinancingReceiptDraft,val evidenceId:UUID,val evidenceSha256:String,val contentType:String,val sizeBytes:Long,
    val authorizedAmount:String,val bankAmount:String)
data class FinancingReviewDocument(val approvalRequestId:UUID,val subjectVersion:Long,val evidenceId:UUID,
    val sha256:String,val contentType:String,val sizeBytes:Long,val base64:String)
data class FinancingReviewCompleted(val approvalRequestId:UUID,val subjectId:UUID,val subjectVersion:Long,
    val state:String,val completedAt:String)
private data class FinancingReviewSource(val detail:FinancingReviewDetail,val objectKey:String)
internal fun financingReviewBytesMatch(bytes:ByteArray,expectedSize:Long,expectedHash:String):Boolean=
    expectedSize in 1..FINANCING_PROOF_MAX&&bytes.size.toLong()==expectedSize&&
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}==expectedHash

/** The normal assigned-approval authorization remains the source of reviewer access. */
@Service
class FinanceFinancingReviewService(private val jdbc:JdbcTemplate,private val approvals:ApprovalPersistencePort,
    private val readService:ApprovalReadService,private val subject:FinanceFinancingReceiptSubject,
    private val storage:EvidenceStorageAccessPort,private val clock:Clock){
    private fun denied():Nothing=throw ProductApiException("FINANCE_FINANCING_REVIEW_UNAVAILABLE",
        "Current assigned financing review is unavailable.",HttpStatus.NOT_FOUND)
    private fun source(actor:UUID,id:UUID):FinancingReviewSource{
        val assigned=approvals.loadPendingAssignedRequest(id)?.takeIf{it.subjectType==FINANCING_RECEIPT_SUBJECT&&
            it.state==ApprovalRequestState.PENDING&&it.requesterUserId!=actor}?:denied()
        val authorized=readService.one(actor,id)
        if(authorized.subjectId!=assigned.subjectId.toString()||authorized.subjectVersion!=assigned.subjectVersion||
            authorized.policyVersion!=assigned.policyVersion||!approvals.isActiveOrganizationMember(assigned.organizationId,actor,clock.instant()))denied()
        val current=subject.current(assigned.organizationId,assigned.subjectId)?.takeIf{
            it.version==assigned.subjectVersion&&it.policyKey==assigned.policyKey&&it.policyVersion==assigned.policyVersion&&
            it.draft.preparedBy==assigned.requesterUserId}?:denied()
        return jdbc.query("""SELECT e.object_key_ref,e.content_type,e.size_bytes,f.authorized_amount,b.amount AS bank_amount
            FROM finance_financing_receipt_proposal p JOIN evidence e ON e.organization_id=p.organization_id AND e.id=p.evidence_id
            JOIN finance_financing_source f ON f.organization_id=p.organization_id AND f.id=p.financing_source_id
            JOIN finance_bank_statement_intake_line b ON b.organization_id=p.organization_id AND b.id=p.bank_statement_line_id
            WHERE p.organization_id=? AND p.id=? AND e.id=? AND e.sha256=? AND e.storage_state='READY'
              AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY'
              AND e.size_bytes BETWEEN 1 AND ? AND e.content_type IN('application/pdf','image/png','image/jpeg')
              AND e.object_key_ref IS NOT NULL""",{r,_->FinancingReviewSource(
                FinancingReviewDetail(id,current.version,current.policyVersion,current.draft,current.evidenceId,current.evidenceHash,
                    r.getString("content_type"),r.getLong("size_bytes"),r.getBigDecimal("authorized_amount").stripTrailingZeros().toPlainString(),
                    r.getBigDecimal("bank_amount").stripTrailingZeros().toPlainString()),r.getString("object_key_ref"))},
            assigned.organizationId,assigned.subjectId,current.evidenceId,current.evidenceHash,FINANCING_PROOF_MAX).singleOrNull()?:denied()
    }
    @Transactional(readOnly=true)
    fun detail(actor:UUID,id:UUID):FinancingReviewDetail=source(actor,id).detail
    @Transactional
    fun document(actor:UUID,id:UUID):FinancingReviewDocument{
        val s=source(actor,id);val d=s.detail
        val bytes=runCatching{storage.readRestrictedObject(s.objectKey,d.sizeBytes)}.getOrNull()
            ?:throw ProductApiException("FINANCING_PROOF_STORAGE_UNAVAILABLE","Verified document unavailable.",HttpStatus.SERVICE_UNAVAILABLE,retryable=true)
        if(!financingReviewBytesMatch(bytes,d.sizeBytes,d.evidenceSha256))throw ProductApiException(
            "FINANCING_PROOF_CHANGED","Document bytes do not match the approved source.",HttpStatus.CONFLICT)
        if(source(actor,id)!=s)denied()
        jdbc.update("""INSERT INTO finance_financing_review_delivery(approval_request_id,reviewer_user_id,organization_id,proposal_id,
            subject_version,evidence_id,evidence_sha256,delivered_at) VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(approval_request_id,reviewer_user_id) DO NOTHING""",
            id,actor,d.draft.organizationId,d.draft.id,d.subjectVersion,d.evidenceId,d.evidenceSha256,clock.instant().atOffset(ZoneOffset.UTC))
        return FinancingReviewDocument(id,d.subjectVersion,d.evidenceId,d.evidenceSha256,d.contentType,d.sizeBytes,Base64.getEncoder().encodeToString(bytes))
    }
    @Transactional(readOnly=true)
    fun completed(actor:UUID,id:UUID):FinancingReviewCompleted{
        return jdbc.query("""SELECT a.organization_id,a.subject_id,a.subject_version,a.state,a.completed_at
            FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id AND d.subject_version=a.subject_version
            WHERE a.id=? AND a.subject_type=? AND d.actor_user_id=? AND a.completed_at IS NOT NULL
              AND ((a.state='APPROVED' AND d.decision='APPROVE') OR (a.state='REJECTED' AND d.decision='REJECT')
                   OR (a.state='CHANGE_REQUESTED' AND d.decision='REQUEST_CHANGE'))""",{r,_->
            r.getObject("organization_id",UUID::class.java) to FinancingReviewCompleted(id,r.getObject("subject_id",UUID::class.java),
                r.getLong("subject_version"),r.getString("state"),r.getTimestamp("completed_at").toInstant().toString())},
            id,FINANCING_RECEIPT_SUBJECT,actor).singleOrNull()?.takeIf{
            approvals.isActiveOrganizationMember(it.first,actor,clock.instant())}?.second?:denied()
    }
}

/** This source constraint applies even to a direct generic approval API call. */
@Component
class FinanceFinancingReviewConstraint(private val jdbc:JdbcTemplate,private val subject:FinanceFinancingReceiptSubject,
    private val approvals:ApprovalPersistencePort,private val clock:Clock):ApprovalDecisionConstraint{
    override fun supports(subjectType:String)=subjectType==FINANCING_RECEIPT_SUBJECT
    override fun canDecide(actor:UUID,context:ApprovalDecisionContext,decision:ApprovalDecisionType):Boolean{
        if(!supports(context.subjectType)||actor==context.requesterUserId||
            !approvals.isActiveOrganizationMember(context.organizationId,actor,clock.instant()))return false
        val current=subject.current(context.organizationId,context.subjectId)?:return false
        if(current.version!=context.subjectVersion||current.policyKey!=context.policyKey||
            current.policyVersion!=context.policyVersion||current.draft.preparedBy!=context.requesterUserId)return false
        if(decision!=ApprovalDecisionType.APPROVE)return true
        return jdbc.queryForObject("""SELECT EXISTS(SELECT 1 FROM finance_financing_review_delivery
            WHERE approval_request_id=? AND reviewer_user_id=? AND organization_id=? AND proposal_id=?
              AND subject_version=? AND evidence_id=? AND evidence_sha256=?)""",Boolean::class.java,
            context.requestId,actor,context.organizationId,context.subjectId,context.subjectVersion,
            current.evidenceId,current.evidenceHash)==true
    }
}

@RestController
class FinanceFinancingReviewController(private val service:FinanceFinancingReviewService){
    private fun actor(http:HttpServletRequest)=HiltechRequestContext.current(http).identityId?.let{runCatching{UUID.fromString(it)}.getOrNull()}
        ?:throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    @GetMapping("/v1/finance/financing-receipt-reviews/{approvalId}")
    fun detail(http:HttpServletRequest,@PathVariable approvalId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.detail(actor(http),approvalId))
    @GetMapping("/v1/finance/financing-receipt-reviews/{approvalId}/document")
    fun document(http:HttpServletRequest,@PathVariable approvalId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.document(actor(http),approvalId))
    @GetMapping("/v1/finance/financing-receipt-reviews/{approvalId}/completed")
    fun completed(http:HttpServletRequest,@PathVariable approvalId:UUID)=
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.completed(actor(http),approvalId))
}
