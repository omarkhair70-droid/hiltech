-- V0162: current recorded carrying valuation, not a historical period-end snapshot.
-- Physical balances and remaining carrying layers are compared at every pool.
-- Unresolved movements block the whole item's value; no guessed allocation policy.
CREATE VIEW finance_stock_valuation_physical_pool AS
 SELECT i.organization_id,b.stock_item_id,'LOCATION'::text AS pool_kind,b.storage_location_id AS pool_id,
   NULL::uuid AS employee_id,b.on_hand_qty AS quantity
 FROM stock_ledger_on_hand b JOIN stock_item i ON i.id=b.stock_item_id
 UNION ALL
 SELECT organization_id,stock_item_id,'CUSTODY',requirement_id,employee_id,sum(outstanding_qty)
 FROM stock_issued_ledger GROUP BY organization_id,stock_item_id,requirement_id,employee_id;

CREATE VIEW finance_stock_valuation_layer_pool AS
 SELECT l.organization_id,l.stock_item_id,e.pool_kind,e.pool_id,e.employee_id,l.movement_id,l.currency,l.inventory_account_id,
   l.remaining_quantity,l.remaining_amount
 FROM finance_stock_cost_input_layer l
 JOIN finance_stock_cost_pool_event e ON e.organization_id=l.organization_id AND e.movement_id=l.movement_id
    AND e.stock_item_id=l.stock_item_id AND e.unit_code=l.unit_code AND e.direction='IN';

CREATE VIEW finance_stock_valuation_pool_check AS
 WITH physical AS (
   SELECT organization_id,stock_item_id,pool_kind,pool_id,employee_id,sum(quantity) AS quantity
   FROM finance_stock_valuation_physical_pool GROUP BY organization_id,stock_item_id,pool_kind,pool_id,employee_id
 ), valued AS (
   SELECT organization_id,stock_item_id,pool_kind,pool_id,employee_id,sum(remaining_quantity) AS quantity
   FROM finance_stock_valuation_layer_pool GROUP BY organization_id,stock_item_id,pool_kind,pool_id,employee_id
 )
 SELECT p.organization_id,p.stock_item_id,p.pool_kind,p.pool_id,p.employee_id,p.quantity AS physical_quantity,
   coalesce(v.quantity,0) AS carrying_quantity,
   p.quantity<0 OR p.quantity<>coalesce(v.quantity,0) AS mismatch
 FROM physical p LEFT JOIN valued v ON v.organization_id=p.organization_id AND v.stock_item_id=p.stock_item_id
    AND v.pool_kind=p.pool_kind AND v.pool_id=p.pool_id AND v.employee_id IS NOT DISTINCT FROM p.employee_id
 UNION ALL
 SELECT v.organization_id,v.stock_item_id,v.pool_kind,v.pool_id,v.employee_id,0::numeric,v.quantity,v.quantity<>0
 FROM valued v WHERE NOT EXISTS(SELECT 1 FROM physical p WHERE p.organization_id=v.organization_id
    AND p.stock_item_id=v.stock_item_id AND p.pool_kind=v.pool_kind AND p.pool_id=v.pool_id
    AND p.employee_id IS NOT DISTINCT FROM v.employee_id);

CREATE VIEW finance_stock_current_valuation_item AS
 WITH movement_health AS (
  SELECT c.organization_id,c.stock_item_id,count(*) AS movement_count,
   count(*) FILTER(WHERE c.cost_state NOT IN('OPENING_VALUED','PURCHASE_VALUED','COST_FLOW_ALLOCATED',
       'CONSUMPTION_COST_ALLOCATED','SHORTAGE_COST_ALLOCATED','SHORTAGE_COST_POSTED','SURPLUS_COST_POSTED')
       OR c.carrying_amount IS NULL OR c.inventory_account_id IS NULL OR c.currency IS NULL) AS unresolved_count,
   count(*) FILTER(WHERE (c.cost_state='CONSUMPTION_COST_ALLOCATED' AND NOT EXISTS(
      SELECT 1 FROM finance_stock_project_consumption j WHERE j.organization_id=c.organization_id
          AND j.flow_id=c.flow_id AND NOT j.source_changed))
     OR c.cost_state='SHORTAGE_COST_ALLOCATED') AS unposted_count
  FROM finance_stock_full_cost_coverage c GROUP BY c.organization_id,c.stock_item_id
 ), pool_health AS (
  SELECT organization_id,stock_item_id,
    coalesce(sum(physical_quantity) FILTER(WHERE pool_kind='LOCATION'),0) AS warehouse_quantity,
    coalesce(sum(physical_quantity) FILTER(WHERE pool_kind='CUSTODY'),0) AS custody_quantity,
    count(*) FILTER(WHERE mismatch) AS mismatch_count
  FROM finance_stock_valuation_pool_check GROUP BY organization_id,stock_item_id
 ), layer_health AS (
  SELECT l.organization_id,l.stock_item_id,count(*) FILTER(WHERE l.remaining_quantity<0 OR l.remaining_amount<0
    OR (l.remaining_quantity=0)<>(l.remaining_amount=0) OR a.id IS NULL
    OR (SELECT count(*) FROM finance_stock_valuation_layer_pool p
        WHERE p.organization_id=l.organization_id AND p.movement_id=l.movement_id)<>1) AS invalid_layer_count
  FROM finance_stock_cost_input_layer l
  LEFT JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.inventory_account_id
    AND a.account_kind='INVENTORY_ASSET' AND a.state='APPROVED' AND (a.currency IS NULL OR a.currency=l.currency)
  GROUP BY l.organization_id,l.stock_item_id
 )
 SELECT i.organization_id,i.id AS stock_item_id,i.item_code,i.name AS item_name,i.unit_of_measure_code AS unit_code,
    coalesce(p.warehouse_quantity,0) AS warehouse_quantity,coalesce(p.custody_quantity,0) AS custody_quantity,
    coalesce(m.movement_count,0) AS movement_count,coalesce(m.unresolved_count,0) AS unresolved_count,
    coalesce(m.unposted_count,0) AS unposted_count,coalesce(p.mismatch_count,0) AS mismatch_count,
    coalesce(l.invalid_layer_count,0) AS invalid_layer_count,
    CASE WHEN coalesce(m.unresolved_count,0)>0 OR coalesce(m.movement_count,0)=0 THEN 'UNRESOLVED_MOVEMENTS'
         WHEN coalesce(p.mismatch_count,0)>0 OR coalesce(l.invalid_layer_count,0)>0 THEN 'LAYER_MISMATCH'
         ELSE 'VALUED' END AS valuation_state
 FROM stock_item i LEFT JOIN movement_health m ON m.organization_id=i.organization_id AND m.stock_item_id=i.id
 LEFT JOIN pool_health p ON p.organization_id=i.organization_id AND p.stock_item_id=i.id
 LEFT JOIN layer_health l ON l.organization_id=i.organization_id AND l.stock_item_id=i.id
 WHERE m.stock_item_id IS NOT NULL OR p.stock_item_id IS NOT NULL OR l.stock_item_id IS NOT NULL;

-- Retain distinct account/currency amounts even with multiple known layers.
-- Do not infer a price or combine currencies; unknown items never become zero-valued.
CREATE VIEW finance_stock_current_valuation_amount AS
 SELECT p.organization_id,p.stock_item_id,p.inventory_account_id,p.currency,
   sum(p.remaining_amount) AS carrying_amount
 FROM finance_stock_valuation_layer_pool p JOIN finance_stock_current_valuation_item i
   ON i.organization_id=p.organization_id AND i.stock_item_id=p.stock_item_id AND i.valuation_state='VALUED'
 GROUP BY p.organization_id,p.stock_item_id,p.inventory_account_id,p.currency;

-- Same posted journal families used by Accounting Desk, including reversals and opening.
-- Inventory accounts only: this never exposes payroll details or other GL accounts.
CREATE VIEW finance_stock_current_gl_balance AS
 WITH inventory_lines AS (
  SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_ap_posted_journal j
   JOIN finance_ap_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_ar_posted_journal j
   JOIN finance_ar_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_ap_journal_reversal j
   JOIN finance_ap_journal_reversal_line l ON l.organization_id=j.organization_id AND l.reversal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_settlement_gl_journal j
   JOIN finance_settlement_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_gl_opening_journal j
   JOIN finance_gl_opening_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_payroll_gl_journal j
   JOIN finance_payroll_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 )
 SELECT l.organization_id,l.gl_account_id AS inventory_account_id,l.currency,
    sum(CASE WHEN l.side='DEBIT' THEN l.amount ELSE -l.amount END) AS ledger_amount
 FROM inventory_lines l JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
   AND a.account_kind='INVENTORY_ASSET'
 GROUP BY l.organization_id,l.gl_account_id,l.currency;

CREATE VIEW finance_stock_current_reconciliation AS
 WITH known AS (
  SELECT organization_id,inventory_account_id,currency,sum(carrying_amount) AS carrying_amount
  FROM finance_stock_current_valuation_amount GROUP BY organization_id,inventory_account_id,currency
 ), combined AS (
  SELECT coalesce(k.organization_id,g.organization_id) AS organization_id,
    coalesce(k.inventory_account_id,g.inventory_account_id) AS inventory_account_id,coalesce(k.currency,g.currency) AS currency,
    coalesce(k.carrying_amount,0) AS known_carrying_amount,coalesce(g.ledger_amount,0) AS ledger_amount
  FROM known k FULL OUTER JOIN finance_stock_current_gl_balance g USING(organization_id,inventory_account_id,currency)
 )
 SELECT c.*,a.account_code,a.account_name,c.ledger_amount-c.known_carrying_amount AS difference_to_known
 FROM combined c JOIN finance_gl_account a ON a.organization_id=c.organization_id AND a.id=c.inventory_account_id;
