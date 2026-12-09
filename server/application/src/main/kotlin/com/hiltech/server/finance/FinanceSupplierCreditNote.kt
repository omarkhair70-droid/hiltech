package com.hiltech.server.finance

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
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

data class SupplierCreditNoteSourceDto(
    val responseId: UUID, val payableJournalId: UUID, val poCode: String, val invoiceNumber: String, val currency: String,
    val unitCode: String, val promisedQuantity: String, val remainingQuantity: String,
)
data class SupplierCreditNoteDto(
    val id: UUID, val responseId: UUID, val payableJournalId: UUID, val quantity: String, val currency: String,
    val netAmount: String, val taxAmount: String, val grossAmount: String, val reference: String, val lineReference: String,
    val state: String = "ACCOUNTING_REVIEW_REQUIRED",
    val canRequestReview: Boolean = false, val reviewId: UUID? = null,
    val canAttachProof: Boolean = false, val evidenceId: UUID? = null,
    val postingState: String? = null, val posting: SupplierCreditPostingReceipt? = null,
    val revisesId: UUID? = null, val supersededBy: UUID? = null, val revisionReason: String? = null, val canRevise: Boolean = false,
)
data class SupplierCreditNotePage(
    val organizationId: UUID, val sources: List<SupplierCreditNoteSourceDto>, val notes: List<SupplierCreditNoteDto>,
    val postingPeriods: List<SupplierCreditPeriod> = emptyList(),
)
data class RecordSupplierCreditNote(
    val operationId: UUID, val responseId: UUID, val payableJournalId: UUID, val quantity: String,
    val netAmount: String, val taxAmount: String, val reference: String, val lineReference: String,
    val revisesId: UUID? = null, val revisionReason: String? = null,
)

@Service
class FinanceSupplierCreditNoteService(
    private val jdbc: JdbcTemplate, private val authority: SupplierPaymentApprovalSource,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
    private val review: SupplierCreditNoteReviewService,
    private val posting: FinanceSupplierCreditPosting,
) {
    private fun requireAuthority(actor: UUID,org: UUID) {
        if (!authority.authorized(actor,org,"preparer")) creditHidden()
    }

    @Transactional(readOnly=true)
    fun page(actor: UUID,org: UUID): SupplierCreditNotePage {
        val canPrepare=authority.authorized(actor,org,"preparer")
        val canPost=posting.canOperate(actor,org)
        if(!canPrepare && !canPost) creditHidden()
        val sources=if(!canPrepare) emptyList() else jdbc.query("""SELECT * FROM finance_supplier_credit_note_source WHERE organization_id=?
            AND remaining_quantity>0 ORDER BY response_id LIMIT 100""".trimIndent(),{ r,_ ->
            SupplierCreditNoteSourceDto(r.getObject("response_id",UUID::class.java),r.getObject("payable_journal_id",UUID::class.java),
                r.getString("po_code"),r.getString("invoice_number"),r.getString("currency").trim(),r.getString("unit_code"),
                r.getBigDecimal("promised_quantity").toPlainString(),r.getBigDecimal("remaining_quantity").toPlainString())
        },org)
        val notes=jdbc.query("""SELECT n.*,v.id AS review_id,x.id AS superseded_by,(c.id IS NOT NULL) AS revisable
            FROM finance_supplier_credit_note_intake n
            LEFT JOIN finance_supplier_credit_note_review v ON v.organization_id=n.organization_id AND v.credit_note_id=n.id
            LEFT JOIN finance_supplier_credit_note_intake x ON x.organization_id=n.organization_id AND x.revises_id=n.id
            LEFT JOIN finance_supplier_credit_note_revisable c ON c.organization_id=n.organization_id AND c.id=n.id
            WHERE n.organization_id=? ORDER BY n.recorded_at DESC,n.id LIMIT 100""".trimIndent(),{ r,_ ->
            val superseded=r.getObject("superseded_by",UUID::class.java)
            val requester=r.getObject("recorded_by",UUID::class.java)
            val row=SupplierCreditNoteDto(r.getObject("id",UUID::class.java),r.getObject("response_id",UUID::class.java),
                r.getObject("payable_journal_id",UUID::class.java),r.getBigDecimal("quantity").toPlainString(),r.getString("currency").trim(),
                r.getBigDecimal("net_amount").toPlainString(),r.getBigDecimal("tax_amount").toPlainString(),
                r.getBigDecimal("gross_amount").toPlainString(),r.getString("credit_note_reference"),r.getString("credit_note_line_reference"),
                revisesId=r.getObject("revises_id",UUID::class.java),supersededBy=superseded,revisionReason=r.getString("revision_reason"),
                canRevise=canPrepare && requester==actor && r.getBoolean("revisable"))
            val entry=if(superseded!=null) row.copy(state="SUPERSEDED")
                else review.annotate(actor,org,row,r.getObject("review_id",UUID::class.java),requester)
            val posted=posting.receipt(org,entry.id)
            when {
                posted!=null -> entry.copy(state="POSTED",posting=posted)
                canPost && entry.state=="APPROVED_UNPOSTED" -> entry.copy(postingState=posting.eligibility(actor,org,entry.id))
                else -> entry
            }
        },org)
        return SupplierCreditNotePage(org,sources,notes,if(canPost) posting.periods(org) else emptyList())
    }

    @Transactional
    fun record(actor: UUID,org: UUID,input: RecordSupplierCreditNote,correlation: String): SupplierCreditNotePage {
        requireAuthority(actor,org)
        val qty=input.quantity.trim().takeIf { Regex("""[0-9]{1,14}(\.[0-9]{1,6})?""").matches(it) }
            ?.toBigDecimalOrNull()?.takeIf { it.signum()>0 } ?: creditInvalid()
        val net=supplierInstructionAmount(input.netAmount) ?: creditInvalid()
        val tax=input.taxAmount.trim().takeIf { Regex("""[0-9]{1,18}(\.[0-9]{1,6})?""").matches(it) }
            ?.toBigDecimalOrNull() ?: creditInvalid()
        val ref=input.reference.trim().takeIf { it.length in 3..180 && it.none { c -> c.code<32 } } ?: creditInvalid()
        val line=input.lineReference.trim().takeIf { it.length in 1..100 && it.none { c -> c.code<32 } } ?: creditInvalid()
        val correction=input.revisionReason?.trim()?.takeIf { it.length in 1..500 && it.none { c -> c.code<32 } }
        if ((input.revisesId==null)!=(correction==null) || (input.revisionReason!=null && correction==null)) creditInvalid()
        val id=UUID.nameUUIDFromBytes("supplier-credit-intake:${input.operationId}".encodeToByteArray())
        val action="FINANCE_SUPPLIER_CREDIT_NOTE_RECORDED"
        try {
            commands.execute(IdempotentCommandSpec(input.operationId,actor,action,"FINANCE_SUPPLIER_CREDIT_NOTE",id,
                IdempotencyKeyContract.fingerprint("$org|$input"),correlation)) {
                requireAuthority(actor,org)
                val inserted=jdbc.update("""
                    INSERT INTO finance_supplier_credit_note_intake(id,operation_id,organization_id,response_id,payable_journal_id,
                        supplier_organization_id,currency,quantity,net_amount,tax_amount,credit_note_reference,credit_note_line_reference,
                        recorded_by,recorded_at,correlation_id,revises_id,revision_reason)
                    SELECT ?,?,s.organization_id,s.response_id,s.payable_journal_id,s.supplier_organization_id,s.currency,?,?,?,?,?,?,?,?,?,?
                    FROM finance_supplier_credit_note_source s WHERE s.organization_id=? AND s.response_id=? AND s.payable_journal_id=?
                """.trimIndent(),id,input.operationId,qty,net,tax,ref,line,actor,clock.instant().atOffset(ZoneOffset.UTC),correlation,
                    input.revisesId,correction,org,input.responseId,input.payableJournalId)
                if(inserted!=1) creditStale()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType="FINANCE_SUPPLIER_CREDIT_NOTE",
                    targetId=id,occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { creditStale() }
        return page(actor,org)
    }
}

@RestController
class FinanceSupplierCreditNoteController(private val service: FinanceSupplierCreditNoteService) {
    @GetMapping("/v1/finance/organizations/{org}/supplier-credit-notes")
    fun page(http: HttpServletRequest,@PathVariable org: UUID)=noStore(service.page(actor(http),org))
    @PostMapping("/v1/finance/organizations/{org}/supplier-credit-notes")
    fun record(http: HttpServletRequest,@PathVariable org: UUID,@RequestBody input: RecordSupplierCreditNote): ResponseEntity<SupplierCreditNotePage> {
        val ctx=HiltechRequestContext.current(http)
        IdempotencyKeyContract.requireMatches(ctx.idempotencyKey,input.operationId)
        return noStore(service.record(actor(http),org,input,ctx.correlationId))
    }
    private fun actor(http: HttpServletRequest)=HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Sign in first.",HttpStatus.UNAUTHORIZED)
    private fun <T> noStore(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}
private fun creditHidden():Nothing=throw ProductApiException("SUPPLIER_CREDIT_UNAVAILABLE","Authorized finance preparer required.",HttpStatus.NOT_FOUND)
private fun creditInvalid():Nothing=throw ProductApiException("SUPPLIER_CREDIT_INVALID","Check quantity, credit amount and document line.",HttpStatus.UNPROCESSABLE_ENTITY)
private fun creditStale():Nothing=throw ProductApiException("SUPPLIER_CREDIT_STALE","Reload the original payable and credit source.",HttpStatus.CONFLICT)
