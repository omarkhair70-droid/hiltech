package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

internal data class FinanceTreasuryClosingEvidence(val checks: List<FinancePeriodReadinessCheck>, val fingerprintInput: String)

internal class FinancePeriodTreasuryStore(private val jdbc: JdbcTemplate) {
    private data class TreasurySource(
        val kind: String, val instrument: UUID, val account: UUID?, val currency: String,
        val evidence: UUID?, val amount: BigDecimal?,
    )

    fun read(balances: FinanceDeskBalances, at: Instant): FinanceTreasuryClosingEvidence {
        val amounts = balances.rows.associate {
            (it.accountId to it.currency) to (it.closingDebit.toBigDecimal() - it.closingCredit.toBigDecimal())
        }
        val rows = jdbc.query(
            treasuryClosingSql,
            { row, _ -> TreasurySource(row.getString(1), row.getObject(2, UUID::class.java),
                row.getObject(3, UUID::class.java), row.getString(4).trim(), row.getObject(5, UUID::class.java), row.getBigDecimal(6)) },
            balances.organizationId, LocalDate.parse(balances.dateEnd), at.atOffset(ZoneOffset.UTC),
        )
        fun ledgerAmount(source: TreasurySource) = source.account?.let { amounts[it to source.currency] }
        val checks = financeTreasuryClosingCodes.map { code ->
            val sources = rows.filter { it.kind == code }
            val unavailable = sources.count { it.amount == null || ledgerAmount(it) == null }
            val mismatches = sources.count {
                val ledger = ledgerAmount(it)
                ledger != null && it.amount != null && ledger.compareTo(it.amount) != 0
            }
            when {
                mismatches > 0 -> FinancePeriodReadinessCheck(code, "BLOCKED", mismatches.toLong())
                unavailable > 0 -> FinancePeriodReadinessCheck(code, "REVIEW", unavailable.toLong())
                sources.isEmpty() -> FinancePeriodReadinessCheck(code, "NOT_VERIFIED")
                else -> FinancePeriodReadinessCheck(code, "PASS", 0)
            }
        }
        val input = rows.joinToString("|") {
            "${it.kind}:${it.instrument}:${it.account}:${it.currency}:${it.evidence}:${it.amount?.stripTrailingZeros()?.toPlainString()}"
        }
        return FinanceTreasuryClosingEvidence(checks, input)
    }
}

internal val financeTreasuryClosingCodes = listOf("PERIOD_END_BANK_BALANCE", "PERIOD_END_CASH_COUNT")

private val treasuryClosingSql = """
    WITH bounds AS (
        SELECT org, closing_day, observed_at, (closing_day + 1)::timestamp AT TIME ZONE 'UTC' AS cutoff
        FROM (SELECT CAST(? AS uuid) AS org, CAST(? AS date) AS closing_day, CAST(? AS timestamptz) AS observed_at) input
    )
    SELECT 'PERIOD_END_BANK_BALANCE' AS kind, b.id AS instrument, a.id AS account, b.currency, s.evidence, s.amount
    FROM bounds x JOIN finance_bank_account_register b ON b.organization_id = x.org AND b.created_at < x.cutoff
    LEFT JOIN finance_gl_account a ON a.organization_id = x.org AND a.treasury_bank_account_id = b.id
        AND a.account_kind = 'BANK_ASSET' AND a.currency = b.currency
    LEFT JOIN LATERAL (
        SELECT r.id AS evidence, h.closing_balance AS amount
        FROM finance_bank_statement_intake h
        JOIN finance_bank_reconciliation_record r ON r.organization_id = h.organization_id AND r.intake_id = h.id
        JOIN finance_bank_reconciliation_proposal p ON p.organization_id = r.organization_id AND p.id = r.proposal_id
        JOIN finance_bank_reconciliation_snapshot live ON live.organization_id = h.organization_id AND live.intake_id = h.id
        WHERE h.organization_id = x.org AND h.account_id = b.id AND h.currency = b.currency
            AND h.date_end = x.closing_day AND r.recorded_at <= x.observed_at
            AND live.fully_matched AND live.match_sha256 = p.match_sha256
            AND NOT EXISTS (
                SELECT 1 FROM finance_bank_statement_intake other
                WHERE other.organization_id = x.org AND other.account_id = b.id
                    AND other.date_end = x.closing_day AND other.imported_at <= x.observed_at AND other.id <> h.id
            )
    ) s ON true
    WHERE b.state = 'APPROVED' OR a.id IS NOT NULL
    UNION ALL
    SELECT 'PERIOD_END_CASH_COUNT', b.id, a.id, b.currency, s.evidence, s.amount
    FROM bounds x JOIN finance_cashbox_register b ON b.organization_id = x.org AND b.created_at < x.cutoff
    LEFT JOIN finance_gl_account a ON a.organization_id = x.org AND a.treasury_cashbox_id = b.id
        AND a.account_kind = 'CASH_ASSET' AND a.currency = b.currency
    LEFT JOIN LATERAL (
        SELECT r.id AS evidence, p.counted_amount AS amount
        FROM finance_cash_count_record r
        JOIN finance_cash_count_proposal p ON p.organization_id = r.organization_id AND p.id = r.proposal_id
        WHERE r.organization_id = x.org AND p.cashbox_id = b.id AND p.currency = b.currency
            AND p.counted_on = x.closing_day AND r.recorded_at <= x.observed_at
            AND NOT EXISTS (
                SELECT 1 FROM finance_cash_voucher_record v WHERE v.organization_id = x.org AND v.cashbox_id = b.id
                    AND v.recorded_at >= p.created_at AND v.recorded_at < x.cutoff
            )
        ORDER BY p.created_at DESC, r.id DESC LIMIT 1
    ) s ON true
    ORDER BY kind, instrument
""".trimIndent()
