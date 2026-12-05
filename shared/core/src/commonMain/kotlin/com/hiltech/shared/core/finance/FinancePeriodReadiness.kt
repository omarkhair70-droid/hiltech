package com.hiltech.shared.core.finance

import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
data class FinancePeriodReadinessCheckDto(
    val code: String,
    val state: String,
    val count: Long? = null,
)

@Serializable
data class FinancePeriodControlDifferenceDto(
    val checkCode: String,
    val currency: String,
    val accountCode: String? = null,
    val expectedBalance: String,
    val postedBalance: String? = null,
    val difference: String? = null,
)

@Serializable
data class FinancePeriodReadinessDto(
    val organizationId: String,
    val periodId: String,
    val dateStart: String,
    val dateEnd: String,
    val periodState: String,
    val observedAt: String,
    val fullPostedScope: Boolean,
    val journalCount: Long? = null,
    val snapshotSha256: String? = null,
    val checks: List<FinancePeriodReadinessCheckDto>,
    val canCertifyCompleteClose: Boolean,
    val controlDifferences: List<FinancePeriodControlDifferenceDto> = emptyList(),
)

private val countedChecks = setOf(
    "POSTED_JOURNAL_INTEGRITY", "RECORDED_ACTIVITY", "PRIOR_JOURNAL_INTEGRITY",
    "PRIOR_PERIOD_CLOSURES", "POSTED_TRIAL_BALANCE", "RECORDED_OPENING_BASIS",
    "RECORDED_POSITION_EQUATION", "RECORDED_CASH_CLASSIFICATION",
)
private val basicChecks = setOf("PERIOD_ENDED", "PERIOD_CONTINUITY")
private const val INVENTORY_CHECK = "PERIOD_END_INVENTORY"
private const val SUPPLIER_SETTLEMENT_CHECK = "PERIOD_END_SUPPLIER_SETTLEMENTS"
private val unverifiedChecks = setOf("SUBLEDGER_COMPLETENESS", "COMPANY_CLOSE_CERTIFICATION")
private val reconciliationChecks = setOf(
    "PERIOD_END_AP", "PERIOD_END_AR", "PERIOD_END_TREASURY", "PERIOD_END_EMPLOYEE", "PERIOD_END_PAYROLL",
)
private val treasuryClosingChecks = setOf("PERIOD_END_BANK_BALANCE", "PERIOD_END_CASH_COUNT")
private val obligationBalanceChecks = setOf("PERIOD_END_AP_CONTROL_ACCOUNT", "PERIOD_END_AR_CONTROL_ACCOUNT")
private val readinessStates = setOf("PASS", "BLOCKED", "REVIEW")
private val snapshotDigest = Regex("[0-9a-f]{64}")

internal fun financePeriodReadinessMatches(
    report: FinancePeriodReadinessDto,
    organizationId: String,
    period: FinanceDeskPeriodDto,
): Boolean {
    if (!report.organizationId.equals(organizationId, ignoreCase = true) ||
        !report.periodId.equals(period.id, ignoreCase = true) ||
        report.dateStart != period.dateStart || report.dateEnd != period.dateEnd ||
        report.periodState !in setOf("OPEN", "CLOSED") ||
        !report.observedAt.endsWith("Z") || Instant.parseOrNull(report.observedAt) == null ||
        report.canCertifyCompleteClose
    ) return false

    if (!report.fullPostedScope) {
        return report.journalCount == null && report.snapshotSha256 == null &&
            report.controlDifferences.isEmpty() &&
            report.checks == listOf(FinancePeriodReadinessCheckDto("FULL_POSTED_SCOPE", "NOT_VERIFIED"))
    }

    val journalCount = report.journalCount ?: return false
    if (journalCount < 0 || report.snapshotSha256?.matches(snapshotDigest) != true) return false
    return financeCloseChecksMatch(report.checks, journalCount, requireReconciliation = false) &&
        financePeriodControlDifferencesMatch(report)
}

private val controlCurrency = Regex("[A-Z]{3}")
private val controlBalance = Regex("-?[0-9]+([.][0-9]{1,6})?")

private fun financePeriodControlDifferencesMatch(report: FinancePeriodReadinessDto): Boolean {
    val differences = report.controlDifferences
    if (differences.isEmpty()) return true
    val checks = report.checks.filter { it.code in obligationBalanceChecks && it.state == "BLOCKED" }
    if (differences.groupingBy { it.checkCode }.eachCount() !=
        checks.associate { it.code to minOf(25L, checkNotNull(it.count)).toInt() } ||
        differences.distinctBy { Triple(it.checkCode, it.currency, it.accountCode) }.size != differences.size
    ) return false
    return differences.all { row ->
        if (!controlCurrency.matches(row.currency) || !controlBalance.matches(row.expectedBalance)) return@all false
        val code = row.accountCode
        if (code == null) return@all row.postedBalance == null && row.difference == null
        val posted = row.postedBalance ?: return@all false
        val difference = row.difference ?: return@all false
        code.isNotBlank() && code.length <= 64 && difference.any { it in '1'..'9' } &&
            financeBalanceDifferenceValid(row.expectedBalance, posted, difference)
    }
}

internal fun financeCloseChecksMatch(
    items: List<FinancePeriodReadinessCheckDto>,
    journalCount: Long,
    requireReconciliation: Boolean,
): Boolean {
    val checks = items.associateBy { it.code }
    val base = countedChecks + basicChecks + unverifiedChecks + INVENTORY_CHECK
    val withReconciliation = base + reconciliationChecks
    val withTreasury = withReconciliation + treasuryClosingChecks
    val withObligationBalances = withTreasury + obligationBalanceChecks
    val recognized = listOf(withReconciliation, withTreasury, withObligationBalances, withObligationBalances + SUPPLIER_SETTLEMENT_CHECK)
    if (checks.size != items.size ||
        (checks.keys !in recognized && (requireReconciliation || checks.keys != base))) return false
    val activity = checks.getValue("RECORDED_ACTIVITY")
    if (activity.count != journalCount || activity.state != (if (journalCount == 0L) "REVIEW" else "PASS")) return false
    return items.all { check ->
        when (check.code) {
            in countedChecks -> check.count != null && check.count >= 0 && check.state in readinessStates
            in basicChecks -> check.count == null && check.state in setOf("PASS", "BLOCKED")
            SUPPLIER_SETTLEMENT_CHECK -> when (check.state) {
                "PASS" -> check.count == 0L
                "BLOCKED" -> check.count != null && check.count > 0
                else -> false
            }
            INVENTORY_CHECK, in reconciliationChecks, in treasuryClosingChecks, in obligationBalanceChecks -> when (check.state) {
                "PASS" -> check.count == 0L
                "BLOCKED", "REVIEW" -> check.count != null && check.count > 0
                "NOT_VERIFIED" -> check.count == null
                else -> false
            }
            else -> check.count == null && check.state == "NOT_VERIFIED"
        }
    }
}
