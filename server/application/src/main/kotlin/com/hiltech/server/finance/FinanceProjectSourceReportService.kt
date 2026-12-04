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
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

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
)

data class FinanceProjectSourceChoice(val id: UUID, val code: String, val name: String)

data class FinanceProjectSourceChoices(
    val organizationId: UUID,
    val projects: List<FinanceProjectSourceChoice>,
    val offset: Int,
    val hasMore: Boolean,
)

/** Source facts only, no guessed procurement/warehouse costs or gross margin. */
@Service
class FinanceProjectSourceReportService @org.springframework.beans.factory.annotation.Autowired constructor(
    private val jdbc:JdbcTemplate,
    private val approvals:ApprovalPersistencePort,
    private val environment:Environment,
    private val clock:Clock,
    private val operationalAuthority: OperationalAuthorityPort? = null,
) {
    @Transactional(readOnly=true)
    fun read(
        actor:UUID,org:UUID,project:UUID,limit:Int=100,offset:Int=0,
    ):FinanceProjectSourceReport {
        requireReader(actor, org)
        if (limit !in 1..500 || offset !in 0..100_000) denied()
        if(jdbc.queryForObject(
            """SELECT EXISTS(SELECT 1 FROM project
               WHERE id=? AND organization_id=?)""",
            Boolean::class.java,project,org,
        )!=true)denied()
        val data=jdbc.query(
            """
            SELECT e.*, p.date_start, p.date_end
            FROM finance_project_source_event_current e
            LEFT JOIN finance_gl_period p ON p.organization_id = e.organization_id AND p.id = e.period_id
            WHERE e.organization_id=? AND e.project_id=?
            ORDER BY e.event_at DESC, e.source_event_id DESC, e.source_kind
            LIMIT ? OFFSET ?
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
            )},org,project,limit+1,offset,
        )
        return FinanceProjectSourceReport(org,project,
            data.take(limit),data.size>limit,observedAt = clock.instant().toString(),offset = offset)
    }

    @Transactional(readOnly = true)
    fun choices(actor: UUID, org: UUID, search: String, offset: Int): FinanceProjectSourceChoices {
        requireReader(actor, org)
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

    private fun requireReader(actor: UUID, org: UUID) {
        if (!environment.getProperty("hiltech.finance.project-sources.enabled", Boolean::class.java, false)) denied()
        val property = "hiltech.finance.project-sources.reader-authority-key"
        currentOperationalAuthority(operationalAuthority, approvals, actor, org, property,
            environment.getProperty(property), clock.instant()) ?: denied()
    }

    private fun denied():Nothing=throw ProductApiException(
        "FINANCE_PROJECT_SOURCE_UNAVAILABLE",
        "Company Finance source reporting permission required.",
        HttpStatus.NOT_FOUND,
    )
}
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
    ):ResponseEntity<FinanceProjectSourceReport> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(reports.read(actor(http),orgId,projectId,limit,offset))

    @GetMapping("/v1/finance/organizations/{orgId}/project-source-choices")
    fun choices(
        http: HttpServletRequest,
        @PathVariable orgId: UUID,
        @RequestParam(defaultValue = "") search: String,
        @RequestParam(defaultValue = "0") offset: Int,
    ): ResponseEntity<FinanceProjectSourceChoices> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(reports.choices(actor(http), orgId, search, offset))
    private fun actor(http:HttpServletRequest):UUID =
        HiltechRequestContext.current(http).identityId
            ?.let{runCatching{UUID.fromString(it)}.getOrNull()}
            ?:throw ProductApiException(
                "UNAUTHENTICATED","Finance identity required.",
                HttpStatus.UNAUTHORIZED)
}
