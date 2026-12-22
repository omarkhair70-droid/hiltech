package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalDecisionConstraint
import com.hiltech.server.approval.ApprovalDecisionContext
import com.hiltech.server.approval.ApprovalDecisionType
import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalPersistencePort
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.sql.ResultSet
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

private const val SUBJECT = "FINANCE_SERVICE_PAYABLE"
private const val POLICY = "FINANCE_SERVICE_PAYABLE_REVIEW"
private const val REVIEWER = "FINANCE_SERVICE_PAYABLE_REVIEWER"
private const val PREPARER = "hiltech.finance.ap-posting.preparer-authority-key"
private const val OPERATOR = "hiltech.finance.ap-posting.operator-authority-key"

data class ServicePayableDocument(
    val id: UUID, val supplier: String, val invoiceNumber: String, val invoiceDate: String,
    val currency: String, val gross: String, val tax: String,
)

data class ServicePayableRequest(
    val operationId: UUID, val periodId: UUID, val policyReference: String, val reason: String,
    val handoffId: UUID? = null, val originalId: UUID? = null, val expenseAccountId: UUID? = null,
    val payableAccountId: UUID? = null, val taxAccountId: UUID? = null, val taxTreatment: String? = null,
)

data class ServicePayableOperation(val operationId: UUID)

data class ServicePayableRecord(
    val id: UUID, val organizationId: UUID, val action: String, val document: ServicePayableDocument,
    val period: String, val expenseAccount: String, val payableAccount: String, val taxAccount: String?,
    val taxTreatment: String, val expenseAmount: String, val recoverableTax: String,
    val policyReference: String, val reason: String, val state: String,
    val originalId: UUID?, val journalId: UUID?, val canPost: Boolean = false,
)

data class ServicePayablePage(
    val organizationId: UUID, val canPrepare: Boolean, val documents: List<ServicePayableDocument>,
    val reversible: List<ServicePayableDocument>, val accounts: List<FinanceGlAccountChoice>,
    val periods: List<FinanceDeskPeriod>, val records: List<ServicePayableRecord>, val hasMore: Boolean,
)

internal data class ServicePayableSubject(
    val view: ServicePayableRecord, val maker: UUID, val policyVersion: Int, val bindingId: UUID,
    val bindingVersion: Long, val ready: Boolean,
) {
    val ref get() = ApprovalSubjectRef(view.organizationId, SUBJECT, view.id, 1L)
}

@Component
class FinanceServicePayableSubject(
    private val jdbc: JdbcTemplate,
    private val approvals: ApprovalPersistencePort,
    private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun policy(org: UUID, maker: UUID) =
        contractBillingReviewPolicy(approvals, org, maker, POLICY, REVIEWER, clock.instant())

    internal fun load(org: UUID, id: UUID): ServicePayableSubject? = jdbc.query("""
        SELECT p.*,j.id AS journal_id,coalesce(i.id,o.invoice_id) AS invoice_id,
            c.display_name,coalesce(i.invoice_number,o.invoice_number) AS invoice_number,
            coalesce(i.invoice_date,o.invoice_date) AS invoice_date,coalesce(i.currency,o.currency) AS currency,
            coalesce(i.total_amount,o.gross) AS gross,coalesce(i.tax_amount,original_invoice.tax_amount) AS tax,
            coalesce(o.expense,CASE WHEN p.tax_treatment='RECOVERABLE' THEN i.service_amount ELSE i.total_amount END) AS expense_amount,
            coalesce(o.recoverable_tax,CASE WHEN p.tax_treatment='RECOVERABLE' THEN i.tax_amount ELSE 0 END) AS recoverable_tax,
            concat(f.date_start,' – ',f.date_end) AS period_label,
            e.account_code AS expense_code,a.account_code AS payable_code,t.account_code AS tax_code,
            coalesce(p.tax_treatment,original_p.tax_treatment) AS treatment,
            finance_service_payable_ready(p) AS ready
        FROM finance_service_payable_proposal p
        JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id
        LEFT JOIN procurement_service_finance_handoff h ON h.organization_id=p.organization_id AND h.id=p.handoff_id
        LEFT JOIN procurement_service_invoice i ON i.organization_id=h.organization_id AND i.id=h.service_invoice_id
        LEFT JOIN finance_service_payable_posted o ON o.organization_id=p.organization_id AND o.id=p.original_id
        LEFT JOIN procurement_service_invoice original_invoice ON original_invoice.organization_id=o.organization_id AND original_invoice.id=o.invoice_id
        LEFT JOIN finance_service_payable_proposal original_p ON original_p.organization_id=o.organization_id AND original_p.id=o.proposal_id
        JOIN organization c ON c.id=coalesce(i.supplier_organization_id,o.supplier_id)
        JOIN finance_gl_account e ON e.organization_id=p.organization_id AND e.id=coalesce(p.expense_account_id,o.expense_account_id)
        JOIN finance_gl_account a ON a.organization_id=p.organization_id AND a.id=coalesce(p.payable_account_id,o.payable_account_id)
        LEFT JOIN finance_gl_account t ON t.organization_id=p.organization_id AND t.id=coalesce(p.tax_account_id,o.tax_account_id)
        LEFT JOIN finance_service_payable_posted j ON j.organization_id=p.organization_id AND j.proposal_id=p.id
        WHERE p.organization_id=? AND p.id=?
    """.trimIndent(), { row, _ ->
        val journal = row.serviceUuid("journal_id")
        val record = ServicePayableRecord(id, org, row.getString("action"), row.document("invoice_id"),
            row.getString("period_label"), row.getString("expense_code"), row.getString("payable_code"), row.getString("tax_code"),
            row.getString("treatment"), row.getBigDecimal("expense_amount").toPlainString(),
            row.getBigDecimal("recoverable_tax").toPlainString(), row.getString("policy_reference"), row.getString("reason"),
            if (journal == null) "IN_REVIEW" else "POSTED", row.serviceUuid("original_id"), journal)
        ServicePayableSubject(record, requireNotNull(row.serviceUuid("prepared_by")), row.getInt("policy_version"),
            requireNotNull(row.serviceUuid("reviewer_binding_id")), row.getLong("reviewer_binding_version"), row.getBoolean("ready"))
    }, org, id).singleOrNull()

    internal fun current(row: ServicePayableSubject) = policy(row.view.organizationId, row.maker)?.takeIf {
        row.ready && row.view.state == "IN_REVIEW" && it.version == row.policyVersion &&
            it.binding == row.bindingId && it.revision == row.bindingVersion
    }

    override fun supports(subjectType: String) = subjectType == SUBJECT

    override fun isCurrent(subject: ApprovalSubjectRef) =
        supports(subject.subjectType) && subject.subjectVersion == 1L &&
            load(subject.organizationId, subject.subjectId)?.let(::current) != null

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        supports(context.subjectType) && context.policyKey == POLICY && context.subjectVersion == 1L &&
            load(context.organizationId, context.subjectId)?.takeIf { it.maker == context.requesterUserId }
                ?.let(::current)?.reviewer == actor
}

@Service
class FinanceServicePayable(
    private val jdbc: JdbcTemplate,
    private val subject: FinanceServicePayableSubject,
    private val approvals: ApprovalPersistencePort,
    private val reads: ApprovalReadService,
    private val engine: ApprovalEngineService,
    private val commands: IdempotentCommandExecutor,
    private val audit: AuditEventWriter,
    private val clock: Clock,
    private val environment: Environment,
    private val authority: OperationalAuthorityPort,
    private val desk: FinanceAccountingDeskService,
) {
    @Transactional(readOnly = true)
    fun page(actor: UUID, org: UUID, offset: Int): ServicePayablePage {
        val preparer = allowed(actor, org, PREPARER)
        val operator = allowed(actor, org, OPERATOR)
        if ((!preparer && !operator) || offset !in 0..100_000) servicePayableHidden()
        val canPrepare = preparer && subject.policy(org, actor) != null
        val records = jdbc.query("""
            SELECT id FROM finance_service_payable_proposal WHERE organization_id=? AND (? OR prepared_by=?)
            ORDER BY prepared_at DESC,id LIMIT 26 OFFSET ?
        """.trimIndent(), { row, _ -> requireNotNull(row.serviceUuid("id")) }, org, operator, actor, offset)
        val documents = if (canPrepare) documents(org, offset) else emptyList()
        val reversible = if (canPrepare) reversible(org, offset) else emptyList()
        return ServicePayablePage(org, canPrepare, documents.take(25), reversible.take(25),
            if (canPrepare) accounts(org) else emptyList(), if (canPrepare) periods(org) else emptyList(),
            records.take(25).mapNotNull { subject.load(org, it) }.map { view(it, actor, operator) },
            records.size > 25 || documents.size > 25 || reversible.size > 25)
    }

    @Transactional
    fun request(actor: UUID, org: UUID, input: ServicePayableRequest, correlation: String): ServicePayableRecord {
        if (!allowed(actor, org, PREPARER)) servicePayableHidden()
        val reference = input.policyReference.trim().takeIf { it.length in 4..180 && it.none(Char::isISOControl) } ?: servicePayableStale()
        val reason = input.reason.trim().takeIf { it.length in 8..500 && it.none(Char::isISOControl) } ?: servicePayableStale()
        val recognize = input.handoffId != null
        if (recognize == (input.originalId != null)) servicePayableStale()
        if (recognize) {
            if (input.expenseAccountId == null || input.payableAccountId == null ||
                input.taxTreatment !in setOf("NO_TAX", "RECOVERABLE", "EXPENSED") ||
                ((input.taxTreatment == "RECOVERABLE") != (input.taxAccountId != null))) servicePayableStale()
        } else if (listOf(input.expenseAccountId, input.payableAccountId, input.taxAccountId, input.taxTreatment).any { it != null }) {
            servicePayableStale()
        }
        val id = servicePayableId("service-payable:${input.operationId}")
        val normalized = input.copy(policyReference = reference, reason = reason)
        execute(actor, id, input.operationId, "FINANCE_SERVICE_PAYABLE_REQUESTED", "$org|$normalized", correlation) {
            val policy = subject.policy(org, actor) ?: servicePayableHidden()
            val fingerprint = if (recognize) {
                jdbc.query("""
                    SELECT fingerprint FROM finance_service_payable_source WHERE organization_id=? AND handoff_id=? AND invoice_date<=?
                """.trimIndent(), { row, _ -> row.getString(1) }, org, input.handoffId, clock.instant().atOffset(ZoneOffset.UTC).toLocalDate())
                    .singleOrNull()
            } else {
                jdbc.query("""
                    SELECT ledger_fingerprint_sha256 FROM finance_service_payable_posted WHERE organization_id=? AND id=? AND original_id IS NULL
                """.trimIndent(), { row, _ -> row.getString(1) }, org, input.originalId).singleOrNull()
            } ?: servicePayableStale()
            jdbc.update("""
                INSERT INTO finance_service_payable_proposal(id,operation_id,organization_id,period_id,action,handoff_id,
                    original_id,source_sha256,expense_account_id,payable_account_id,tax_account_id,tax_treatment,
                    policy_reference,reason,policy_version,reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), id, input.operationId, org, input.periodId, if (recognize) "RECOGNIZE" else "REVERSE",
                input.handoffId, input.originalId, fingerprint, input.expenseAccountId, input.payableAccountId, input.taxAccountId,
                input.taxTreatment, reference, reason, policy.version, policy.binding, policy.revision, actor,
                clock.instant().atOffset(ZoneOffset.UTC))
            val row = subject.load(org, id)?.takeIf { subject.current(it) != null } ?: servicePayableStale()
            val result = engine.requestException(actor, servicePayableId("service-payable-review:$id"), row.ref, POLICY, POLICY,
                null, correlation, allowAuthorityBypass = false)
            if (result.approvalRequestId == null || result.state != ApprovalRequestState.PENDING ||
                result.policyVersion != policy.version) servicePayableStale()
        }
        return view(subject.load(org, id) ?: servicePayableHidden(), actor, allowed(actor, org, OPERATOR))
    }

    @Transactional
    fun post(actor: UUID, org: UUID, id: UUID, operation: UUID, correlation: String): ServicePayableRecord {
        if (!allowed(actor, org, OPERATOR)) servicePayableHidden()
        execute(actor, id, operation, "FINANCE_SERVICE_PAYABLE_POSTED", "$org|$id", correlation) {
            val row = subject.load(org, id) ?: servicePayableHidden()
            subject.current(row)?.takeIf { it.reviewer != actor && row.maker != actor } ?: servicePayableStale()
            val approval = engine.subjectStatus(row.ref, POLICY)?.takeIf { it.state == ApprovalRequestState.APPROVED }
                ?.approvalRequestId ?: servicePayableStale()
            jdbc.update("""
                INSERT INTO finance_service_payable_posted(id,operation_id,organization_id,period_id,proposal_id,approval_id,posted_by,posted_at)
                SELECT ?,?,p.organization_id,p.period_id,p.id,?,?,? FROM finance_service_payable_proposal p
                WHERE p.organization_id=? AND p.id=?
            """.trimIndent(), servicePayableId("service-payable-journal:$id"), operation, approval, actor,
                clock.instant().atOffset(ZoneOffset.UTC), org, id)
        }
        return view(subject.load(org, id) ?: servicePayableHidden(), actor, true)
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, id: UUID): ServicePayableRecord {
        val request = approvals.loadPendingAssignedRequest(id)?.takeIf {
            it.subjectType == SUBJECT && it.policyKey == POLICY && it.subjectVersion == 1L &&
                it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: servicePayableHidden()
        reads.one(actor, id)
        val row = subject.load(request.organizationId, request.subjectId) ?: servicePayableHidden()
        if (subject.current(row)?.reviewer != actor) servicePayableStale()
        return row.view.copy(state = "PENDING")
    }

    @Transactional(readOnly = true)
    fun postedSource(actor: UUID, org: UUID, journal: UUID): ServicePayableRecord {
        desk.authorize(actor, org, ledger = true)
        val proposal = jdbc.query(
            "SELECT proposal_id FROM finance_service_payable_posted WHERE organization_id=? AND id=?",
            { row, _ -> row.serviceUuid("proposal_id") }, org, journal,
        ).singleOrNull() ?: servicePayableHidden()
        return subject.load(org, proposal)?.view?.takeIf { it.state == "POSTED" && it.journalId == journal }
            ?: servicePayableHidden()
    }

    private fun view(row: ServicePayableSubject, actor: UUID, operator: Boolean): ServicePayableRecord {
        if (row.view.state == "POSTED") return row.view
        val state = engine.subjectStatus(row.ref, POLICY)?.state ?: return row.view
        if (state !in setOf(ApprovalRequestState.PENDING, ApprovalRequestState.APPROVED)) return row.view.copy(state = state.name)
        val policy = subject.current(row) ?: return row.view.copy(state = "STALE")
        return row.view.copy(state = state.name,
            canPost = operator && actor != policy.reviewer && actor != row.maker && state == ApprovalRequestState.APPROVED)
    }

    private fun documents(org: UUID, offset: Int) = jdbc.query("""
        SELECT s.*,c.display_name FROM finance_service_payable_source s JOIN organization c ON c.id=s.supplier_id
        WHERE s.organization_id=? AND s.invoice_date<=?
            AND NOT EXISTS (SELECT FROM finance_service_payable_posted p WHERE p.organization_id=s.organization_id
                AND (p.order_id=s.order_id OR (p.supplier_id=s.supplier_id AND lower(btrim(p.invoice_number))=lower(btrim(s.invoice_number))))
                AND p.original_id IS NULL AND NOT EXISTS (SELECT FROM finance_service_payable_posted r WHERE r.original_id=p.id))
        ORDER BY s.invoice_date DESC,s.handoff_id LIMIT 26 OFFSET ?
    """.trimIndent(), { row, _ -> row.document("handoff_id") }, org, clock.instant().atOffset(ZoneOffset.UTC).toLocalDate(), offset)

    private fun reversible(org: UUID, offset: Int) = jdbc.query("""
        SELECT j.*,i.tax_amount AS tax,c.display_name
        FROM finance_service_payable_posted j JOIN organization c ON c.id=j.supplier_id
        JOIN procurement_service_invoice i ON i.organization_id=j.organization_id AND i.id=j.invoice_id
        JOIN finance_ap_ar_source_balance b ON b.organization_id=j.organization_id AND b.source_kind='AP' AND b.journal_id=j.id
        WHERE j.organization_id=? AND j.original_id IS NULL AND NOT b.reversed AND b.allocated_amount=0
            AND NOT EXISTS (SELECT FROM finance_settlement_gl_journal s WHERE s.organization_id=j.organization_id
                AND s.source_kind='AP' AND s.source_journal_id=j.id AND s.source_type='BANK_ALLOCATION'
                AND NOT EXISTS (SELECT FROM finance_settlement_gl_journal v WHERE v.organization_id=s.organization_id
                    AND v.original_settlement_id=s.id AND v.source_type='BANK_VOID'))
        ORDER BY j.posted_at DESC,j.id LIMIT 26 OFFSET ?
    """.trimIndent(), { row, _ -> row.document("id") }, org, offset)

    private fun accounts(org: UUID) = jdbc.query("""
        SELECT id,account_code,account_name,account_kind,currency FROM finance_gl_account
        WHERE organization_id=? AND state='APPROVED' AND account_kind IN ('EXPENSE','SUPPLIER_PAYABLE','TAX_RECOVERABLE')
        ORDER BY account_code,id
    """.trimIndent(), { row, _ -> FinanceGlAccountChoice(requireNotNull(row.serviceUuid("id")), row.getString("account_kind"),
        row.getString("currency")?.trim(), row.getString("account_code"), row.getString("account_name")) }, org)

    private fun periods(org: UUID) = jdbc.query("""
        SELECT f.* FROM finance_gl_period f WHERE f.organization_id=? AND f.state='OPEN' AND ? BETWEEN f.date_start AND f.date_end
            AND NOT EXISTS (SELECT FROM finance_gl_period_close c WHERE c.organization_id=f.organization_id AND c.period_id=f.id)
        ORDER BY f.date_end,f.id
    """.trimIndent(), { row, _ -> FinanceDeskPeriod(requireNotNull(row.serviceUuid("id")), row.getDate("date_start").toString(),
        row.getDate("date_end").toString(), row.getString("state")) }, org, clock.instant().atOffset(ZoneOffset.UTC).toLocalDate())

    private fun allowed(actor: UUID, org: UUID, property: String) =
        environment.getProperty("hiltech.finance.ap-posting.enabled", Boolean::class.java, false) &&
            currentOperationalAuthority(authority, approvals, actor, org, property, environment.getProperty(property), clock.instant()) != null

    private fun execute(actor: UUID, id: UUID, operation: UUID, action: String, input: String, correlation: String, body: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation, actor, action, SUBJECT, id, IdempotencyKeyContract.fingerprint(input), correlation)) {
                body()
                audit.append(AuditEventRecord(actorUserId = actor, action = action, targetType = SUBJECT, targetId = id,
                    occurredAt = clock.instant(), correlationId = correlation))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            servicePayableStale()
        }
    }
}

@RestController
class FinanceServicePayableController(private val service: FinanceServicePayable) {
    @GetMapping("/v1/finance/organizations/{org}/service-payables")
    fun page(http: HttpServletRequest, @PathVariable org: UUID, @RequestParam(defaultValue = "0") offset: Int) =
        privateResponse(service.page(actor(http), org, offset))

    @PostMapping("/v1/finance/organizations/{org}/service-payables")
    fun request(http: HttpServletRequest, @PathVariable org: UUID, @RequestBody input: ServicePayableRequest) =
        privateResponse(service.request(actor(http), org, input, correlation(http, input.operationId)))

    @PostMapping("/v1/finance/organizations/{org}/service-payables/{id}/post")
    fun post(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable id: UUID, @RequestBody input: ServicePayableOperation) =
        privateResponse(service.post(actor(http), org, id, input.operationId, correlation(http, input.operationId)))

    @GetMapping("/v1/finance/organizations/{org}/service-payables/journals/{journal}")
    fun postedSource(http: HttpServletRequest, @PathVariable org: UUID, @PathVariable journal: UUID) =
        privateResponse(service.postedSource(actor(http), org, journal))

    @GetMapping("/v1/finance/service-payable-reviews/{id}")
    fun review(http: HttpServletRequest, @PathVariable id: UUID) = privateResponse(service.review(actor(http), id))

    private fun actor(http: HttpServletRequest) = HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED", "Finance identity required.", HttpStatus.UNAUTHORIZED)

    private fun correlation(http: HttpServletRequest, id: UUID) = HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey, id)
    }.correlationId

    private fun <T> privateResponse(data: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data)
}

private fun ResultSet.serviceUuid(name: String) = getObject(name, UUID::class.java)
private fun ResultSet.document(idColumn: String) = ServicePayableDocument(requireNotNull(serviceUuid(idColumn)),
    getString("display_name"), getString("invoice_number"), getDate("invoice_date").toString(), getString("currency").trim(),
    getBigDecimal("gross").toPlainString(), getBigDecimal("tax").toPlainString())
private fun servicePayableId(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun servicePayableHidden(): Nothing = throw ProductApiException("FINANCE_SERVICE_PAYABLE_UNAVAILABLE",
    "Purchased service accounting is unavailable.", HttpStatus.NOT_FOUND)
private fun servicePayableStale(): Nothing = throw ProductApiException("FINANCE_SERVICE_PAYABLE_STALE",
    "The service document, treatment, approval, settlement or period changed.", HttpStatus.CONFLICT)
