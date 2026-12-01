package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset

internal val financeObligationBalanceCodes = listOf("PERIOD_END_AP_CONTROL_ACCOUNT", "PERIOD_END_AR_CONTROL_ACCOUNT")

internal class FinancePeriodObligationBalances(private val jdbc: JdbcTemplate) {
    private data class ControlKey(val kind: String, val currency: String)

    fun read(balances: FinanceDeskBalances, at: Instant): List<FinancePeriodReadinessCheck> {
        val subledger = jdbc.query(
            obligationBalancesSql,
            { row, _ -> ControlKey(row.getString(1), row.getString(2).trim()) to row.getBigDecimal(3) },
            balances.organizationId, balances.periodId, at.atOffset(ZoneOffset.UTC),
        ).toMap()
        val controlAccounts = balances.rows.mapNotNull { account ->
            val sign = account.closingDebit.toBigDecimal() - account.closingCredit.toBigDecimal()
            when (account.accountKind) {
                "SUPPLIER_PAYABLE" -> ControlKey("AP", account.currency) to sign.negate()
                "CUSTOMER_RECEIVABLE" -> ControlKey("AR", account.currency) to sign
                else -> null
            }
        }.groupingBy { it.first }.fold(BigDecimal.ZERO) { total, entry -> total + entry.second }
        val keys = subledger.keys + controlAccounts.keys
        return listOf("AP", "AR").zip(financeObligationBalanceCodes).map { (kind, code) ->
            val currencies = keys.filter { it.kind == kind }
            val differences = currencies.count { key ->
                val expected = subledger[key] ?: BigDecimal.ZERO
                val posted = controlAccounts[key] ?: BigDecimal.ZERO
                expected.compareTo(posted) != 0
            }
            when {
                differences > 0 -> FinancePeriodReadinessCheck(code, "BLOCKED", differences.toLong())
                currencies.any { it in subledger && it in controlAccounts } -> FinancePeriodReadinessCheck(code, "PASS", 0)
                else -> FinancePeriodReadinessCheck(code, "NOT_VERIFIED")
            }
        }
    }
}

private val obligationBalancesSql = """
    WITH scope AS (
        SELECT p.organization_id, p.id AS period_id, p.date_start, input.observed_at
        FROM (SELECT CAST(? AS uuid) AS org, CAST(? AS uuid) AS period, CAST(? AS timestamptz) AS observed_at) input
        JOIN finance_gl_period p ON p.organization_id = input.org AND p.id = input.period
    ), periods AS (
        SELECT p.organization_id, p.id, s.observed_at FROM finance_gl_period p JOIN scope s USING (organization_id)
        WHERE p.id = s.period_id OR p.date_end < s.date_start
    ), moves AS (
        SELECT 'AP' AS kind, j.currency, j.gross_amount AS amount
        FROM finance_ap_posted_journal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.fiscal_period_id
        WHERE j.posted_at <= p.observed_at
        UNION ALL
        SELECT 'AP', j.currency, -j.gross_amount
        FROM finance_ap_journal_reversal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.target_period_id
        WHERE j.posted_at <= p.observed_at
        UNION ALL
        SELECT 'AR', j.currency, j.gross_amount
        FROM finance_ar_posted_journal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.fiscal_period_id
        WHERE j.posted_at <= p.observed_at
        UNION ALL
        SELECT o.source_kind, o.currency, o.gross_amount
        FROM finance_gl_opening_obligation o JOIN finance_gl_opening_journal j
            ON j.organization_id = o.organization_id AND j.id = o.opening_journal_id
        JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.period_id
        WHERE j.posted_at <= p.observed_at
        UNION ALL
        SELECT j.source_kind, j.currency, CASE j.source_type WHEN 'BANK_VOID' THEN j.amount ELSE -j.amount END
        FROM finance_settlement_gl_journal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.period_id
        WHERE j.posted_at <= p.observed_at AND j.source_kind IN ('AP','AR')
            AND j.source_type IN ('BANK_ALLOCATION','BANK_VOID','CASH_VOUCHER')
        UNION ALL
        SELECT 'AP',j.currency,CASE WHEN j.correction_of IS NULL THEN j.amount ELSE -j.amount END
        FROM finance_supplier_payment_return_posted j JOIN periods p ON p.organization_id=j.organization_id AND p.id=j.period_id
        WHERE j.posted_at<=p.observed_at
        UNION ALL
        SELECT 'AP',j.currency,-(j.carrying_amount+j.tax_amount)
        FROM finance_supplier_credit_posted j JOIN periods p ON p.organization_id=j.organization_id AND p.id=j.period_id
        WHERE j.posted_at<=p.observed_at
    )
    SELECT kind, currency, sum(amount) FROM moves GROUP BY kind, currency
""".trimIndent()
