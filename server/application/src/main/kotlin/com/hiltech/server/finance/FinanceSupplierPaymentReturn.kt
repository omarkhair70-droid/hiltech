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
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

const val SUPPLIER_BANK_RETURN = "FINANCE_SUPPLIER_PAYMENT_RETURN"
private const val RETURN_POLICY = "FINANCE_SUPPLIER_PAYMENT_RETURN_REVIEW"
private const val RETURN_REVIEWER = "FINANCE_SUPPLIER_PAYMENT_RETURN_REVIEWER"

data class SupplierBankReturnDraft(
    val operationId: UUID, val eventId: UUID, val bankLineId: UUID, val amount: String, val reason: String,
)
data class SupplierBankReturnCorrection(val operationId: UUID, val originalReturnId: UUID, val amount: String, val reason: String)
data class SupplierBankDebitChoice(
    val id: UUID, val bank: UUID, val supplier: String, val reference: String, val currency: String, val bookedOn: String, val remaining: String,
)
data class SupplierBankCreditChoice(
    val id: UUID, val bank: UUID, val reference: String, val currency: String, val bookedOn: String, val remaining: String,
)
data class SupplierBankReturnDto(
    val id: UUID, val supplier: String, val originalReference: String, val returnReference: String, val returnDate: String,
    val amount: String, val currency: String, val reason: String, val state: String, val canPost: Boolean,
    val journalId: UUID? = null,
    val correctionOf: UUID? = null,
    val correctionAvailable: String? = null,
)
data class SupplierBankReturnPage(
    val organizationId: UUID, val debits: List<SupplierBankDebitChoice>, val credits: List<SupplierBankCreditChoice>,
    val periods: List<SupplierCreditPeriod>, val rows: List<SupplierBankReturnDto>,
)
internal data class BankReturnSources(
    val payable: UUID, val originalJournal: UUID, val payableAccount: UUID, val bankAccount: UUID,
    val currency: String, val bankFingerprint: String, val bankDate: LocalDate, val debitRemaining: BigDecimal, val bankRemaining: BigDecimal,
)

internal data class BankReturnSnapshot(
    val subject: ApprovalSubjectRef, val event: UUID, val credit: UUID, val hash: String, val amount: BigDecimal,
    val author: UUID, val policy: Int, val reviewerBinding: UUID, val bindingVersion: Long,
    val correctionOf: UUID?,
)
internal data class BankReturnCorrectionSource(val event: UUID, val credit: UUID, val basis: BankReturnSources)

@Component
class SupplierBankReturnReviewSource(
    private val jdbc: JdbcTemplate, private val role: SupplierPaymentApprovalSource,
    private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun policy(org: UUID, author: UUID): Triple<Int,UUID,Long>? {
        val now = clock.instant()
        val policy = approvals.loadActivePolicy(org, RETURN_POLICY, now)?.takeIf {
            it.organizationId == org && it.approvalRequired && it.mode == ApprovalPolicyMode.SINGLE && it.authorityKey == RETURN_REVIEWER
        } ?: return null
        val binding = approvals.resolveCurrentAuthority(org, RETURN_REVIEWER, now)?.takeIf {
            it.organizationId == org && it.authorityKey == RETURN_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != author && approvals.isActiveOrganizationMember(org, it.principalId, now)
        } ?: return null
        return Triple(policy.versionNumber, binding.id, binding.version)
    }

    internal fun basis(org: UUID, event: UUID, credit: UUID, correctionOf: UUID? = null): BankReturnSources? {
        if (correctionOf != null) {
            return correctionSource(org, correctionOf)?.takeIf { it.event == event && it.credit == credit }?.basis
        }
        return jdbc.query("""
            SELECT d.payable_journal_id,d.original_payment_journal_id,d.payable_account_id,d.bank_account_id,d.currency,
                b.original_line_sha256,b.booked_on,d.remaining_return,b.remaining_credit
            FROM finance_supplier_payment_refundable_debit d JOIN finance_supplier_payment_return_bank_source b
              ON b.organization_id=d.organization_id AND b.account_id=d.bank_register_id
              AND b.currency=d.currency AND b.booked_on>=d.booked_on
            WHERE d.organization_id=? AND d.event_id=? AND b.id=? AND d.remaining_return>0 AND b.remaining_credit>0
        """.trimIndent(), { r, _ -> BankReturnSources(r.bankReturnId(1), r.bankReturnId(2), r.bankReturnId(3), r.bankReturnId(4),
            r.getString(5).trim(), r.getString(6), r.getObject(7,LocalDate::class.java), r.getBigDecimal(8), r.getBigDecimal(9)) },
            org,event,credit).singleOrNull()
    }

    internal fun correctionSource(org: UUID, originalReturn: UUID): BankReturnCorrectionSource? = jdbc.query("""
        SELECT original_event_id,bank_statement_line_id,payable_journal_id,original_payment_journal_id,payable_account_id,
            bank_account_id,currency,bank_line_fingerprint,booked_on,remaining_return,available_payable
        FROM finance_supplier_payment_return_correction_basis WHERE organization_id=? AND original_return_id=?
          AND remaining_return>0 AND available_payable>0
    """.trimIndent(), { r, _ ->
        BankReturnCorrectionSource(r.bankReturnId(1), r.bankReturnId(2), BankReturnSources(r.bankReturnId(3),
            r.bankReturnId(4), r.bankReturnId(5), r.bankReturnId(6), r.getString(7).trim(), r.getString(8).trim(),
            r.getObject(9, LocalDate::class.java), r.getBigDecimal(10), r.getBigDecimal(11)))
    }, org, originalReturn).singleOrNull()

    internal fun row(org: UUID, id: UUID) = jdbc.query("""
        SELECT original_event_id,bank_statement_line_id,bank_line_fingerprint,amount,prepared_by,policy_version,
            reviewer_binding_id,reviewer_binding_version,subject_version,correction_of
        FROM finance_supplier_payment_return_proposal WHERE organization_id=? AND id=?
    """.trimIndent(), { r, _ -> BankReturnSnapshot(ApprovalSubjectRef(org,SUPPLIER_BANK_RETURN,id,r.getLong(9)),
        r.bankReturnId(1),r.bankReturnId(2),r.getString(3),r.getBigDecimal(4),r.bankReturnId(5),r.getInt(6),r.bankReturnId(7),r.getLong(8),
        r.getObject(10, UUID::class.java)) },
        org,id).singleOrNull()

    override fun supports(subjectType: String) = subjectType == SUPPLIER_BANK_RETURN
    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val x = row(subject.organizationId,subject.subjectId)?.takeIf { it.subject == subject } ?: return false
        val b = basis(subject.organizationId,x.event,x.credit,x.correctionOf) ?: return false
        return x.hash==b.bankFingerprint && x.amount<=b.bankRemaining && x.amount<=b.debitRemaining &&
            role.authorized(x.author,subject.organizationId,"preparer") &&
            policy(subject.organizationId,x.author)==Triple(x.policy,x.reviewerBinding,x.bindingVersion)
    }

    override fun canDecide(actor: UUID,context: ApprovalDecisionContext,decision: ApprovalDecisionType) =
        actor!=context.requesterUserId && context.policyKey==RETURN_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId,context.subjectType,context.subjectId,context.subjectVersion))
}

@Service
class FinanceSupplierPaymentReturn(
    private val jdbc: JdbcTemplate, private val source: SupplierBankReturnReviewSource,
    private val role: SupplierPaymentApprovalSource, private val posting: FinanceSupplierCreditPosting,
    private val engine: ApprovalEngineService, private val approvals: ApprovalPersistencePort, private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
) {
    @Transactional(readOnly=true)
    fun page(actor: UUID,org: UUID): SupplierBankReturnPage {
        val prepare = role.authorized(actor,org,"preparer")
        val execute = canPost(actor,org)
        if (!prepare && !execute) bankReturnHidden()
        val canPrepare=prepare && source.policy(org,actor)!=null
        val debits=if(!canPrepare) emptyList() else jdbc.query("""
            SELECT event_id,bank_register_id,supplier,original_reference,currency,booked_on,remaining_return
            FROM finance_supplier_payment_refundable_debit WHERE organization_id=? AND remaining_return>0
            ORDER BY booked_on DESC,event_id LIMIT 100
        """.trimIndent(), { r, _ -> SupplierBankDebitChoice(r.bankReturnId(1),r.bankReturnId(2),r.getString(3),r.getString(4),
            r.getString(5).trim(),r.getString(6),r.getBigDecimal(7).toPlainString()) },org)
        val credits=if(debits.isEmpty()) emptyList() else jdbc.query("""
            SELECT b.id,b.account_id,b.external_transaction_id,b.currency,b.booked_on,b.remaining_credit
            FROM finance_supplier_payment_return_bank_source b WHERE b.organization_id=? AND b.remaining_credit>0
              AND EXISTS(SELECT 1 FROM finance_supplier_payment_refundable_debit d WHERE d.organization_id=b.organization_id
                  AND d.bank_register_id=b.account_id AND d.currency=b.currency AND d.booked_on<=b.booked_on AND d.remaining_return>0)
            ORDER BY b.booked_on DESC,b.id LIMIT 300
        """.trimIndent(), { r, _ -> SupplierBankCreditChoice(r.bankReturnId(1),r.bankReturnId(2),r.getString(3),r.getString(4).trim(),
            r.getString(5),r.getBigDecimal(6).toPlainString()) }, org)
        val ids=jdbc.query("""
            SELECT id FROM finance_supplier_payment_return_proposal WHERE organization_id=? ORDER BY prepared_at DESC,id LIMIT 100
        """.trimIndent(), { r, _ -> r.bankReturnId(1) },org)
        return SupplierBankReturnPage(org,debits,credits,if(execute) posting.periods(org) else emptyList(),ids.map { detail(actor,org,it,execute,canPrepare) })
    }

    @Transactional(readOnly=true)
    fun review(actor: UUID,id: UUID): SupplierBankReturnDto {
        val a=approvals.loadPendingAssignedRequest(id)?.takeIf {
            it.subjectType==SUPPLIER_BANK_RETURN && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: bankReturnHidden()
        reads.one(actor,id)
        if (!source.isCurrent(ApprovalSubjectRef(a.organizationId,a.subjectType,a.subjectId,a.subjectVersion))) bankReturnStale()
        return detail(actor,a.organizationId,a.subjectId,false)
    }

    @Transactional
    fun prepare(actor: UUID,org: UUID,input: SupplierBankReturnDraft,correlation: String): SupplierBankReturnDto =
        prepareExact(actor, org, input, correlation, null)

    @Transactional
    fun prepareCorrection(actor: UUID, org: UUID, input: SupplierBankReturnCorrection, correlation: String): SupplierBankReturnDto {
        if (!role.authorized(actor,org,"preparer")) bankReturnHidden()
        val original = jdbc.query("""
            SELECT p.original_event_id,p.bank_statement_line_id FROM finance_supplier_payment_return_posted x
            JOIN finance_supplier_payment_return_proposal p ON p.organization_id=x.organization_id AND p.id=x.proposal_id
            WHERE x.organization_id=? AND x.id=? AND x.correction_of IS NULL
        """.trimIndent(), { r, _ -> r.bankReturnId(1) to r.bankReturnId(2) }, org, input.originalReturnId).singleOrNull() ?: bankReturnHidden()
        return prepareExact(actor, org, SupplierBankReturnDraft(input.operationId, original.first, original.second, input.amount, input.reason),
            correlation, input.originalReturnId)
    }

    private fun prepareExact(actor: UUID,org: UUID,input: SupplierBankReturnDraft,correlation: String,correctionOf: UUID?): SupplierBankReturnDto {
        if (!role.authorized(actor,org,"preparer")) bankReturnHidden()
        val amount=supplierInstructionAmount(input.amount) ?: bankReturnStale()
        val reason=input.reason.trim().takeIf { it.length in 8..180 && it.none { c -> c.code<32 } } ?: bankReturnStale()
        val id=bankReturnUuid("supplier-bank-return:${input.operationId}")
        val suffix=correctionOf?.let { "|$it" }.orEmpty()
        val action=if(correctionOf==null) "FINANCE_SUPPLIER_PAYMENT_RETURN_REQUESTED" else "FINANCE_SUPPLIER_PAYMENT_RETURN_CORRECTION_REQUESTED"
        write(actor,id,input.operationId,action,"$org|$input$suffix",correlation) {
            val b=source.basis(org,input.eventId,input.bankLineId,correctionOf) ?: bankReturnStale()
            val p=source.policy(org,actor) ?: bankReturnHidden()
            if (amount>b.debitRemaining || amount>b.bankRemaining || b.bankDate>LocalDate.ofInstant(clock.instant(),ZoneOffset.UTC)) bankReturnStale()
            val version=ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                .digest("$input|${b.bankFingerprint}|${b.originalJournal}|$p$suffix".encodeToByteArray())).long.and(Long.MAX_VALUE).coerceAtLeast(1)
            jdbc.update("""
                INSERT INTO finance_supplier_payment_return_proposal(id,operation_id,organization_id,original_event_id,bank_statement_line_id,
                    amount,reason,bank_line_fingerprint,subject_version,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at,correction_of)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),id,input.operationId,org,input.eventId,input.bankLineId,amount,reason,b.bankFingerprint,version,p.first,p.second,p.third,
                actor,clock.instant().atOffset(ZoneOffset.UTC),correctionOf)
            val req=engine.requestException(actor,bankReturnUuid("supplier-bank-return-review:$id"),
                ApprovalSubjectRef(org,SUPPLIER_BANK_RETURN,id,version),RETURN_POLICY,RETURN_POLICY,null,correlation,allowAuthorityBypass=false)
            if(req.state!=ApprovalRequestState.PENDING || req.approvalRequestId==null || req.policyVersion!=p.first) bankReturnStale()
        }
        return detail(actor,org,id,false)
    }

    @Transactional
    fun post(actor: UUID,org: UUID,id: UUID,input: PostSupplierCredit,correlation: String): SupplierBankReturnDto {
        if(!canPost(actor,org)) bankReturnHidden()
        val journal=bankReturnUuid("supplier-bank-return-post:${input.operationId}")
        write(actor,id,input.operationId,"FINANCE_SUPPLIER_PAYMENT_RETURN_POSTED","$org|$id|$input",correlation) {
            val x=source.row(org,id) ?: bankReturnHidden()
            if(!detail(actor,org,id,true).canPost || posting.periods(org).none { it.id==input.periodId }) bankReturnStale()
            val b=source.basis(org,x.event,x.credit,x.correctionOf) ?: bankReturnStale()
            val a=engine.subjectStatus(x.subject,RETURN_POLICY)?.approvalRequestId ?: bankReturnStale()
            jdbc.update("""
                INSERT INTO finance_supplier_payment_return_posted(id,operation_id,organization_id,proposal_id,approval_request_id,
                    payable_journal_id,original_payment_journal_id,bank_statement_line_id,period_id,bank_account_id,payable_account_id,
                    amount,currency,posted_by,posted_at,correlation_id,correction_of)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),journal,input.operationId,org,id,a,b.payable,b.originalJournal,x.credit,input.periodId,b.bankAccount,b.payableAccount,x.amount,
                b.currency,actor,clock.instant().atOffset(ZoneOffset.UTC),correlation,x.correctionOf)
        }
        return detail(actor,org,id,true).takeIf { it.journalId==journal } ?: bankReturnStale()
    }

    private fun detail(actor: UUID,org: UUID,id: UUID,operator: Boolean,preparer: Boolean = false): SupplierBankReturnDto {
        val x=source.row(org,id) ?: bankReturnHidden()
        val a=engine.subjectStatus(x.subject,RETURN_POLICY)
        val canPost=operator && a != null && a.state==ApprovalRequestState.APPROVED && actor!=x.author &&
            source.basis(org,x.event,x.credit,x.correctionOf)?.let {
                it.bankFingerprint==x.hash && x.amount<=it.bankRemaining && x.amount<=it.debitRemaining
            }==true && jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM approval_decision WHERE approval_request_id=? AND subject_version=?
                AND decision='APPROVE' AND actor_user_id<>?)
        """.trimIndent(),Boolean::class.java,a.approvalRequestId,x.subject.subjectVersion,actor)==true
        return jdbc.query("""
            SELECT supplier.display_name,e.external_reference,b.external_transaction_id,b.booked_on,p.amount,b.currency,p.reason,j.id
            FROM finance_supplier_payment_return_proposal p JOIN finance_supplier_payment_event e
              ON e.organization_id=p.organization_id AND e.id=p.original_event_id
            JOIN finance_supplier_payment_instruction i ON i.organization_id=e.organization_id AND i.id=e.instruction_id
            JOIN finance_ap_ar_source_balance o ON o.organization_id=i.organization_id AND o.source_kind='AP' AND o.journal_id=i.payable_journal_id
            JOIN organization supplier ON supplier.id=o.counterparty_id
            JOIN finance_bank_statement_intake_line b ON b.organization_id=p.organization_id AND b.id=p.bank_statement_line_id
            LEFT JOIN finance_supplier_payment_return_posted j ON j.organization_id=p.organization_id AND j.proposal_id=p.id
            WHERE p.organization_id=? AND p.id=?
        """.trimIndent(), { r, _ ->
            val journal=r.getObject(8,UUID::class.java)
            val remaining = if (preparer && journal != null && x.correctionOf == null) source.correctionSource(org, journal)?.basis?.let {
                it.debitRemaining.min(it.bankRemaining).toPlainString()
            } else null
            SupplierBankReturnDto(id,r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBigDecimal(5).toPlainString(),
                r.getString(6).trim(),r.getString(7),if(journal!=null) "POSTED" else a?.state?.name ?: "UNAVAILABLE",
                journal==null && canPost,journal,x.correctionOf,remaining)
        },org,id).singleOrNull() ?: bankReturnHidden()
    }

    private fun canPost(actor: UUID,org: UUID) = role.authorized(actor,org,"operator") && posting.canOperate(actor,org)

    private fun write(actor: UUID,id: UUID,operation: UUID,action: String,fingerprint: String,correlation: String,change: ()->Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,action,SUPPLIER_BANK_RETURN,id,
                IdempotencyKeyContract.fingerprint(fingerprint),correlation)) {
                change()
                audit.append(AuditEventRecord(actorUserId=actor,action=action,targetType=SUPPLIER_BANK_RETURN,targetId=id,
                    occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { bankReturnStale() }
    }
}

@RestController
class FinanceSupplierPaymentReturnController(private val service: FinanceSupplierPaymentReturn) {
    @GetMapping("/v1/finance/organizations/{org}/supplier-bank-returns")
    fun page(http: HttpServletRequest,@PathVariable org: UUID)=noStore(service.page(actor(http),org))
    @GetMapping("/v1/supplier-bank-return-reviews/{approval}")
    fun review(http: HttpServletRequest,@PathVariable approval: UUID)=noStore(service.review(actor(http),approval))
    @PostMapping("/v1/finance/organizations/{org}/supplier-bank-returns")
    fun prepare(http: HttpServletRequest,@PathVariable org: UUID,@RequestBody input: SupplierBankReturnDraft)=
        noStore(service.prepare(actor(http),org,input,context(http,input.operationId)))
    @PostMapping("/v1/finance/organizations/{org}/supplier-bank-returns/corrections")
    fun prepareCorrection(http: HttpServletRequest,@PathVariable org: UUID,@RequestBody input: SupplierBankReturnCorrection)=
        noStore(service.prepareCorrection(actor(http),org,input,context(http,input.operationId)))
    @PostMapping("/v1/finance/organizations/{org}/supplier-bank-returns/{id}/post")
    fun post(http: HttpServletRequest,@PathVariable org: UUID,@PathVariable id: UUID,@RequestBody input: PostSupplierCredit)=
        noStore(service.post(actor(http),org,id,input,context(http,input.operationId)))
    private fun actor(http: HttpServletRequest)=HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Finance identity required.",HttpStatus.UNAUTHORIZED)
    private fun context(http: HttpServletRequest,operation: UUID)=HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey,operation)
    }.correlationId
    private fun <T> noStore(value: T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun bankReturnUuid(value: String)=UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun ResultSet.bankReturnId(i: Int): UUID=getObject(i,UUID::class.java)
private fun bankReturnHidden():Nothing=throw ProductApiException("SUPPLIER_BANK_RETURN_UNAVAILABLE","Authorized Finance role required.",HttpStatus.NOT_FOUND)
private fun bankReturnStale():Nothing=throw ProductApiException("SUPPLIER_BANK_RETURN_STALE","Reload the posted debit and verified credit.",HttpStatus.CONFLICT)

internal fun supplierNetPayable(jdbc:JdbcTemplate,org:UUID,journal:UUID):BigDecimal=jdbc.query("""
    SELECT outstanding_amount FROM finance_ap_ar_source_balance WHERE organization_id=? AND source_kind='AP'
      AND journal_id=? AND NOT reversed
""".trimIndent(),{r,_->r.getBigDecimal(1)},org,journal).singleOrNull() ?: BigDecimal.ZERO
