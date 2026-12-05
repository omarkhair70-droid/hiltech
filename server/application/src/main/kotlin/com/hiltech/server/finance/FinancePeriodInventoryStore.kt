package com.hiltech.server.finance

import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

internal class FinancePeriodInventoryStore(private val jdbc: JdbcTemplate) {
    private data class Amount(val account: UUID, val currency: String, val value: BigDecimal)

    private data class BasisRow(val movements: Long,val exceptions: Long,val amount: Amount?,val snapshot: String)

    fun check(balances: FinanceDeskBalances, observedAt: Instant): FinancePeriodReadinessCheck =
        evidence(balances,observedAt,includeFingerprint=false).first

    fun evidence(balances: FinanceDeskBalances, observedAt: Instant, includeFingerprint: Boolean = true): Pair<FinancePeriodReadinessCheck,String> {
        val ledger = balances.rows.filter { it.accountKind == "INVENTORY_ASSET" }.associate {
            (it.accountId to it.currency) to (it.closingDebit.toBigDecimal() - it.closingCredit.toBigDecimal())
        }
        val entries = jdbc.query(
            periodInventorySql,
            { row, _ ->
                val account = row.getObject("inventory_account_id", UUID::class.java)
                val amount = account?.let { Amount(it, row.getString("currency").trim(), row.getBigDecimal("amount")) }
                BasisRow(row.getLong("movement_count"),row.getLong("exception_count"),amount,row.getString("snapshot_sha256"))
            },
            balances.organizationId, balances.periodId, observedAt.atOffset(ZoneOffset.UTC), includeFingerprint,
        )
        val (movements,exceptions,_,snapshot) = entries.first()
        if (exceptions > 0) return FinancePeriodReadinessCheck("PERIOD_END_INVENTORY", "REVIEW", exceptions) to snapshot
        val carrying = entries.mapNotNull { it.amount }.associate { (it.account to it.currency) to it.value }
        if (movements == 0L && ledger.isEmpty()) return FinancePeriodReadinessCheck("PERIOD_END_INVENTORY", "NOT_VERIFIED") to snapshot

        val differences = (ledger.keys + carrying.keys).count { key ->
            (ledger[key] ?: BigDecimal.ZERO).compareTo(carrying[key] ?: BigDecimal.ZERO) != 0
        }.toLong()
        return FinancePeriodReadinessCheck(
            "PERIOD_END_INVENTORY", if (differences == 0L) "PASS" else "BLOCKED", differences,
        ) to snapshot
    }
}

// Rebuild remaining layers from their initial amounts and allocations whose physical
// movements belong to the selected cutoff. A root that current evidence can no
// longer verify is an exception even if total debits happen to agree.
private val periodInventorySql = """
    WITH requested AS (
        SELECT CAST(? AS uuid) AS organization_id, CAST(? AS uuid) AS period_id, CAST(? AS timestamptz) AS observed_at, CAST(? AS boolean) AS fingerprint
    ), scope AS (
        SELECT p.organization_id, p.id, p.date_start,
            (p.date_end + 1)::timestamp AT TIME ZONE 'UTC' AS cutoff, r.observed_at, r.fingerprint
        FROM requested r JOIN finance_gl_period p ON p.organization_id = r.organization_id AND p.id = r.period_id
    ), movements AS MATERIALIZED (
        SELECT m.* FROM stock_movement m JOIN scope s USING (organization_id)
        WHERE m.occurred_at < s.cutoff
    ), period_journals AS MATERIALIZED (
        SELECT j.* FROM finance_gl_period_journal_integrity j
        JOIN finance_gl_period p ON p.organization_id = j.organization_id AND p.id = j.period_id
        JOIN scope s ON s.organization_id = j.organization_id
        WHERE (p.id = s.id OR p.date_end < s.date_start) AND j.posted_at <= s.observed_at
    ), roots AS MATERIALIZED (
        SELECT r.* FROM finance_stock_cost_root r
        JOIN movements m ON m.organization_id = r.organization_id AND m.id = r.movement_id
        JOIN period_journals j ON j.organization_id = r.organization_id AND j.journal_id = r.journal_id
            AND j.currency = r.currency AND j.journal_family = CASE m.movement_type
                WHEN 'INITIALIZE_OPENING' THEN 'OPENING' WHEN 'RECEIVE' THEN 'AP' ELSE 'SETTLEMENT' END
    ), flows AS MATERIALIZED (
        SELECT f.* FROM finance_stock_cost_flow_current f
        JOIN movements m ON m.organization_id = f.organization_id AND m.id = f.movement_id
        JOIN movements source ON source.organization_id = f.organization_id AND source.id = f.source_movement_id
        JOIN roots r ON r.organization_id = f.organization_id AND r.movement_id = f.root_movement_id
        JOIN scope s ON s.organization_id = f.organization_id
        WHERE f.recorded_at <= s.observed_at
    ), supplier_credits AS MATERIALIZED (
        SELECT x.* FROM finance_supplier_credit_posted x
        JOIN period_journals j ON j.organization_id=x.organization_id AND j.journal_id=x.id
            AND j.journal_family='SUPPLIER_CREDIT'
        JOIN movements m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
        JOIN roots r ON r.organization_id=x.organization_id AND r.movement_id=x.source_movement_id
    ), supplier_losses AS MATERIALIZED (
        SELECT x.* FROM finance_supplier_dispatch_loss_posted x
        JOIN period_journals j ON j.organization_id=x.organization_id AND j.journal_id=x.id
            AND j.journal_family='SUPPLIER_COMMERCIAL_CLAIM'
        JOIN movements m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
        JOIN roots r ON r.organization_id=x.organization_id AND r.movement_id=x.source_movement_id
        WHERE NOT EXISTS (SELECT 1 FROM finance_supplier_dispatch_loss_correction correction
            JOIN period_journals posted ON posted.organization_id=correction.organization_id AND posted.journal_id=correction.id
                AND posted.journal_family='SUPPLIER_COMMERCIAL_CLAIM'
            WHERE correction.organization_id=x.organization_id AND correction.original_loss_id=x.id)
    ), coverage_exceptions AS (
        SELECT m.id FROM movements m
        JOIN scope s ON s.organization_id = m.organization_id
        LEFT JOIN finance_stock_full_cost_coverage c ON c.organization_id = m.organization_id AND c.movement_id = m.id
        LEFT JOIN roots r ON r.organization_id = m.organization_id AND r.movement_id = m.id
        LEFT JOIN flows f ON f.organization_id = m.organization_id AND f.movement_id = m.id
        WHERE m.recorded_at > s.observed_at OR c.movement_id IS NULL OR NOT CASE c.cost_state
            WHEN 'OPENING_VALUED' THEN r.movement_id IS NOT NULL
            WHEN 'PURCHASE_VALUED' THEN r.movement_id IS NOT NULL
            WHEN 'SURPLUS_COST_POSTED' THEN r.movement_id IS NOT NULL
            WHEN 'COST_FLOW_ALLOCATED' THEN f.id IS NOT NULL
            WHEN 'SUPPLIER_REPLACEMENT_COST_TRANSFERRED' THEN f.id IS NOT NULL
            WHEN 'SUPPLIER_RETURN_CREDIT_POSTED' THEN m.quantity=(
                SELECT coalesce(sum(x.quantity),0) FROM supplier_credits x WHERE x.organization_id=m.organization_id
                  AND x.dispatch_movement_id=m.id
            )
            WHEN 'SUPPLIER_DISPATCH_LOSS_POSTED' THEN m.quantity=(
                SELECT coalesce(sum(x.quantity),0) FROM supplier_losses x WHERE x.organization_id=m.organization_id
                  AND x.dispatch_movement_id=m.id
            )
            WHEN 'SUPPLIER_RETURN_COST_SETTLED' THEN m.quantity=(
                SELECT coalesce(sum(x.quantity),0) FROM (
                    SELECT c.quantity FROM supplier_credits c WHERE c.organization_id=m.organization_id
                      AND c.dispatch_movement_id=m.id
                    UNION ALL
                    SELECT l.quantity FROM supplier_losses l WHERE l.organization_id=m.organization_id
                      AND l.dispatch_movement_id=m.id
                    UNION ALL
                    SELECT f.quantity FROM flows f JOIN finance_supplier_replacement_source s
                      ON s.organization_id=f.organization_id AND s.movement_id=f.movement_id
                    WHERE s.organization_id=m.organization_id AND s.dispatch_movement_id=m.id
                ) x
            )
            WHEN 'CONSUMPTION_COST_ALLOCATED' THEN f.id IS NOT NULL AND EXISTS (
                SELECT 1 FROM finance_stock_project_consumption p JOIN period_journals j
                    ON j.organization_id = p.organization_id AND j.journal_id = p.journal_id
                    AND j.journal_family = 'SETTLEMENT'
                WHERE p.organization_id = m.organization_id AND p.flow_id = f.id AND NOT p.source_changed
            )
            WHEN 'SHORTAGE_COST_POSTED' THEN f.id IS NOT NULL AND EXISTS (
                SELECT 1 FROM period_journals j WHERE j.organization_id = m.organization_id
                    AND j.journal_id = c.adjustment_journal_id AND j.journal_family = 'SETTLEMENT'
            )
            ELSE false END
    ), inputs AS (
        SELECT organization_id, movement_id, stock_item_id, unit_code, quantity, carrying_amount AS amount,
            inventory_account_id, currency FROM roots
        UNION ALL
        SELECT f.organization_id, f.movement_id, f.stock_item_id, m.unit_code, f.quantity, f.amount,
            f.inventory_account_id, f.currency FROM flows f
        JOIN movements m ON m.organization_id = f.organization_id AND m.id = f.movement_id
        WHERE m.movement_type IN ('TRANSFER', 'ISSUE', 'RETURN')
           OR EXISTS(SELECT 1 FROM finance_supplier_replacement_source s
             WHERE s.organization_id=f.organization_id AND s.movement_id=f.movement_id)
    ), spent AS (
        SELECT organization_id, source_movement_id, sum(quantity) AS quantity, sum(amount) AS amount
        FROM (
            SELECT organization_id,source_movement_id,quantity,amount FROM flows
            UNION ALL
            SELECT organization_id,source_movement_id,quantity,carrying_amount FROM supplier_credits
            UNION ALL
            SELECT organization_id,source_movement_id,quantity,amount FROM supplier_losses
        ) used GROUP BY organization_id,source_movement_id
    ), layers AS (
        SELECT i.*, i.quantity - coalesce(u.quantity, 0) AS remaining_quantity,
            i.amount - coalesce(u.amount, 0) AS remaining_amount
        FROM inputs i LEFT JOIN spent u ON u.organization_id = i.organization_id AND u.source_movement_id = i.movement_id
    ), events AS MATERIALIZED (
        SELECT e.* FROM finance_stock_cost_pool_event e
        JOIN movements m ON m.organization_id = e.organization_id AND m.id = e.movement_id
    ), pool_deltas AS (
        SELECT stock_item_id, unit_code, pool_kind, pool_id, employee_id,
            CASE direction WHEN 'IN' THEN quantity ELSE -quantity END AS physical, 0::numeric AS carrying
        FROM events
        UNION ALL
        SELECT e.stock_item_id, e.unit_code, e.pool_kind, e.pool_id, e.employee_id, 0, l.remaining_quantity
        FROM layers l JOIN events e ON e.organization_id = l.organization_id AND e.movement_id = l.movement_id
            AND e.stock_item_id = l.stock_item_id AND e.unit_code = l.unit_code AND e.direction = 'IN'
    ), pool_exceptions AS (
        SELECT 1 FROM pool_deltas GROUP BY stock_item_id, unit_code, pool_kind, pool_id, employee_id
        HAVING sum(physical) < 0 OR sum(physical) <> sum(carrying)
    ), layer_exceptions AS (
        SELECT 1 FROM layers l
        LEFT JOIN finance_gl_account a ON a.organization_id = l.organization_id AND a.id = l.inventory_account_id
            AND a.account_kind = 'INVENTORY_ASSET' AND a.state = 'APPROVED' AND (a.currency IS NULL OR a.currency = l.currency)
        WHERE l.remaining_quantity < 0 OR l.remaining_amount < 0
            OR (l.remaining_quantity = 0) <> (l.remaining_amount = 0) OR a.id IS NULL
            OR (SELECT count(*) FROM events e WHERE e.organization_id = l.organization_id AND e.movement_id = l.movement_id
                AND e.stock_item_id = l.stock_item_id AND e.unit_code = l.unit_code AND e.direction = 'IN') <> 1
    ), carrying_amounts AS (
        SELECT inventory_account_id, currency, sum(remaining_amount) AS amount FROM layers
        GROUP BY inventory_account_id, currency
    )
    SELECT (SELECT count(*) FROM movements) AS movement_count,
        (SELECT count(*) FROM coverage_exceptions) + (SELECT count(*) FROM pool_exceptions)
            + (SELECT count(*) FROM layer_exceptions) AS exception_count,
        a.inventory_account_id, a.currency, a.amount, basis.snapshot_sha256
    FROM scope s LEFT JOIN carrying_amounts a ON true
    CROSS JOIN LATERAL (
        SELECT CASE WHEN s.fingerprint THEN (
            SELECT encode(sha256(convert_to(coalesce(string_agg(f.fact,'|' ORDER BY f.fact),''),'UTF8')),'hex')
            FROM (
            SELECT 'movement:'||to_jsonb(m)::text AS fact FROM movements m
            UNION ALL SELECT 'root:'||to_jsonb(r)::text FROM roots r
            UNION ALL SELECT 'flow:'||to_jsonb(f)::text FROM flows f
            UNION ALL SELECT 'credit:'||to_jsonb(c)::text FROM supplier_credits c
            UNION ALL SELECT 'loss:'||to_jsonb(l)::text FROM supplier_losses l
            UNION ALL SELECT 'layer:'||to_jsonb(l)::text FROM layers l
            UNION ALL SELECT 'pool:'||to_jsonb(e)::text FROM events e
            ) f
        ) ELSE '' END AS snapshot_sha256
    ) basis
""".trimIndent()
