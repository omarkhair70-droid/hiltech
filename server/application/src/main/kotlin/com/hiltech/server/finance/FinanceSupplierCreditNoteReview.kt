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
import com.hiltech.server.documents.EvidenceStorageAccessPort
import com.hiltech.server.documents.ProtectedDocumentRasterizer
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
import org.springframework.web.bind.annotation.RestController
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import java.util.UUID

const val CREDIT_NOTE_REVIEW_SUBJECT = "FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW"
private const val CREDIT_POLICY = "FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW"
private const val CREDIT_REVIEWER = "FINANCE_SUPPLIER_CREDIT_NOTE_REVIEWER"
data class RequestSupplierCreditReview(val operationId: UUID, val evidenceId: UUID)
data class SupplierCreditReviewDto(
    val id: UUID, val note: SupplierCreditNoteDto, val invoiceNumber: String,
    val poCode: String, val state: String, val evidenceId: UUID? = null,
)
data class SupplierCreditProofPage(val reviewId: UUID, val evidenceId: UUID, val index: Int, val pageCount: Int, val pngBase64: String)
internal data class SupplierCreditProof(val id: UUID, val hash: String, val objectKey: String, val size: Long)

internal data class CreditNoteReviewSource(
    val note: SupplierCreditNoteDto, val author: UUID, val hash: String,
    val invoice: String, val po: String,
)
internal data class CreditNoteReviewSnapshot(
    val subject: ApprovalSubjectRef, val note: UUID, val hash: String,
    val author: UUID, val policy: Int, val binding: UUID, val bindingVersion: Long,
    val evidenceId: UUID?, val evidenceHash: String?,
)

@Component
class SupplierCreditNoteApprovalSource(
    private val jdbc: JdbcTemplate, private val authority: SupplierPaymentApprovalSource,
    private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun reviewer(org: UUID, author: UUID): Triple<Int,UUID,Long>? {
        val at=clock.instant()
        val p=approvals.loadActivePolicy(org,CREDIT_POLICY,at)?.takeIf {
            it.organizationId==org && it.mode==ApprovalPolicyMode.SINGLE && it.approvalRequired && it.authorityKey==CREDIT_REVIEWER
        } ?: return null
        val b=approvals.resolveCurrentAuthority(org,CREDIT_REVIEWER,at)?.takeIf {
            it.organizationId==org && it.authorityKey==CREDIT_REVIEWER && it.principalType.name=="USER" &&
                it.principalId!=author && approvals.isActiveOrganizationMember(org,it.principalId,at)
        } ?: return null
        return Triple(p.versionNumber,b.id,b.version)
    }

    internal fun currentNote(org:UUID,note:UUID)=jdbc.query("""
        SELECT n.*,j.ledger_fingerprint_sha256,s.invoice_number,s.po_code
        FROM finance_supplier_credit_note_current n
        JOIN finance_supplier_credit_note_source s ON s.organization_id=n.organization_id AND s.response_id=n.response_id
            AND s.payable_journal_id=n.payable_journal_id AND s.currency=n.currency
        JOIN finance_ap_posted_journal j ON j.organization_id=n.organization_id AND j.id=n.payable_journal_id
        WHERE n.organization_id=? AND n.id=?
    """.trimIndent(),{r,_->
        CreditNoteReviewSource(SupplierCreditNoteDto(r.getObject("id",UUID::class.java),r.getObject("response_id",UUID::class.java),
            r.getObject("payable_journal_id",UUID::class.java),r.getBigDecimal("quantity").toPlainString(),r.getString("currency").trim(),
            r.getBigDecimal("net_amount").toPlainString(),r.getBigDecimal("tax_amount").toPlainString(),
            r.getBigDecimal("gross_amount").toPlainString(),r.getString("credit_note_reference"),r.getString("credit_note_line_reference")),
            r.getObject("recorded_by",UUID::class.java),r.getString("ledger_fingerprint_sha256"),r.getString("invoice_number"),r.getString("po_code"))
    },org,note).singleOrNull()

    internal fun snapshot(org:UUID,id:UUID)=jdbc.query("SELECT * FROM finance_supplier_credit_note_review WHERE organization_id=? AND id=?",{r,_->
        CreditNoteReviewSnapshot(ApprovalSubjectRef(org,CREDIT_NOTE_REVIEW_SUBJECT,id,r.getLong("subject_version")),
            r.getObject("credit_note_id",UUID::class.java),r.getString("payable_fingerprint"),r.getObject("prepared_by",UUID::class.java),
            r.getInt("policy_version"),r.getObject("reviewer_binding_id",UUID::class.java),r.getLong("reviewer_binding_version"),
            r.getObject("evidence_id",UUID::class.java),r.getString("evidence_sha256"))
    },org,id).singleOrNull()

    internal fun proof(org:UUID,note:UUID) = proofRows(org,note).firstOrNull()
    internal fun proof(org:UUID,note:UUID,id:UUID) = proofRows(org,note,id).singleOrNull()
    private fun proofRows(org:UUID,note:UUID,id:UUID?=null):List<SupplierCreditProof> {
        val filter=if(id==null) "" else " AND evidence_id=?"
        val args=listOfNotNull(org,note,id).toTypedArray()
        return jdbc.query("""
            SELECT evidence_id,sha256,object_key_ref,size_bytes FROM finance_supplier_credit_note_ready_proof
            WHERE organization_id=? AND note_id=?$filter ORDER BY finalized_at DESC,evidence_id LIMIT 1
        """.trimIndent(),{r,_->SupplierCreditProof(r.getObject(1,UUID::class.java),r.getString(2),r.getString(3),r.getLong(4))},*args)
    }

    override fun supports(subjectType:String)=subjectType==CREDIT_NOTE_REVIEW_SUBJECT
    override fun isCurrent(subject:ApprovalSubjectRef):Boolean {
        if(!supports(subject.subjectType)) return false
        val x=snapshot(subject.organizationId,subject.subjectId)?.takeIf{it.subject==subject} ?: return false
        val n=currentNote(subject.organizationId,x.note) ?: return false
        val verified=x.evidenceId?.let { proof(subject.organizationId,x.note,it) }
        return n.author==x.author && n.hash==x.hash && authority.authorized(x.author,subject.organizationId,"preparer") &&
            reviewer(subject.organizationId,x.author)==Triple(x.policy,x.binding,x.bindingVersion) &&
            (x.evidenceId==null || (verified!=null && verified.hash==x.evidenceHash))
    }
    override fun canDecide(actor:UUID,context:ApprovalDecisionContext,decision:ApprovalDecisionType):Boolean {
        if(actor==context.requesterUserId || context.policyKey!=CREDIT_POLICY ||
            !isCurrent(ApprovalSubjectRef(context.organizationId,context.subjectType,context.subjectId,context.subjectVersion))) return false
        if(decision!=ApprovalDecisionType.APPROVE) return true
        val current=snapshot(context.organizationId,context.subjectId) ?: return false
        val proof=current.evidenceId ?: return false
        return jdbc.queryForObject("SELECT supplier_credit_document_seen(?,?,?,CAST(? AS char(64)))",
            Boolean::class.java,context.requestId,actor,proof,current.evidenceHash)==true
    }
}

@Service
class SupplierCreditNoteReviewService(
    private val jdbc:JdbcTemplate,private val source:SupplierCreditNoteApprovalSource,
    private val authority:SupplierPaymentApprovalSource,private val approvals:ApprovalEngineService,
    private val stores:ApprovalPersistencePort,private val reads:ApprovalReadService,
    private val commands:IdempotentCommandExecutor,private val audit:AuditEventWriter,private val clock:Clock,
    private val storage:EvidenceStorageAccessPort,
) {
    internal fun annotate(actor:UUID,org:UUID,note:SupplierCreditNoteDto,reviewId:UUID?,recordedBy:UUID):SupplierCreditNoteDto {
        if(reviewId==null) {
            val canAttach=actor==recordedBy && authority.authorized(actor,org,"preparer") && source.currentNote(org,note.id)!=null
            val proof=if(canAttach) source.proof(org,note.id) else null
            return note.copy(canAttachProof=canAttach, evidenceId=proof?.id,
                canRequestReview=proof!=null && source.reviewer(org,actor)!=null)
        }
        val row=source.snapshot(org,reviewId) ?: return note.copy(state="REVIEW_UNAVAILABLE")
        val state=approvals.subjectStatus(row.subject,CREDIT_POLICY)?.state?.name ?: "REVIEW_UNAVAILABLE"
        return note.copy(state=when {
            state=="APPROVED" && row.evidenceId==null -> "LEGACY_APPROVAL_PROOF_REQUIRED"
            state=="APPROVED" -> "APPROVED_UNPOSTED"
            else -> state
        },reviewId=reviewId,evidenceId=row.evidenceId)
    }

    @Transactional
    fun request(actor:UUID,org:UUID,note:UUID,input:RequestSupplierCreditReview,correlation:String):SupplierCreditReviewDto {
        if(!authority.authorized(actor,org,"preparer")) reviewHidden()
        val id=UUID.nameUUIDFromBytes("supplier-credit-review:${input.operationId}".encodeToByteArray())
        val action="FINANCE_SUPPLIER_CREDIT_REVIEW_REQUESTED"
        try {
            commands.execute(IdempotentCommandSpec(input.operationId,actor,action,CREDIT_NOTE_REVIEW_SUBJECT,id,
                IdempotencyKeyContract.fingerprint("$org|$note|$input"),correlation)) {
                val n=source.currentNote(org,note)?.takeIf{it.author==actor} ?: reviewStale()
                val reviewer=source.reviewer(org,actor) ?: reviewHidden()
                val proof=source.proof(org,note,input.evidenceId) ?: reviewStale()
                val version=ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest("$n|$reviewer|${proof.id}|${proof.hash}".encodeToByteArray())).long.and(Long.MAX_VALUE).coerceAtLeast(1)
                jdbc.update("""
                    INSERT INTO finance_supplier_credit_note_review(id,operation_id,organization_id,credit_note_id,payable_fingerprint,
                        subject_version,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at,evidence_id,evidence_sha256)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(),id,input.operationId,org,note,n.hash,version,reviewer.first,reviewer.second,reviewer.third,
                    actor,clock.instant().atOffset(ZoneOffset.UTC),proof.id,proof.hash)
                val ref=ApprovalSubjectRef(org,CREDIT_NOTE_REVIEW_SUBJECT,id,version)
                val result=approvals.requestException(actor,UUID.nameUUIDFromBytes("supplier-credit-approval:$id".encodeToByteArray()),
                    ref,CREDIT_POLICY,CREDIT_POLICY,null,correlation,allowAuthorityBypass=false)
                if(result.state!=ApprovalRequestState.PENDING || result.approvalRequestId==null || result.policyVersion!=reviewer.first) reviewStale()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=CREDIT_NOTE_REVIEW_SUBJECT,
                    targetId=id,occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch(_:DataIntegrityViolationException){reviewStale()}
        val row=source.snapshot(org,id) ?: reviewStale()
        val n=source.currentNote(org,row.note) ?: reviewStale()
        return SupplierCreditReviewDto(id,n.note,n.invoice,n.po,approvals.subjectStatus(row.subject,CREDIT_POLICY)?.state?.name ?: "REVIEW_UNAVAILABLE",row.evidenceId)
    }

    @Transactional(readOnly=true)
    fun review(actor:UUID,approval:UUID):SupplierCreditReviewDto {
        val a=stores.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType==CREDIT_NOTE_REVIEW_SUBJECT && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: reviewHidden()
        reads.one(actor,approval)
        val row=source.snapshot(a.organizationId,a.subjectId)?.takeIf {
            it.subject.subjectVersion==a.subjectVersion && source.isCurrent(it.subject)
        } ?: reviewStale()
        val n=source.currentNote(a.organizationId,row.note) ?: reviewStale()
        return SupplierCreditReviewDto(row.subject.subjectId,n.note,n.invoice,n.po,"PENDING",row.evidenceId)
    }

    @Transactional
    fun documentPage(actor:UUID,approval:UUID,index:Int):SupplierCreditProofPage {
        if(index !in 0..499) reviewStale()
        val detail=review(actor,approval)
        val request=stores.loadPendingAssignedRequest(approval) ?: reviewHidden()
        val id=detail.evidenceId ?: reviewStale()
        val proof=source.proof(request.organizationId,detail.note.id,id) ?: reviewStale()
        val bytes=runCatching { storage.readRestrictedObject(proof.objectKey,proof.size) }.getOrNull()
            ?: throw ProductApiException("SUPPLIER_CREDIT_PROOF_UNAVAILABLE","Private credit note is unavailable.",HttpStatus.SERVICE_UNAVAILABLE,retryable=true)
        val hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        if(bytes.size.toLong()!=proof.size || hash!=proof.hash) reviewStale()
        val raster=runCatching { ProtectedDocumentRasterizer.render(bytes,"application/pdf",index) }.getOrElse { reviewStale() }
        if(review(actor,approval)!=detail) reviewStale()
        jdbc.update("""
            INSERT INTO finance_supplier_credit_review_page(approval_request_id,reviewer_id,review_id,evidence_id,sha256,page_index,page_count,accessed_at)
            VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(approval_request_id,reviewer_id,page_index) DO NOTHING
        """.trimIndent(),approval,actor,detail.id,id,proof.hash,index,raster.pageCount,clock.instant().atOffset(ZoneOffset.UTC))
        return SupplierCreditProofPage(detail.id,id,index,raster.pageCount,Base64.getEncoder().encodeToString(raster.png))
    }
}

@RestController
class SupplierCreditNoteReviewController(private val service:SupplierCreditNoteReviewService) {
    @PostMapping("/v1/finance/organizations/{org}/supplier-credit-notes/{note}/review")
    fun request(http:HttpServletRequest,@PathVariable org:UUID,@PathVariable note:UUID,@RequestBody input:RequestSupplierCreditReview):ResponseEntity<SupplierCreditReviewDto> {
        val c=HiltechRequestContext.current(http)
        IdempotencyKeyContract.requireMatches(c.idempotencyKey,input.operationId)
        return noStore(service.request(actor(http),org,note,input,c.correlationId))
    }
    @GetMapping("/v1/supplier-credit-note-reviews/{approval}")
    fun review(http:HttpServletRequest,@PathVariable approval:UUID)=noStore(service.review(actor(http),approval))
    @GetMapping("/v1/supplier-credit-note-reviews/{approval}/pages/{index}")
    fun proof(http:HttpServletRequest,@PathVariable approval:UUID,@PathVariable index:Int)=noStore(service.documentPage(actor(http),approval,index))

    private fun actor(http:HttpServletRequest)=HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Sign in first.",HttpStatus.UNAUTHORIZED)
    private fun <T> noStore(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}
private fun reviewHidden():Nothing=throw ProductApiException("SUPPLIER_CREDIT_REVIEW_UNAVAILABLE","Independent reviewer and authorized preparer required.",HttpStatus.NOT_FOUND)
private fun reviewStale():Nothing=throw ProductApiException("SUPPLIER_CREDIT_REVIEW_STALE","Reload the exact credit document and payable.",HttpStatus.CONFLICT)
