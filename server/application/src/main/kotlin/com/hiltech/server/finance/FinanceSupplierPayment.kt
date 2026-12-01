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
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

const val SUPPLIER_PAYMENT_SUBJECT = "FINANCE_SUPPLIER_PAYMENT"
private const val SIGNOFF_POLICY = "FINANCE_SUPPLIER_PAYMENT_SIGNOFF"
private const val SIGNER = "FINANCE_SUPPLIER_PAYMENT_SIGNATORY"
private const val CASH_ROUTE = "hiltech.finance.cash-allocation"

data class PrepareSupplierPayment(
    val operationId: UUID, val payableJournalId: UUID, val bankAccountId: UUID, val amount: String,
    val verifiedBeneficiaryReference: String, val signingMandateReference: String,
)
data class RecordSupplierPaymentEvent(
    val operationId: UUID, val expectedVersion: Int, val action: String, val reference: String, val allocationId: UUID? = null,
)
data class SupplierPaymentBank(val id: UUID, val currency: String, val label: String)
data class SupplierPaymentAllocation(val id: UUID, val reference: String, val amount: String)
data class SupplierPaymentEventDto(val number: Int, val action: String, val reference: String, val recordedAt: String)
data class SupplierPaymentDto(
    val id: UUID, val journalId: UUID, val supplier: String, val bank: String, val currency: String, val amount: String,
    val beneficiaryReference: String, val mandateReference: String, val confirmedAmount: String, val postedAmount: String,
    val state: String, val version: Int, val actions: List<String>,
    val bankDebits: List<SupplierPaymentAllocation> = emptyList(), val events: List<SupplierPaymentEventDto> = emptyList(),
    val voidedAllocationAmount: String = "0", val voidReversalPostedAmount: String = "0",
    val payableCorrectionHeld: Boolean = false,
)
data class SupplierPaymentPage(
    val organizationId: UUID, val canPrepare: Boolean, val bankAccounts: List<SupplierPaymentBank>, val instructions: List<SupplierPaymentDto>,
)
internal data class SupplierPaymentSourceJournal(val hash: String, val currency: String, val outstanding: BigDecimal)
internal data class SupplierPaymentSnapshot(
    val subject: ApprovalSubjectRef, val hash: String, val author: UUID, val account: UUID, val policy: Int, val binder: UUID,
    val bindingVersion: Long, val amount: BigDecimal, val handedOff: Boolean, val closed: Boolean, val data: SupplierPaymentDto,
)

internal fun supplierInstructionAmount(raw: String): BigDecimal? =
    raw.trim().takeIf { Regex("""\d{1,18}(\.\d{1,6})?""").matches(it) }
        ?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }

@Component
class SupplierPaymentApprovalSource(
    private val jdbc: JdbcTemplate, private val approvals: ApprovalPersistencePort, private val operational: OperationalAuthorityPort,
    private val environment: Environment, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun authorized(actor: UUID, org: UUID, operation: String): Boolean {
        if (!environment.getProperty("$CASH_ROUTE.enabled", Boolean::class.java, false)) return false
        val key = "$CASH_ROUTE.$operation-authority-key"
        return currentOperationalAuthority(operational, approvals, actor, org, key, environment.getProperty(key), clock.instant()) != null
    }

    internal fun signer(org: UUID, author: UUID): Triple<Int, UUID, Long>? {
        val at = clock.instant()
        val policy = approvals.loadActivePolicy(org, SIGNOFF_POLICY, at)?.takeIf {
            it.organizationId == org && it.approvalRequired && it.mode == ApprovalPolicyMode.SINGLE && it.authorityKey == SIGNER
        } ?: return null
        val b = approvals.resolveCurrentAuthority(org, SIGNER, at)?.takeIf {
            it.organizationId == org && it.authorityKey == SIGNER && it.principalType.name == "USER" &&
                it.principalId != author && approvals.isActiveOrganizationMember(org, it.principalId, at)
        } ?: return null
        return Triple(policy.versionNumber, b.id, b.version)
    }

    internal fun journal(org: UUID, id: UUID) = jdbc.query("""
        SELECT j.ledger_fingerprint_sha256,j.currency,b.outstanding_amount FROM finance_ap_posted_journal j
        JOIN finance_ap_ar_source_balance b ON b.organization_id=j.organization_id AND b.journal_id=j.id AND b.source_kind='AP'
        WHERE j.organization_id=? AND j.id=? AND NOT b.reversed AND b.outstanding_amount IS NOT NULL
    """.trimIndent(), { r, _ -> SupplierPaymentSourceJournal(r.getString(1), r.getString(2).trim(), r.getBigDecimal(3)) }, org, id).singleOrNull()

    internal fun bankAccounts(org: UUID): List<SupplierPaymentBank> = jdbc.query("""
        SELECT id,currency,bank_name || ' · ' || masked_account_reference AS label
        FROM finance_bank_account_register WHERE organization_id=? AND state='APPROVED' ORDER BY bank_name,id
    """.trimIndent(), { r, _ -> SupplierPaymentBank(r.paymentId("id"), r.getString("currency").trim(), r.getString("label")) }, org)

    internal fun rows(org: UUID) = jdbc.query("$select WHERE i.organization_id=? ORDER BY i.prepared_at DESC,i.id LIMIT 100", { r, _ -> row(r) }, org)

    internal fun one(org: UUID, id: UUID) = jdbc.query("$select WHERE i.organization_id=? AND i.id=?", { r, _ -> row(r) }, org, id).singleOrNull()

    internal fun correctionRequired(org: UUID, journalId: UUID): Boolean = jdbc.queryForObject(
        "SELECT EXISTS(SELECT 1 FROM finance_supplier_instruction_correction WHERE organization_id=? AND payable_journal_id=? AND voided_amount>0)",
        Boolean::class.java, org, journalId,
    ) == true

    internal fun bindingCurrent(s: SupplierPaymentSnapshot) =
        signer(s.subject.organizationId, s.author) == Triple(s.policy, s.binder, s.bindingVersion)

    override fun supports(subjectType: String) = subjectType == SUPPLIER_PAYMENT_SUBJECT

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val s = one(subject.organizationId, subject.subjectId)?.takeIf { it.subject == subject && !it.closed && !it.handedOff } ?: return false
        val j = journal(subject.organizationId, s.data.journalId) ?: return false
        return j.hash == s.hash && j.currency == s.data.currency && j.outstanding >= s.amount && bindingCurrent(s) &&
            authorized(s.author, subject.organizationId, "preparer") &&
            bankAccounts(subject.organizationId).any { it.id == s.account && it.currency == j.currency } &&
            !correctionRequired(subject.organizationId, s.data.journalId)
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor != context.requesterUserId && context.policyKey == SIGNOFF_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))

    private val select = """
        SELECT i.*,COALESCE(x.voided_amount,0) AS voided_amount,COALESCE(x.reversal_posted_amount,0) AS reversal_posted_amount,
            c.display_name AS supplier,b.bank_name || ' · ' || b.masked_account_reference AS bank_name
        FROM finance_supplier_instruction_control i JOIN finance_ap_ar_source_balance o
            ON o.journal_id=i.payable_journal_id AND o.organization_id=i.organization_id AND o.source_kind='AP'
        JOIN organization c ON c.id=o.counterparty_id
        JOIN finance_bank_account_register b ON b.organization_id=i.organization_id AND b.id=i.bank_account_id
        LEFT JOIN finance_supplier_instruction_correction x ON x.organization_id=i.organization_id AND x.instruction_id=i.id
    """.trimIndent()

    private fun row(r: ResultSet): SupplierPaymentSnapshot {
        val id = r.paymentId("id")
        val amount = r.getBigDecimal("amount")
        return SupplierPaymentSnapshot(ApprovalSubjectRef(r.paymentId("organization_id"), SUPPLIER_PAYMENT_SUBJECT, id, r.getLong("subject_version")),
            r.getString("payable_fingerprint"), r.paymentId("prepared_by"), r.paymentId("bank_account_id"), r.getInt("policy_version"),
            r.paymentId("signer_binding_id"), r.getLong("signer_binding_version"), amount, r.getBoolean("handoff_recorded"), r.getBoolean("closed"),
            SupplierPaymentDto(id, r.paymentId("payable_journal_id"), r.getString("supplier"), r.getString("bank_name"),
                r.getString("currency").trim(), amount.toPlainString(), r.getString("beneficiary_reference"), r.getString("signing_mandate_reference"),
                r.getBigDecimal("confirmed_amount").toPlainString(), r.getBigDecimal("posted_amount").toPlainString(), "UNDECIDED", r.getInt("event_number"), emptyList(),
                voidedAllocationAmount = r.getBigDecimal("voided_amount").toPlainString(),
                voidReversalPostedAmount = r.getBigDecimal("reversal_posted_amount").toPlainString()))
    }
}

@Service
class FinanceSupplierPaymentService(
    private val jdbc: JdbcTemplate, private val source: SupplierPaymentApprovalSource, private val approvals: ApprovalEngineService,
    private val stores: ApprovalPersistencePort, private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun page(actor: UUID, org: UUID): SupplierPaymentPage {
        val preparer = source.authorized(actor, org, "preparer")
        val operator = source.authorized(actor, org, "operator")
        if (!preparer && !operator) paymentHidden()
        return SupplierPaymentPage(org, preparer && source.signer(org, actor) != null, source.bankAccounts(org),
            source.rows(org).map { view(it, preparer, operator) })
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): SupplierPaymentDto {
        val a = stores.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType == SUPPLIER_PAYMENT_SUBJECT && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: paymentHidden()
        reads.one(actor, approval)
        val i = source.one(a.organizationId, a.subjectId)?.takeIf {
            it.subject.subjectVersion == a.subjectVersion && source.isCurrent(it.subject)
        } ?: paymentStale()
        return i.data.copy(state = "PENDING")
    }

    @Transactional
    fun prepare(actor: UUID, org: UUID, input: PrepareSupplierPayment, correlation: String): SupplierPaymentDto {
        if (!source.authorized(actor, org, "preparer")) paymentHidden()
        val id = paymentUuid("supplier-instruction:${input.operationId}")
        val amount = supplierInstructionAmount(input.amount) ?: paymentInvalid()
        val beneficiary = paymentText(input.verifiedBeneficiaryReference, 8)
        val mandate = paymentText(input.signingMandateReference, 8)
        write(actor, id, input.operationId, "FINANCE_SUPPLIER_PAYMENT_PREPARED", "$org|$input", correlation) {
            val journal = source.journal(org, input.payableJournalId) ?: paymentStale()
            val signer = source.signer(org, actor) ?: paymentHidden()
            if (source.correctionRequired(org, input.payableJournalId)) paymentStale()
            if (journal.outstanding < amount || source.bankAccounts(org).none { it.id == input.bankAccountId && it.currency == journal.currency })
                paymentInvalid()
            val digest = MessageDigest.getInstance("SHA-256").digest("$input|${journal.hash}|$signer".encodeToByteArray())
            val version = ByteBuffer.wrap(digest).long.and(Long.MAX_VALUE).coerceAtLeast(1)
            jdbc.update("""
                INSERT INTO finance_supplier_payment_instruction(id,organization_id,payable_journal_id,bank_account_id,payable_fingerprint,
                    currency,amount,beneficiary_reference,signing_mandate_reference,subject_version,policy_version,signer_binding_id,
                    signer_binding_version,prepared_by,prepared_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), id, org, input.payableJournalId, input.bankAccountId, journal.hash, journal.currency, amount,
                beneficiary, mandate, version, signer.first, signer.second, signer.third, actor, clock.instant().atOffset(ZoneOffset.UTC))
            val result = approvals.requestException(actor, paymentUuid("supplier-signoff:$id"), ApprovalSubjectRef(org, SUPPLIER_PAYMENT_SUBJECT, id, version),
                SIGNOFF_POLICY, "FINANCE_SUPPLIER_PAYMENT_SIGNOFF", null, correlation, allowAuthorityBypass = false)
            if (result.state != ApprovalRequestState.PENDING || result.approvalRequestId == null || result.policyVersion != signer.first) paymentStale()
        }
        return view(source.one(org, id) ?: paymentStale(), true, source.authorized(actor, org, "operator"))
    }

    @Transactional
    fun record(actor: UUID, org: UUID, id: UUID, input: RecordSupplierPaymentEvent, correlation: String): SupplierPaymentDto {
        val prep = source.authorized(actor, org, "preparer")
        val operator = source.authorized(actor, org, "operator")
        if (!prep && !operator) paymentHidden()
        val reference = paymentText(input.reference, 5)
        write(actor, id, input.operationId, "FINANCE_SUPPLIER_PAYMENT_EVENT_RECORDED", "$org|$id|$input", correlation) {
            val row = source.one(org, id) ?: paymentHidden()
            val state = view(row, prep, operator)
            if (input.expectedVersion != state.version || input.action !in state.actions ||
                (input.action == "BANK_DEBIT_CONFIRMED") != (input.allocationId != null)) paymentStale()
            if (input.allocationId != null && state.bankDebits.none { it.id == input.allocationId && it.reference == reference }) paymentInvalid()
            jdbc.update("""
                INSERT INTO finance_supplier_payment_event(id,organization_id,instruction_id,event_number,event_type,external_reference,
                    allocation_id,recorded_by,recorded_at) VALUES(?,?,?,?,?,?,?,?,?)
            """.trimIndent(), paymentUuid("supplier-result:${input.operationId}"), org, id, state.version+1, input.action, reference,
                input.allocationId, actor, clock.instant().atOffset(ZoneOffset.UTC))
        }
        return view(source.one(org, id) ?: paymentHidden(), prep, operator)
    }

    private fun view(row: SupplierPaymentSnapshot, prep: Boolean, operator: Boolean): SupplierPaymentDto {
        val org = row.subject.organizationId
        val id = row.subject.subjectId
        val review = approvals.subjectStatus(row.subject, SIGNOFF_POLICY)?.state
        val events = jdbc.query("""
            SELECT event_number,event_type,external_reference,recorded_at FROM finance_supplier_payment_event
            WHERE organization_id=? AND instruction_id=? ORDER BY event_number
        """.trimIndent(), { r, _ -> SupplierPaymentEventDto(r.getInt(1), r.getString(2), r.getString(3), r.getString(4)) }, org, id)
        val recognized = BigDecimal(row.data.confirmedAmount)
        val posted = BigDecimal(row.data.postedAmount)
        val correctionRequired = source.correctionRequired(org, row.data.journalId)
        val canContinue = row.handedOff && !row.closed && recognized < row.amount && !correctionRequired
        val actions = buildList {
            if (!row.closed && !row.handedOff && prep) add("CANCELLED")
            if (operator && !row.handedOff && !row.closed && review == ApprovalRequestState.APPROVED && source.isCurrent(row.subject)) add("HANDED_OFF")
            if (operator && canContinue) {
                add("BANK_DEBIT_CONFIRMED")
                add("UNPAID_REMAINDER")
            }
        }
        val bank = if ("BANK_DEBIT_CONFIRMED" !in actions) emptyList() else jdbc.query("""
            SELECT a.id,b.external_transaction_id,a.allocated_amount FROM finance_cash_allocation_effective a
            JOIN finance_bank_statement_intake_line b ON b.organization_id=a.organization_id AND b.id=a.bank_statement_line_id
            JOIN finance_supplier_payment_event h ON h.instruction_id=? AND h.event_type='HANDED_OFF'
            WHERE a.organization_id=? AND a.source_kind='AP' AND a.source_journal_id=? AND b.account_id=? AND b.flow='DEBIT'
                AND b.booked_on >= (h.recorded_at AT TIME ZONE 'UTC')::date AND a.allocated_amount<=?
                AND NOT EXISTS(SELECT 1 FROM finance_supplier_payment_event e WHERE e.allocation_id=a.id)
            ORDER BY b.booked_on DESC,a.id LIMIT 100
        """.trimIndent(), { r, _ -> SupplierPaymentAllocation(r.paymentId("id"), r.getString(2), r.getBigDecimal(3).toPlainString()) },
            id, org, row.data.journalId, row.account, row.amount-recognized)
        val state = when {
            correctionRequired -> "ALLOCATION_CORRECTION_REQUIRED"
            row.closed && events.lastOrNull()?.action == "CANCELLED" -> "CANCELLED"
            row.closed -> if (recognized.signum() == 0) "FAILED" else "PARTIAL_CLOSED"
            posted == row.amount -> "POSTED"
            recognized == row.amount -> "CONFIRMED_UNPOSTED"
            recognized.signum() > 0 -> "PARTIALLY_CONFIRMED"
            row.handedOff -> "HANDED_OFF"
            else -> review?.name ?: "UNAVAILABLE"
        }
        return row.data.copy(state = state, actions = actions, bankDebits = bank, events = events, payableCorrectionHeld = correctionRequired)
    }

    private fun write(actor: UUID, target: UUID, op: UUID, action: String, stamp: String, correlation: String, block: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(op, actor, action, SUPPLIER_PAYMENT_SUBJECT, target,
                IdempotencyKeyContract.fingerprint(stamp), correlation)) {
                block()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = SUPPLIER_PAYMENT_SUBJECT,
                    targetId = target, occurredAt = clock.instant(), correlationId = correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            paymentStale()
        }
    }
}

@RestController
class SupplierPaymentController(private val service: FinanceSupplierPaymentService) {
    @GetMapping("/v1/finance/organizations/{org}/supplier-payment-instructions")
    fun page(http: HttpServletRequest, @PathVariable org: UUID) = noStore(service.page(actor(http), org))
    @GetMapping("/v1/supplier-payment-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(actor(http), approval))
    @PostMapping("/v1/finance/organizations/{org}/supplier-payment-instructions")
    fun prepare(http: HttpServletRequest, @PathVariable org: UUID, @RequestBody input: PrepareSupplierPayment) =
        noStore(service.prepare(actor(http), org, input, context(http, input.operationId)))
    @PostMapping("/v1/finance/organizations/{org}/supplier-payment-instructions/{id}/events")
    fun record(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable id: UUID, @RequestBody input: RecordSupplierPaymentEvent) =
        noStore(service.record(actor(http), org, id, input, context(http, input.operationId)))
    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED", "Sign in first.", HttpStatus.UNAUTHORIZED)
    private fun context(http: HttpServletRequest, id: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey, id)
    }.correlationId
    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun paymentUuid(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun paymentText(raw: String, min: Int) = raw.trim().takeIf { it.length in min..180 } ?: paymentInvalid()
private fun ResultSet.paymentId(name: String): UUID = getObject(name, UUID::class.java)
private fun paymentHidden(): Nothing = throw ProductApiException("SUPPLIER_PAYMENT_UNAVAILABLE", "Authorized company finance role required.", HttpStatus.NOT_FOUND)
private fun paymentStale(): Nothing = throw ProductApiException("SUPPLIER_PAYMENT_STALE", "Reload the payable, bank source or sign-off.", HttpStatus.CONFLICT)
private fun paymentInvalid(): Nothing = throw ProductApiException("SUPPLIER_PAYMENT_INVALID", "Check the amount and source references.", HttpStatus.UNPROCESSABLE_ENTITY)
