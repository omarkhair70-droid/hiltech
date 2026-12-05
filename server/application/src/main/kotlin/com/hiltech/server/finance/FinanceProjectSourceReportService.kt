package com.hiltech.server.finance

import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.currentOperationalAuthority

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.ProductApiException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.env.Environment
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

data class FinanceProjectObligation(
    val outstandingAmount: String?,
    val dueDate: String?,
    val reviewRequired: Boolean,
)

data class FinanceProjectSourceEvent(
    val sourceKind:String,
    val sourceId:UUID,
    val currency:String,
    val originalAmount:String,
    val sourceRecordedAt:String,
    val glRecognized:Boolean,
    val observedBankAllocation:Boolean,
    val reversed:Boolean,
    val status:String,
    val bankReconciled:Boolean=false,
    val journalId: UUID? = null,
    val sourceRecordId: UUID? = null,
    val reversalJournalId: UUID? = null,
    val fiscalPeriodStart: String? = null,
    val fiscalPeriodEnd: String? = null,
    val obligation: FinanceProjectObligation? = null,
)
data class FinanceProjectPostedContribution(
    val periodId: UUID,
    val periodStart: String,
    val periodEnd: String,
    val currency: String,
    val revenue: String,
    val directCost: String,
    val contribution: String,
    val journalCount: Long,
    val journalsNeedingReview: Long,
    val allocatedCost: String? = null,
    val afterAllocatedCosts: String? = null,
)

data class FinanceProjectSourceReport(
    val organizationId:UUID,
    val projectId:UUID,
    val records:List<FinanceProjectSourceEvent>,
    val hasMore:Boolean,
    val isAProfitAndLossStatement:Boolean=false,
    val isBankReconciliation:Boolean=false,
    val mixesDifferentCurrencies:Boolean=false,
    val observedAt: String,
    val offset: Int,
    val postedContribution: List<FinanceProjectPostedContribution>? = null,
    val canReadBilling: Boolean = false,
)

data class FinanceProjectSourceChoice(val id: UUID, val code: String, val name: String)

data class FinanceProjectSourceChoices(
    val organizationId: UUID,
    val projects: List<FinanceProjectSourceChoice>,
    val offset: Int,
    val hasMore: Boolean,
)

/** Exact project journals and their posted direct contribution. */
@Service
class FinanceProjectSourceReportService @org.springframework.beans.factory.annotation.Autowired constructor(
    private val jdbc:JdbcTemplate,
    private val approvals:ApprovalPersistencePort,
    private val environment:Environment,
    private val clock:Clock,
    private val operationalAuthority: OperationalAuthorityPort? = null,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun read(
        actor:UUID,org:UUID,project:UUID,limit:Int=100,offset:Int=0, includeContribution:Boolean=false,
    ):FinanceProjectSourceReport {
        val observedAt = clock.instant()
        requireReader(actor, org, observedAt)
        if (limit !in 1..500 || offset !in 0..100_000) denied()
        if(jdbc.queryForObject(
            """SELECT EXISTS(SELECT 1 FROM project
               WHERE id=? AND organization_id=?)""",
            Boolean::class.java,project,org,
        )!=true)denied()
        val canReadObligations = hasReadAuthority(actor, org, "hiltech.finance.ap-ar-balances", observedAt)
        val data=jdbc.query(
            """
            WITH page AS (
                SELECT * FROM finance_project_source_event_current
                WHERE organization_id=? AND project_id=?
                ORDER BY event_at DESC, source_event_id DESC, source_kind
                LIMIT ? OFFSET ?
            )
            SELECT e.*, p.date_start, p.date_end,
                b.accounting_state AS obligation_state, b.outstanding_amount, b.contractual_due_date
            FROM page e
            LEFT JOIN finance_gl_period p ON p.organization_id = e.organization_id AND p.id = e.period_id
            LEFT JOIN finance_ap_ar_source_balance b ON ?
                AND b.organization_id = e.organization_id AND b.journal_id = e.journal_id AND b.currency = e.currency
                AND b.source_kind = CASE e.source_kind WHEN 'AP_PAYABLE' THEN 'AP' WHEN 'AR_RECEIVABLE' THEN 'AR' END
            ORDER BY e.event_at DESC, e.source_event_id DESC, e.source_kind
            """.trimIndent(),
            {rs,_ ->FinanceProjectSourceEvent(
                sourceKind=rs.getString("source_kind"),
                sourceId=rs.getObject("source_event_id",UUID::class.java),
                currency=rs.getString("currency").trim(),
                originalAmount=rs.getBigDecimal("original_amount").toPlainString(),
                sourceRecordedAt=rs.getObject("event_at", OffsetDateTime::class.java).toInstant().toString(),
                glRecognized=rs.getBoolean("gl_recognized"),
                observedBankAllocation=rs.getBoolean("confirmed_bank_allocation"),
                reversed=rs.getBoolean("reversed"),
                status=rs.getString("source_status"),
                journalId = rs.getObject("journal_id", UUID::class.java),
                sourceRecordId = rs.getObject("source_record_id", UUID::class.java),
                reversalJournalId = rs.getObject("reversal_journal_id", UUID::class.java),
                fiscalPeriodStart = rs.getDate("date_start")?.toString(),
                fiscalPeriodEnd = rs.getDate("date_end")?.toString(),
                obligation = rs.getString("obligation_state")?.let { state ->
                    FinanceProjectObligation(
                        rs.getBigDecimal("outstanding_amount")?.takeIf { it.signum() >= 0 }?.toPlainString(),
                        rs.getDate("contractual_due_date")?.toString(),
                        state in setOf("OVERALLOCATED_EXCEPTION", "REVERSED_WITH_BANK_ALLOCATION_EXCEPTION"),
                    )
                },
            )},org,project,limit+1,offset,canReadObligations,
        )
        return FinanceProjectSourceReport(org,project,
            data.take(limit),data.size>limit,observedAt = observedAt.toString(),offset = offset,
            postedContribution = if (includeContribution) postedProjectContribution(jdbc,org,project) else null,
            canReadBilling = canReadObligations && hasBillingAwardAuthority(actor,org,observedAt))
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun billing(actor: UUID, org: UUID, project: UUID, offset: Int): FinanceProjectBillingReport {
        val at = clock.instant()
        requireReader(actor,org,at)
        if (offset !in 0..100_000 ||
            !hasReadAuthority(actor,org,"hiltech.finance.ap-ar-balances",at) ||
            !hasBillingAwardAuthority(actor,org,at) ||
            jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM project WHERE organization_id=? AND id=?)",
                Boolean::class.java,org,project)!=true) denied()
        return readProjectBilling(jdbc,org,project,offset)
    }

    @Transactional(readOnly = true)
    fun choices(actor: UUID, org: UUID, search: String, offset: Int): FinanceProjectSourceChoices {
        requireReader(actor, org, clock.instant())
        if (search.length > 100 || offset !in 0..100_000) denied()
        val term = search.trim()
        val pageSize = 25
        val data = jdbc.query(
            """
            SELECT id, project_code, name
            FROM project
            WHERE organization_id = ?
              AND (strpos(lower(project_code), lower(?)) > 0 OR strpos(lower(name), lower(?)) > 0)
            ORDER BY project_code
            LIMIT ? OFFSET ?
            """.trimIndent(),
            { row, _ -> FinanceProjectSourceChoice(
                row.getObject("id", UUID::class.java), row.getString("project_code"), row.getString("name"),
            ) },
            org, term, term, pageSize + 1, offset,
        )
        return FinanceProjectSourceChoices(org, data.take(pageSize), offset, data.size > pageSize)
    }

    private fun requireReader(actor: UUID, org: UUID, at: Instant) {
        if (!hasReadAuthority(actor, org, "hiltech.finance.project-sources", at)) denied()
    }

    private fun hasReadAuthority(actor: UUID, org: UUID, prefix: String, at: Instant): Boolean {
        if (!environment.getProperty("$prefix.enabled", Boolean::class.java, false)) return false
        val property = "$prefix.reader-authority-key"
        return currentOperationalAuthority(operationalAuthority, approvals, actor, org, property,
            environment.getProperty(property), at) != null
    }

    private fun hasBillingAwardAuthority(actor: UUID, org: UUID, at: Instant): Boolean {
        if (!environment.getProperty("hiltech.finance.receivables.sales-award-source-readiness.enabled",
                Boolean::class.java,false)) return false
        val property = "hiltech.finance.receivables.sales-award-source-review-authority-key"
        return currentOperationalAuthority(operationalAuthority,approvals,actor,org,property,
            environment.getProperty(property),at)!=null
    }

    private fun denied():Nothing=throw ProductApiException(
        "FINANCE_PROJECT_SOURCE_UNAVAILABLE",
        "Company Finance source reporting permission required.",
        HttpStatus.NOT_FOUND,
    )
}
internal fun postedProjectContribution(jdbc: JdbcTemplate, org: UUID, project: UUID): List<FinanceProjectPostedContribution> =
    jdbc.query("""
        WITH amounts AS (
            SELECT l.organization_id,l.period_id,l.currency,l.journal_id,
                   l.revenue,l.direct_cost,null::numeric AS allocated_cost,l.needs_review
            FROM finance_project_posted_contribution_line l WHERE l.organization_id=? AND l.project_id=?
            UNION ALL
            SELECT d.organization_id,d.period_id,d.currency,d.journal_id,0,0,d.allocated_cost,false
            FROM finance_project_distributed_cost_line d WHERE d.organization_id=? AND d.project_id=?
        ), latest_periods AS (
            SELECT p.organization_id,p.id,p.date_start,p.date_end
            FROM finance_gl_period p
            WHERE p.organization_id=? AND EXISTS (SELECT FROM amounts l WHERE l.period_id=p.id)
            ORDER BY p.date_end DESC,p.id LIMIT 12
        )
        SELECT p.id,p.date_start,p.date_end,l.currency,sum(l.revenue) revenue,sum(l.direct_cost) direct_cost,
               sum(l.revenue-l.direct_cost) contribution,count(DISTINCT l.journal_id) journal_count,
               count(DISTINCT l.journal_id) FILTER(WHERE l.needs_review) journals_needing_review,
               sum(l.allocated_cost) allocated_cost,
               CASE WHEN count(l.allocated_cost)>0 THEN sum(l.revenue-l.direct_cost)-sum(l.allocated_cost) END AS after_allocated_costs
        FROM latest_periods p JOIN amounts l ON l.organization_id=p.organization_id AND l.period_id=p.id
        GROUP BY p.id,p.date_start,p.date_end,l.currency
        ORDER BY p.date_end DESC,p.id,l.currency
    """.trimIndent(), { row,_ ->
        FinanceProjectPostedContribution(
            row.getObject("id",UUID::class.java),row.getDate("date_start").toString(),row.getDate("date_end").toString(),
            row.getString("currency").trim(),row.getBigDecimal("revenue").toPlainString(),row.getBigDecimal("direct_cost").toPlainString(),
            row.getBigDecimal("contribution").toPlainString(),row.getLong("journal_count"),row.getLong("journals_needing_review"),
            row.getBigDecimal("allocated_cost")?.toPlainString(),row.getBigDecimal("after_allocated_costs")?.toPlainString(),
        )
    },org,project,org,project,org)

@RestController
class FinanceProjectSourceReportController(
    private val reports:FinanceProjectSourceReportService,
) {
    @GetMapping("/v1/finance/organizations/{orgId}/projects/{projectId}/source-events")
    fun read(
        http:HttpServletRequest,@PathVariable orgId:UUID,
        @PathVariable projectId:UUID,
        @RequestParam(defaultValue="100") limit:Int,
        @RequestParam(defaultValue="0") offset:Int,
        @RequestParam(defaultValue="false") includeContribution:Boolean,
    ):ResponseEntity<FinanceProjectSourceReport> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(reports.read(actor(http),orgId,projectId,limit,offset,includeContribution))

    @GetMapping("/v1/finance/organizations/{orgId}/project-source-choices")
    fun choices(
        http: HttpServletRequest,
        @PathVariable orgId: UUID,
        @RequestParam(defaultValue = "") search: String,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<FinanceProjectSourceChoices> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(reports.choices(actor(http), orgId, search, offset))

    @GetMapping("/v1/finance/organizations/{orgId}/projects/{projectId}/billing")
    fun billing(
        http: HttpServletRequest, @PathVariable orgId: UUID, @PathVariable projectId: UUID,
        @RequestParam(defaultValue="0") offset: Int,
    ): ResponseEntity<FinanceProjectBillingReport> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(reports.billing(actor(http),orgId,projectId,offset))
    private fun actor(http:HttpServletRequest):UUID =
        HiltechRequestContext.current(http).identityId
            ?.let{runCatching{UUID.fromString(it)}.getOrNull()}
            ?:throw ProductApiException(
                "UNAUTHENTICATED","Finance identity required.",
                HttpStatus.UNAUTHORIZED)
}
