package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

internal val financeObligationBalanceCodes = listOf("PERIOD_END_AP_CONTROL_ACCOUNT", "PERIOD_END_AR_CONTROL_ACCOUNT")

internal data class FinancePeriodObligationResult(
    val checks: List<FinancePeriodReadinessCheck>,
    val differences: List<FinancePeriodControlDifference>,
)

internal class FinancePeriodObligationBalances(private val jdbc: JdbcTemplate) {
    private data class ControlKey(val kind: String, val currency: String, val accountId: UUID?)
    private data class ControlBalance(val code: String?, val amount: BigDecimal)

    fun read(balances: FinanceDeskBalances, at: Instant): FinancePeriodObligationResult {
        val subledger = jdbc.query(
            obligationBalancesSql,
            { row, _ ->
                ControlKey(row.getString(1), row.getString(2).trim(), row.getObject(3, UUID::class.java)) to
                    ControlBalance(row.getString(4), row.getBigDecimal(5))
            },
            balances.organizationId, balances.periodId, at.atOffset(ZoneOffset.UTC),
        ).toMap()
        val controlAccounts = balances.rows.mapNotNull { account ->
            val sign = account.closingDebit.toBigDecimal() - account.closingCredit.toBigDecimal()
            when (account.accountKind) {
                "SUPPLIER_PAYABLE" -> ControlKey("AP", account.currency, account.accountId) to
                    ControlBalance(account.accountCode, sign.negate())
                "CUSTOMER_RECEIVABLE" -> ControlKey("AR", account.currency, account.accountId) to
                    ControlBalance(account.accountCode, sign)
                else -> null
            }
        }.toMap()
        val keys = subledger.keys + controlAccounts.keys
        val details = mutableListOf<FinancePeriodControlDifference>()
        val checks = listOf("AP", "AR").zip(financeObligationBalanceCodes).map { (kind, code) ->
            val accounts = keys.filter { it.kind == kind }
            val differences = accounts.mapNotNull { key ->
                val expected = subledger[key]?.amount ?: BigDecimal.ZERO
                val posted = controlAccounts[key]?.amount ?: BigDecimal.ZERO
                val accountCode = subledger[key]?.code ?: controlAccounts[key]?.code
                val delta = posted - expected
                when {
                    accountCode == null ->
                        FinancePeriodControlDifference(code, key.currency, null, expected.toPlainString(), null, null)
                    delta.signum() != 0 ->
                        FinancePeriodControlDifference(code, key.currency, accountCode,
                            expected.toPlainString(), posted.toPlainString(), delta.toPlainString())
                    else -> null
                }
            }
            details += differences.sortedWith(compareBy({ it.currency }, { it.accountCode })).take(25)
            when {
                differences.isNotEmpty() -> FinancePeriodReadinessCheck(code, "BLOCKED", differences.size.toLong())
                accounts.any { it in subledger && it in controlAccounts } -> FinancePeriodReadinessCheck(code, "PASS", 0)
                else -> FinancePeriodReadinessCheck(code, "NOT_VERIFIED")
            }
        }
        return FinancePeriodObligationResult(checks, details)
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
    ), recognized AS (
        SELECT 'AP' AS kind, j.id AS source_id, j.currency, control.account_id, j.gross_amount AS amount
        FROM finance_ap_posted_journal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.fiscal_period_id
        LEFT JOIN LATERAL (
            SELECT (array_agg(l.gl_account_id))[1] AS account_id
            FROM finance_ap_posting_proposal_line l
            JOIN finance_gl_account a ON a.organization_id = j.organization_id AND a.id = l.gl_account_id
            WHERE l.proposal_id = j.proposal_id AND l.side = 'CREDIT' AND l.amount = j.gross_amount
                AND a.account_kind = 'SUPPLIER_PAYABLE'
            HAVING count(*) = 1
        ) control ON true
        WHERE j.posted_at <= p.observed_at
        UNION ALL
        SELECT 'AP',j.id,j.currency,j.payable_account_id,j.gross
        FROM finance_service_payable_posted j JOIN periods p ON p.organization_id=j.organization_id AND p.id=j.period_id
        WHERE j.original_id IS NULL AND j.posted_at<=p.observed_at
        UNION ALL
        SELECT 'AR', j.id, j.currency, control.account_id, j.gross_amount
        FROM finance_ar_posted_journal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.fiscal_period_id
        LEFT JOIN LATERAL (
            SELECT (array_agg(l.gl_account_id))[1] AS account_id
            FROM finance_ar_posting_proposal_line l
            JOIN finance_gl_account a ON a.organization_id = j.organization_id AND a.id = l.gl_account_id
            WHERE l.proposal_id = j.proposal_id AND l.side = 'DEBIT' AND l.amount = j.gross_amount
                AND a.account_kind = 'CUSTOMER_RECEIVABLE'
            HAVING count(*) = 1
        ) control ON true
        WHERE j.posted_at <= p.observed_at
        UNION ALL
        SELECT o.source_kind, o.id, o.currency, o.control_account_id, o.gross_amount
        FROM finance_gl_opening_obligation o
        JOIN periods p ON p.organization_id = o.organization_id AND p.id = o.fiscal_period_id
        WHERE o.posted_at <= p.observed_at
    ), adjustments AS (
        SELECT 'AP' AS kind, j.original_journal_id AS source_id, j.currency, -j.gross_amount AS amount
        FROM finance_ap_journal_reversal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.target_period_id
        WHERE j.posted_at <= p.observed_at
        UNION ALL
        SELECT 'AP',j.original_id,j.currency,-j.gross
        FROM finance_service_payable_posted j JOIN periods p ON p.organization_id=j.organization_id AND p.id=j.period_id
        WHERE j.original_id IS NOT NULL AND j.posted_at<=p.observed_at
        UNION ALL
        SELECT j.source_kind, j.source_journal_id, j.currency,
            CASE j.source_type WHEN 'BANK_VOID' THEN j.amount ELSE -j.amount END
        FROM finance_settlement_gl_journal j JOIN periods p ON p.organization_id = j.organization_id AND p.id = j.period_id
        WHERE j.posted_at <= p.observed_at AND j.source_kind IN ('AP','AR')
            AND j.source_type IN ('BANK_ALLOCATION','BANK_VOID','CASH_VOUCHER')
        UNION ALL
        SELECT 'AP',j.payable_journal_id,j.currency,CASE WHEN j.correction_of IS NULL THEN j.amount ELSE -j.amount END
        FROM finance_supplier_payment_return_posted j JOIN periods p ON p.organization_id=j.organization_id AND p.id=j.period_id
        WHERE j.posted_at<=p.observed_at
        UNION ALL
        SELECT 'AP',j.payable_journal_id,j.currency,-(j.carrying_amount+j.tax_amount)
        FROM finance_supplier_credit_posted j JOIN periods p ON p.organization_id=j.organization_id AND p.id=j.period_id
        WHERE j.posted_at<=p.observed_at
        UNION ALL
        SELECT 'AP',j.payable_journal_id,j.currency,j.carrying_amount+j.tax_amount
        FROM finance_supplier_credit_adjustment_journal j JOIN periods p ON p.organization_id=j.organization_id AND p.id=j.period_id
        WHERE j.action='REVERSE' AND j.posted_at<=p.observed_at
    ), moves AS (
        SELECT kind, currency, account_id, amount FROM recognized
        UNION ALL
        SELECT a.kind, a.currency, r.account_id, a.amount FROM adjustments a
        LEFT JOIN recognized r USING (kind, source_id, currency)
    )
    SELECT m.kind, m.currency, m.account_id, account.account_code, sum(m.amount)
    FROM moves m CROSS JOIN scope s
    LEFT JOIN finance_gl_account account ON account.organization_id = s.organization_id AND account.id = m.account_id
    GROUP BY m.kind, m.currency, m.account_id, account.account_code
""".trimIndent()
