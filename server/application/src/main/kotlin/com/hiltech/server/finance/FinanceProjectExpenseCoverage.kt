package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

data class FinanceProjectExpenseCoverageRow(
    val accountId: UUID,
    val accountCode: String,
    val accountName: String,
    val currency: String,
    val postedDebit: String,
    val postedCredit: String,
    val directCost: String,
    val distributedCost: String,
    val unassignedDebit: String,
    val unassignedCredit: String,
    val linesNeedingAttribution: Long,
    val attributionExceptions: Long,
)

data class FinanceProjectExpenseCoverage(
    val organizationId: UUID,
    val periodId: UUID,
    val offset: Int,
    val hasMore: Boolean,
    val rows: List<FinanceProjectExpenseCoverageRow>,
)

private const val EXPENSE_COVERAGE_PAGE_SIZE = 25

/** Company expense movement from the accounting desk's exact posted query.
 * Contradictory or stale attribution leaves the whole line unresolved. Keeping
 * residual debits and credits separate exposes gaps even when they net to zero.
 */
internal fun readFinanceProjectExpenseCoverage(
    jdbc: JdbcTemplate,
    postedLinesQuery: String,
    org: UUID,
    period: UUID,
    offset: Int,
): FinanceProjectExpenseCoverage? {
    if (jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM finance_gl_period WHERE organization_id=? AND id=?)",
            Boolean::class.java, org, period,
        ) != true
    ) return null

    val rows = jdbc.query("""
        $postedLinesQuery,
        expense_lines AS (
            SELECT l.*, a.account_code, a.account_name,
                CASE l.side WHEN 'DEBIT' THEN l.amount ELSE -l.amount END AS signed_amount,
                CASE l.kind WHEN 'AP' THEN 'AP_PAYABLE' WHEN 'AP_REVERSAL' THEN 'AP_REVERSAL'
                    WHEN 'STOCK_CONSUMPTION' THEN 'STOCK_CONSUMPTION'
                    WHEN 'EXPENSE_REIMBURSEMENT' THEN 'EMPLOYEE_PERSONAL_EXPENSE_REIMBURSEMENT' END AS direct_family,
                CASE WHEN l.kind IN ('AP','AP_REVERSAL','SERVICE_AP','SERVICE_AP_REVERSAL') THEN l.kind
                    WHEN l.kind IN ('PAYROLL_ACCRUAL','PAYROLL_PAYMENT','PAYROLL_RETURN','PAYROLL_VOID') THEN 'PAYROLL'
                    WHEN l.kind IN ('FIXED_ASSET_DEPRECIATION','FIXED_ASSET_DEPRECIATION_REVERSAL','FIXED_ASSET_DERECOGNITION') THEN 'FIXED_ASSET'
                    WHEN l.kind IN ('BANK_ALLOCATION','CASH_VOUCHER','BANK_VOID','FINANCING_RECEIPT','FINANCING_REPAYMENT',
                        'STOCK_CONSUMPTION','STOCKTAKE_ADJUSTMENT','EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE',
                        'EXPENSE_REIMBURSEMENT','PAYROLL_RECOVERY','PAYROLL_OPENING_PAYMENT') THEN 'SETTLEMENT' END AS allocation_family
            FROM posted_lines l CROSS JOIN scope s
            JOIN finance_gl_account a ON a.organization_id=s.org AND a.id=l.gl_account_id
            WHERE l.current_period AND a.account_kind IN ('EXPENSE','PAYROLL_EXPENSE')
        ), attributed AS (
            SELECT l.*, direct.amount AS direct_amount, dist.amount AS distributed_amount,
                direct.matches>1 OR direct.needs_review OR
                    (direct.matches=1 AND (direct.amount<>l.signed_amount OR dist.matches>0)) OR
                    (dist.matches>0 AND (dist.amount=0 OR sign(dist.amount)<>sign(l.signed_amount) OR abs(dist.amount)>l.amount)) AS attribution_exception
            FROM expense_lines l CROSS JOIN scope s
            LEFT JOIN LATERAL (
                SELECT count(*) AS matches, coalesce(sum(d.direct_cost),0) AS amount, coalesce(bool_or(d.needs_review),false) AS needs_review
                FROM finance_project_posted_contribution_line d
                WHERE (d.organization_id,d.period_id,d.journal_kind,d.journal_id,d.line_number,d.account_id,d.currency)=
                    (s.org,s.period,l.direct_family,l.journal_id,l.line_number,l.gl_account_id,l.currency)
            ) direct ON true
            LEFT JOIN LATERAL (
                SELECT count(*) AS matches, coalesce(sum(d.allocated_cost),0) AS amount
                FROM finance_project_distributed_cost_line d
                WHERE (d.organization_id,d.period_id,d.source_family,d.journal_id,d.line_number,d.account_id,d.currency)=
                    (s.org,s.period,l.allocation_family,l.journal_id,l.line_number,l.gl_account_id,l.currency)
            ) dist ON true
        ), classified AS (
            SELECT *, CASE WHEN attribution_exception THEN 0 ELSE direct_amount END AS direct_cost,
                CASE WHEN attribution_exception THEN 0 ELSE distributed_amount END AS distributed_cost
            FROM attributed
        ), residuals AS (
            SELECT *, signed_amount-direct_cost-distributed_cost AS unassigned FROM classified
        )
        SELECT gl_account_id, account_code, account_name, currency,
            coalesce(sum(amount) FILTER (WHERE side='DEBIT'),0) AS posted_debit,
            coalesce(sum(amount) FILTER (WHERE side='CREDIT'),0) AS posted_credit,
            sum(direct_cost) AS direct_cost, sum(distributed_cost) AS distributed_cost,
            sum(greatest(unassigned,0)) AS unassigned_debit, sum(greatest(-unassigned,0)) AS unassigned_credit,
            count(*) FILTER (WHERE unassigned<>0 OR attribution_exception) AS needing_attribution,
            count(*) FILTER (WHERE attribution_exception) AS attribution_exceptions
        FROM residuals
        GROUP BY gl_account_id, account_code, account_name, currency
        ORDER BY currency, account_code, gl_account_id
        LIMIT ? OFFSET ?
    """.trimIndent(), { row, _ ->
        FinanceProjectExpenseCoverageRow(
            row.getObject("gl_account_id", UUID::class.java), row.getString("account_code"),
            row.getString("account_name"), row.getString("currency").trim(),
            row.getBigDecimal("posted_debit").toPlainString(), row.getBigDecimal("posted_credit").toPlainString(),
            row.getBigDecimal("direct_cost").toPlainString(), row.getBigDecimal("distributed_cost").toPlainString(),
            row.getBigDecimal("unassigned_debit").toPlainString(), row.getBigDecimal("unassigned_credit").toPlainString(),
            row.getLong("needing_attribution"), row.getLong("attribution_exceptions"),
        )
    }, org, period, EXPENSE_COVERAGE_PAGE_SIZE + 1, offset)
    return FinanceProjectExpenseCoverage(org, period, offset, rows.size > EXPENSE_COVERAGE_PAGE_SIZE, rows.take(EXPENSE_COVERAGE_PAGE_SIZE))
}
