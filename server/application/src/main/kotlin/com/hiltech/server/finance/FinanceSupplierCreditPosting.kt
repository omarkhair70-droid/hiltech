package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.currentOperationalAuthority
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.IdempotencyKeyContract
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.IdempotentCommandOutcome
import com.hiltech.server.platform.IdempotentCommandSpec
import com.hiltech.server.platform.ProductApiException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.env.Environment
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

data class PostSupplierCredit(val operationId: UUID, val periodId: UUID)
data class SupplierCreditPeriod(val id: UUID, val from: String, val through: String)
data class SupplierCreditPostingReceipt(
    val id: UUID, val noteId: UUID, val periodId: UUID, val payableJournalId: UUID, val currency: String,
    val inventoryCredit: String, val taxCredit: String, val payableDebit: String,
)

@Service
class FinanceSupplierCreditPosting(
    private val jdbc: JdbcTemplate, private val postingPolicy: FinanceApJournalPostingApprovalSubject,
    private val operational: OperationalAuthorityPort, private val approvals: ApprovalPersistencePort,
    private val env: Environment, private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter, private val clock: Clock,
) {
    internal fun canOperate(actor: UUID, org: UUID): Boolean {
        val setting = "hiltech.finance.ap-posting.operator-authority-key"
        return postingPolicy.enabled() &&
            currentOperationalAuthority(operational, approvals, actor, org, setting, env.getProperty(setting), clock.instant()) != null
    }

    internal fun periods(org: UUID): List<SupplierCreditPeriod> {
        val date = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        return jdbc.query("""
            SELECT p.id,p.date_start,p.date_end FROM finance_gl_period p WHERE p.organization_id=? AND p.state='OPEN'
                AND ? BETWEEN p.date_start AND p.date_end AND NOT EXISTS (
                    SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=p.organization_id AND c.period_id=p.id
                ) ORDER BY p.date_start,p.id
        """.trimIndent(), { r, _ -> SupplierCreditPeriod(r.getObject(1, UUID::class.java), r.getString(2), r.getString(3)) }, org, date)
    }

    internal fun eligibility(actor: UUID, org: UUID, note: UUID): String = jdbc.query("""
        SELECT CASE
          WHEN b.preparer=? OR b.reviewer=? THEN 'SEPARATE_OPERATOR_REQUIRED'
          WHEN b.carrying_amount IS NULL OR b.net_amount<>b.carrying_amount THEN 'CARRYING_AMOUNT_REVIEW_REQUIRED'
          WHEN b.tax_amount>0 AND b.prior_tax_credits+b.tax_amount>b.original_recoverable_tax THEN 'TAX_BASIS_EXCEEDED'
          WHEN b.net_amount+b.tax_amount+coalesce((SELECT sum(i.reserved_amount) FROM finance_supplier_instruction_control i
               WHERE i.organization_id=b.organization_id AND i.payable_journal_id=b.payable_journal_id AND i.handoff_recorded),0)>b.outstanding_amount
              THEN 'AVAILABLE_PAYABLE_EXCEEDED'
          ELSE 'READY' END AS state
        FROM finance_supplier_credit_posting_basis b WHERE b.organization_id=? AND b.note_id=?
    """.trimIndent(), { r, _ -> r.getString(1) }, actor, actor, org, note).singleOrNull() ?: "POSTING_BASIS_UNAVAILABLE"

    internal fun receipt(org: UUID, note: UUID): SupplierCreditPostingReceipt? = jdbc.query("""
        SELECT id,note_id,period_id,payable_journal_id,currency,carrying_amount,tax_amount
        FROM finance_supplier_credit_posted WHERE organization_id=? AND note_id=?
    """.trimIndent(), { r, _ ->
        val carrying = r.getBigDecimal(6)
        val tax = r.getBigDecimal(7)
        SupplierCreditPostingReceipt(r.getObject(1, UUID::class.java), r.getObject(2, UUID::class.java),
            r.getObject(3, UUID::class.java), r.getObject(4, UUID::class.java), r.getString(5).trim(),
            carrying.toPlainString(), tax.toPlainString(), carrying.add(tax).toPlainString())
    }, org, note).singleOrNull()

    @Transactional
    fun post(actor: UUID, org: UUID, note: UUID, input: PostSupplierCredit, correlation: String): SupplierCreditPostingReceipt {
        if (!canOperate(actor, org)) creditPostingDenied()
        val journal = UUID.nameUUIDFromBytes("supplier-credit-post:${input.operationId}".encodeToByteArray())
        val action = "FINANCE_SUPPLIER_CREDIT_POSTED"
        try {
            commands.execute(IdempotentCommandSpec(input.operationId, actor, action, "FINANCE_SUPPLIER_CREDIT_NOTE", note,
                IdempotencyKeyContract.fingerprint("$org|$note|${input.periodId}"), correlation)) {
                if (!canOperate(actor, org)) creditPostingDenied()
                if (periods(org).none { it.id == input.periodId } || eligibility(actor, org, note) != "READY") creditPostingStale()
                val rows = jdbc.update("""
                    INSERT INTO finance_supplier_credit_posted(id,operation_id,organization_id,note_id,approval_request_id,
                        payable_journal_id,period_id,dispatch_movement_id,source_movement_id,stock_item_id,payable_account_id,
                        inventory_account_id,tax_account_id,quantity,carrying_amount,tax_amount,currency,posted_by,posted_at,correlation_id)
                    SELECT ?,?,b.organization_id,b.note_id,b.approval_request_id,b.payable_journal_id,?,b.dispatch_movement_id,
                        b.source_movement_id,b.stock_item_id,b.payable_account_id,b.inventory_account_id,b.tax_account_id,
                        b.quantity,b.carrying_amount,b.tax_amount,b.currency,?,?,?
                    FROM finance_supplier_credit_posting_basis b WHERE b.organization_id=? AND b.note_id=?
                """.trimIndent(), journal, input.operationId, input.periodId, actor, clock.instant().atOffset(ZoneOffset.UTC), correlation, org, note)
                if (rows != 1) creditPostingStale()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = "FINANCE_SUPPLIER_CREDIT_NOTE",
                    targetId = note, occurredAt = clock.instant(), correlationId = correlation, newStateRef = "POSTED"))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            creditPostingStale()
        }
        return receipt(org, note)?.takeIf { it.id == journal && it.periodId == input.periodId } ?: creditPostingStale()
    }
}

@RestController
class FinanceSupplierCreditPostingController(private val posting: FinanceSupplierCreditPosting) {
    @PostMapping("/v1/finance/organizations/{org}/supplier-credit-notes/{note}/post")
    fun post(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable note: UUID, @RequestBody input: PostSupplierCredit): ResponseEntity<SupplierCreditPostingReceipt> {
        val context = HiltechRequestContext.current(http)
        val actor = context.identityId?.let(UUID::fromString)
            ?: throw ProductApiException("UNAUTHENTICATED", "Finance identity required.", HttpStatus.UNAUTHORIZED)
        IdempotencyKeyContract.requireMatches(context.idempotencyKey, input.operationId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(posting.post(actor, org, note, input, context.correlationId))
    }
}

private fun creditPostingDenied(): Nothing = throw ProductApiException(
    "SUPPLIER_CREDIT_POSTING_UNAVAILABLE", "Authorized accounts-payable operator required.", HttpStatus.NOT_FOUND,
)
private fun creditPostingStale(): Nothing = throw ProductApiException(
    "SUPPLIER_CREDIT_POSTING_STALE", "Reload the approved note, available payable, carrying cost and fiscal period.", HttpStatus.CONFLICT,
)
