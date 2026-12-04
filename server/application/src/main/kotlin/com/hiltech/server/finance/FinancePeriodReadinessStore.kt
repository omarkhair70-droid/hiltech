package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.security.MessageDigest
import java.util.HexFormat

data class FinancePeriodReadinessCheck(val code:String,val state:String,val count:Long?=null)
data class FinancePeriodControlDifference(
    val checkCode: String,
    val currency: String,
    val accountCode: String?,
    val expectedBalance: String,
    val postedBalance: String?,
    val difference: String?,
)
data class FinancePeriodReadiness(val organizationId:UUID,val periodId:UUID,val dateStart:String,val dateEnd:String,
    val periodState:String,val observedAt:String,val fullPostedScope:Boolean,
    val journalCount:Long?,val snapshotSha256:String?,val checks:List<FinancePeriodReadinessCheck>,
    val canCertifyCompleteClose:Boolean=false,
    val sourceEvidenceSha256: String? = null,
    val controlDifferences: List<FinancePeriodControlDifference> = emptyList())

private val reconciliationCodes = listOf(
    "PERIOD_END_AP", "PERIOD_END_AR", "PERIOD_END_EMPLOYEE", "PERIOD_END_PAYROLL", "PERIOD_END_TREASURY",
)
private const val SUPPLIER_SETTLEMENT_CHECK = "PERIOD_END_SUPPLIER_SETTLEMENTS"
private data class FinanceReconciliationEvidence(val code: String, val sources: Long, val exceptions: Long, val digest: String) {
    fun check() = when {
        exceptions > 0 -> FinancePeriodReadinessCheck(code, "REVIEW", exceptions)
        sources > 0 -> FinancePeriodReadinessCheck(code, "PASS", 0)
        else -> FinancePeriodReadinessCheck(code, "NOT_VERIFIED")
    }
}

internal fun financeCloseChecklistDigest(report: FinancePeriodReadiness, priorLedgerDigest: String): String {
    val canonical = buildList {
        addAll(listOf(report.organizationId, report.periodId, report.dateStart, report.dateEnd,
            report.snapshotSha256, report.sourceEvidenceSha256, priorLedgerDigest).map { it.toString() })
        report.checks.sortedBy { it.code }.forEach { add("${it.code}:${it.state}:${it.count ?: ""}") }
    }.joinToString("|")
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)))
}

internal fun financePeriodDiagnosticChecks(ended:Boolean,structural:Boolean,journals:Long,invalid:Long,
    earlierInvalid:Long,gaps:Boolean,earlierOpen:Long,unbalancedCurrencies:Long,missingOpenings:Long,
    positionExceptions:Long,cashExceptions:Long,
    inventory:FinancePeriodReadinessCheck=FinancePeriodReadinessCheck("PERIOD_END_INVENTORY","NOT_VERIFIED"),
):List<FinancePeriodReadinessCheck> = listOf(
    FinancePeriodReadinessCheck("PERIOD_ENDED",if(ended)"PASS" else "BLOCKED"),
    FinancePeriodReadinessCheck("POSTED_JOURNAL_INTEGRITY",if(structural)"PASS" else "BLOCKED",invalid),
    FinancePeriodReadinessCheck("RECORDED_ACTIVITY",if(journals>0)"PASS" else "REVIEW",journals),
    FinancePeriodReadinessCheck("PRIOR_JOURNAL_INTEGRITY",if(earlierInvalid==0L)"PASS" else "BLOCKED",earlierInvalid),
    FinancePeriodReadinessCheck("PERIOD_CONTINUITY",if(gaps)"BLOCKED" else "PASS"),
    FinancePeriodReadinessCheck("PRIOR_PERIOD_CLOSURES",if(earlierOpen==0L)"PASS" else "REVIEW",earlierOpen),
    FinancePeriodReadinessCheck("POSTED_TRIAL_BALANCE",if(unbalancedCurrencies==0L&&journals>0)"PASS" else if(unbalancedCurrencies>0)"BLOCKED" else "REVIEW",unbalancedCurrencies),
    FinancePeriodReadinessCheck("RECORDED_OPENING_BASIS",if(missingOpenings==0L&&journals>0)"PASS" else "REVIEW",missingOpenings),
    FinancePeriodReadinessCheck("RECORDED_POSITION_EQUATION",if(positionExceptions==0L&&journals>0)"PASS" else "REVIEW",positionExceptions),
    FinancePeriodReadinessCheck("RECORDED_CASH_CLASSIFICATION",if(cashExceptions==0L&&journals>0)"PASS" else "REVIEW",cashExceptions),
    inventory,
    FinancePeriodReadinessCheck("SUBLEDGER_COMPLETENESS","NOT_VERIFIED"),
    FinancePeriodReadinessCheck("COMPANY_CLOSE_CERTIFICATION","NOT_VERIFIED")
)

internal class FinancePeriodReadinessStore(private val jdbc:JdbcTemplate){
    private val inventory = FinancePeriodInventoryStore(jdbc)
    private val treasury = FinancePeriodTreasuryStore(jdbc)
    private val obligations = FinancePeriodObligationBalances(jdbc)
    private data class Period(val start:String,val end:String,val state:String)
    private fun period(org:UUID,id:UUID):Period?=jdbc.query("""
        SELECT p.date_start,p.date_end,CASE WHEN EXISTS(SELECT 1 FROM finance_gl_period_close c
         WHERE c.organization_id=p.organization_id AND c.period_id=p.id) THEN 'CLOSED' ELSE p.state END
        FROM finance_gl_period p WHERE p.organization_id=? AND p.id=?
    """.trimIndent(),{r,_->Period(r.getDate(1).toString(),r.getDate(2).toString(),r.getString(3))},org,id).singleOrNull()
    fun restricted(org:UUID,id:UUID,at:Instant):FinancePeriodReadiness?{
        val p=period(org,id)?:return null
        return FinancePeriodReadiness(org,id,p.start,p.end,p.state,at.toString(),false,null,null,
            listOf(FinancePeriodReadinessCheck("FULL_POSTED_SCOPE","NOT_VERIFIED")))
    }
    fun read(org:UUID,id:UUID,at:Instant,b:FinanceDeskBalances):FinancePeriodReadiness?{
        val p=period(org,id)?:return null
        check(b.organizationId==org&&b.periodId==id&&b.dateStart==p.start&&b.dateEnd==p.end)
        check(b.includedSources.containsAll(listOf("AP","AR","AP_REVERSAL","OPENING_BALANCE","STOCKTAKE_ADJUSTMENT","STOCK_CONSUMPTION",
            "PAYROLL_ACCRUAL","PAYROLL_PAYMENT","PAYROLL_RETURN","PAYROLL_VOID")))
        val row=jdbc.queryForMap("""SELECT journal_count,snapshot_sha256,invalid_journal_count,structurally_balanced,
            (last_posted_at IS NULL OR last_posted_at<=?) AS observed_postings
            FROM finance_gl_period_integrity WHERE organization_id=? AND period_id=?""",at.atOffset(ZoneOffset.UTC),org,id)
        val earlier=jdbc.queryForMap("""SELECT count(*) FILTER(WHERE NOT i.structurally_balanced) AS invalid,
            count(*) FILTER(WHERE p.state<>'CLOSED' AND NOT EXISTS(SELECT 1 FROM finance_gl_period_close c
              WHERE c.organization_id=p.organization_id AND c.period_id=p.id)) AS open_count
            FROM finance_gl_period p JOIN finance_gl_period_integrity i ON i.organization_id=p.organization_id AND i.period_id=p.id
            WHERE p.organization_id=? AND p.date_end<?""",org,LocalDate.parse(p.start))
        val journals=(row["journal_count"] as Number).toLong()
        val invalid=(row["invalid_journal_count"] as Number).toLong()
        val ended = LocalDate.ofInstant(at, ZoneOffset.UTC).isAfter(LocalDate.parse(p.end))
        val inventoryCheck = if (ended && !b.priorCoverageHasGaps) inventory.check(b, at)
            else FinancePeriodReadinessCheck("PERIOD_END_INVENTORY", "NOT_VERIFIED")
        val sourceEvidence = if (ended && !b.priorCoverageHasGaps) {
            jdbc.query("SELECT * FROM finance_period_source_reconciliation(?, ?, ?)",
                { rs, _ -> FinanceReconciliationEvidence(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4)) },
                org, id, at.atOffset(ZoneOffset.UTC))
        } else emptyList()
        check(sourceEvidence.isEmpty() || sourceEvidence.map { it.code } == reconciliationCodes)
        val reconciliation = if (sourceEvidence.isEmpty()) {
            reconciliationCodes.map { FinancePeriodReadinessCheck(it, "NOT_VERIFIED") }
        } else sourceEvidence.map { it.check() }
        val supplierEvidence = if (sourceEvidence.isNotEmpty()) {
            jdbc.query("SELECT * FROM finance_period_supplier_settlement_evidence(?, ?, ?)",
                { rs, _ -> FinanceReconciliationEvidence(SUPPLIER_SETTLEMENT_CHECK, rs.getLong(1), rs.getLong(2), rs.getString(3)) },
                org, id, at.atOffset(ZoneOffset.UTC)).singleOrNull()?.takeIf { it.sources > 0 }
        } else null
        val supplierCheck = supplierEvidence?.let {
            FinancePeriodReadinessCheck(it.code, if (it.exceptions > 0) "BLOCKED" else "PASS", it.exceptions)
        }
        val treasuryEvidence = if (ended && !b.priorCoverageHasGaps) treasury.read(b, at) else null
        val treasuryChecks = treasuryEvidence?.checks ?: financeTreasuryClosingCodes.map {
            FinancePeriodReadinessCheck(it, "NOT_VERIFIED")
        }
        val obligationResult = if (ended && !b.priorCoverageHasGaps && row["observed_postings"] == true) {
            obligations.read(b, at)
        } else null
        val obligationChecks = obligationResult?.checks
            ?: financeObligationBalanceCodes.map { FinancePeriodReadinessCheck(it, "NOT_VERIFIED") }
        val checks=financePeriodDiagnosticChecks(ended,
            row["structurally_balanced"]==true&&row["observed_postings"]==true,journals,invalid,
            (earlier["invalid"] as Number).toLong(),b.priorCoverageHasGaps,(earlier["open_count"] as Number).toLong(),
            b.totals.count{!it.balanced}.toLong(),b.totals.count{it.currency !in b.recordedOpeningCurrencies}.toLong(),
            b.positions.count{!it.equationBalances||it.unclassifiedDebitNet.toBigDecimal().signum()!=0}.toLong(),
            b.cashFlow.count{!it.reconcilesToLedger||it.categories.any{c->c.category=="UNCLASSIFIED"&&
                (c.debit.toBigDecimal().signum()!=0||c.credit.toBigDecimal().signum()!=0)}}.toLong(),
            inventoryCheck) + reconciliation + treasuryChecks + obligationChecks + listOfNotNull(supplierCheck)
        val evidenceDigest = sourceEvidence.takeIf { it.isNotEmpty() }?.let { rows ->
            val evidence = rows.joinToString("|") { "${it.code}:${it.sources}:${it.exceptions}:${it.digest}" }
            val supplier = supplierEvidence?.let { "|${it.code}:${it.sources}:${it.exceptions}:${it.digest}" }.orEmpty()
            val canonical = evidence + "|" + treasuryEvidence?.fingerprintInput.orEmpty() + supplier
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)))
        }
        return FinancePeriodReadiness(org,id,p.start,p.end,p.state,at.toString(),true,journals,row["snapshot_sha256"].toString(),checks,
            sourceEvidenceSha256 = evidenceDigest, controlDifferences = obligationResult?.differences.orEmpty())
    }
}
