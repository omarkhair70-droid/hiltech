-- V0155: source-bound stock acquisition cost coverage. The AP journal is
-- already the accounting event; this view never posts another receipt/journal.
-- Only a single fully matched, unreversed stock invoice whose approved AP
-- debits consist of one inventory account and optional recoverable tax is
-- eligible. Multi-delivery allocations use exact quantities of the same
-- stock item/unit/price, with cumulative rounding preserving the posted debit.
-- No cost-flow assumption (FIFO/average) or inventory closing value is made.

CREATE FUNCTION finance_stock_acquisition_share(total numeric,prior_qty numeric,through_qty numeric,total_qty numeric)
RETURNS numeric LANGUAGE sql IMMUTABLE STRICT AS $$
 SELECT CASE WHEN total>0 AND total_qty>0 AND prior_qty>=0 AND through_qty>prior_qty AND through_qty<=total_qty
  THEN round(total*through_qty/total_qty,6)-round(total*prior_qty/total_qty,6) END;
$$;

CREATE VIEW finance_stock_ap_acquisition_basis AS
WITH journal_basis AS (
 SELECT j.organization_id,j.id AS journal_id,j.posted_at,j.currency,
        p.id AS purchase_order_id,p.stock_item_id,p.unit_code,
        i.id AS invoice_id,i.invoice_number,i.quantity AS invoice_quantity,
        gl.inventory_account_id,gl.inventory_amount
 FROM finance_ap_posted_journal j
 JOIN finance_payable_candidate c ON c.organization_id=j.organization_id AND c.id=j.payable_candidate_id
 JOIN procurement_supplier_invoice_intake i ON i.organization_id=c.organization_id AND i.id=c.supplier_invoice_id
   AND i.purchase_order_id=c.purchase_order_id AND i.supplier_organization_id=c.supplier_organization_id
 JOIN procurement_purchase_order p ON p.organization_id=i.organization_id AND p.id=i.purchase_order_id
   AND p.supplier_organization_id=i.supplier_organization_id
 JOIN procurement_supplier_invoice_finance_handoff h ON h.organization_id=c.organization_id AND h.id=c.finance_handoff_id
   AND h.invoice_id=i.id AND h.matched_event_id=c.matched_event_id
 JOIN procurement_supplier_invoice_match_event me ON me.organization_id=c.organization_id AND me.id=c.matched_event_id
   AND me.invoice_id=i.id AND me.purchase_order_id=p.id
 JOIN LATERAL (
   SELECT (array_agg(l.gl_account_id ORDER BY l.id) FILTER(WHERE l.side='DEBIT' AND a.account_kind='INVENTORY_ASSET'))[1] AS inventory_account_id,
     sum(l.amount) FILTER(WHERE l.side='DEBIT' AND a.account_kind='INVENTORY_ASSET') AS inventory_amount,
     count(*) FILTER(WHERE l.side='DEBIT' AND a.account_kind='INVENTORY_ASSET') AS inventory_count,
     count(*) FILTER(WHERE l.side='DEBIT' AND a.account_kind NOT IN('INVENTORY_ASSET','TAX_RECOVERABLE')) AS other_debit_count
   FROM finance_ap_posted_journal_line l JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
   WHERE l.organization_id=j.organization_id AND l.journal_id=j.id
 ) gl ON gl.inventory_count=1 AND gl.other_debit_count=0 AND gl.inventory_amount>0
 WHERE j.currency=i.currency AND j.gross_amount=i.total_amount
   AND j.invoice_source_sha256=c.source_sha256 AND c.source_sha256=me.source_sha256 AND c.match_revision=me.revision
   AND me.result_code='MATCHED' AND me.received_quantity=i.quantity AND me.invoiced_quantity=i.quantity
   AND NOT EXISTS(SELECT 1 FROM procurement_supplier_invoice_match_event later
      WHERE later.organization_id=me.organization_id AND later.invoice_id=me.invoice_id AND later.revision>me.revision)
   AND NOT EXISTS(SELECT 1 FROM procurement_supplier_invoice_intake other
      WHERE other.organization_id=i.organization_id AND other.purchase_order_id=p.id AND other.id<>i.id)
   AND NOT EXISTS(SELECT 1 FROM finance_ap_journal_reversal rev WHERE rev.organization_id=j.organization_id AND rev.original_journal_id=j.id)
), exact_receipts AS (
 SELECT b.*,m.id AS movement_id,m.quantity,m.recorded_at,m.occurred_at,
   sum(m.quantity) OVER(PARTITION BY b.organization_id,b.journal_id ORDER BY m.occurred_at,m.id
      ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS through_quantity,
   sum(m.quantity) OVER(PARTITION BY b.organization_id,b.journal_id) AS all_quantity
 FROM journal_basis b
 JOIN procurement_po_receiving_link link ON link.organization_id=b.organization_id AND link.purchase_order_id=b.purchase_order_id
 JOIN receiving_record rr ON rr.organization_id=link.organization_id AND rr.id=link.receiving_record_id
 JOIN receiving_line rl ON rl.organization_id=rr.organization_id AND rl.receiving_record_id=rr.id
 JOIN stock_movement m ON m.organization_id=rl.organization_id AND m.receiving_line_id=rl.id AND m.movement_type='RECEIVE'
   AND m.stock_item_id=b.stock_item_id AND m.stock_item_id=rl.expected_stock_item_id AND m.quantity=rl.received_quantity
   AND m.unit_code=b.unit_code AND m.unit_code=rl.unit_code AND m.to_storage_location_id=rr.destination_storage_location_id
 WHERE rr.source_type='PO' AND rr.state IN('RECEIVED','RECEIVED_WITH_DISCREPANCY')
   AND rl.condition_received IN('GOOD','FAIR') AND m.recorded_at<=b.posted_at AND rr.received_at<=b.posted_at
   AND NOT EXISTS (
      SELECT 1 FROM procurement_po_receiving_link sibling
      JOIN receiving_record sr ON sr.organization_id=sibling.organization_id AND sr.id=sibling.receiving_record_id
      WHERE sibling.organization_id=b.organization_id AND sibling.purchase_order_id=b.purchase_order_id
        AND (sr.state NOT IN('RECEIVED','RECEIVED_WITH_DISCREPANCY') OR sr.received_at>b.posted_at
          OR EXISTS(SELECT 1 FROM receiving_discrepancy d WHERE d.organization_id=sr.organization_id AND d.receiving_record_id=sr.id)
          OR NOT EXISTS(SELECT 1 FROM evidence e WHERE e.organization_id=sr.organization_id AND e.target_id=sr.id
              AND e.target_type='PO_RECEIVING_DELIVERY_NOTE' AND e.evidence_requirement_key='PO_DELIVERY_NOTE_BINARY'
              AND e.evidence_type_code='PO_DELIVERY_NOTE' AND e.storage_state='READY'
              AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY')
          OR EXISTS(SELECT 1 FROM receiving_line sl WHERE sl.organization_id=sr.organization_id AND sl.receiving_record_id=sr.id
             AND (sl.received_quantity IS NULL OR sl.condition_received IS NULL OR sl.condition_received NOT IN('GOOD','FAIR')
               OR sl.expected_stock_item_id IS DISTINCT FROM b.stock_item_id OR sl.unit_code IS DISTINCT FROM b.unit_code
               OR NOT EXISTS(SELECT 1 FROM stock_movement sm WHERE sm.organization_id=sl.organization_id AND sm.receiving_line_id=sl.id
                    AND sm.movement_type='RECEIVE' AND sm.stock_item_id=b.stock_item_id AND sm.quantity=sl.received_quantity
                    AND sm.unit_code=b.unit_code AND sm.recorded_at<=b.posted_at)))))
   )
   AND NOT EXISTS(SELECT 1 FROM finance_gl_opening_journal o WHERE o.organization_id=b.organization_id
      AND o.currency=b.currency AND (m.occurred_at AT TIME ZONE 'UTC')::date<o.opening_date)
), allocated AS (
 SELECT x.*,finance_stock_acquisition_share(inventory_amount,through_quantity-quantity,through_quantity,all_quantity) AS carrying_amount
 FROM exact_receipts x WHERE all_quantity=invoice_quantity
), verified AS (
 SELECT organization_id,journal_id FROM allocated GROUP BY organization_id,journal_id
 HAVING count(*)=count(carrying_amount) AND min(carrying_amount)>0
   AND sum(carrying_amount)=max(inventory_amount) AND sum(quantity)=max(invoice_quantity)
)
SELECT a.organization_id,a.movement_id,a.stock_item_id,a.unit_code,a.quantity,a.currency,
 a.carrying_amount,a.inventory_account_id,a.journal_id,a.invoice_id,a.invoice_number,a.purchase_order_id,a.posted_at
FROM allocated a JOIN verified v ON v.organization_id=a.organization_id AND v.journal_id=a.journal_id;

-- Current coverage of canonical physical movements. Null cost is unresolved,
-- never zero. Acquisitions are carrying inputs, not closing on-hand values.
CREATE VIEW finance_stock_movement_cost_coverage AS
 SELECT m.organization_id,m.id AS movement_id,m.stock_item_id,i.item_code,i.name AS item_name,
   m.movement_type,m.quantity,m.unit_code,m.occurred_at,m.recorded_at,m.project_id,m.site_id,m.work_order_id,
   src.code AS from_location_code,dst.code AS to_location_code,link.purchase_order_id,
   CASE
     WHEN m.movement_type='INITIALIZE_OPENING' AND o.movement_id IS NOT NULL THEN 'OPENING_VALUED'
     WHEN m.movement_type='RECEIVE' AND a.movement_id IS NOT NULL THEN 'PURCHASE_VALUED'
     WHEN m.movement_type='INITIALIZE_OPENING' THEN 'OPENING_COST_REQUIRED'
     WHEN m.movement_type='RECEIVE' AND link.purchase_order_id IS NOT NULL THEN 'PURCHASE_COST_REQUIRED'
     WHEN m.movement_type='RECEIVE' THEN 'OTHER_RECEIPT_COST_REQUIRED'
     WHEN m.movement_type IN('TRANSFER','ISSUE','RETURN') THEN 'CARRYING_ALLOCATION_REQUIRED'
     WHEN m.movement_type='CONSUME' THEN 'CONSUMPTION_COST_REQUIRED'
     WHEN m.movement_type='ADJUSTMENT' THEN 'ADJUSTMENT_COST_REQUIRED'
     ELSE 'UNSUPPORTED_MOVEMENT'
   END AS cost_state,
   coalesce(o.currency,a.currency) AS currency,
   coalesce(o.carrying_amount,a.carrying_amount) AS carrying_amount,
   coalesce(o.inventory_account_id,a.inventory_account_id) AS inventory_account_id,
   coalesce(o.opening_journal_id,a.journal_id) AS journal_id,
   CASE WHEN o.movement_id IS NOT NULL THEN o.valuation_reference ELSE a.invoice_number END AS source_reference
 FROM stock_movement m
 JOIN stock_item i ON i.organization_id=m.organization_id AND i.id=m.stock_item_id
 LEFT JOIN storage_location src ON src.organization_id=m.organization_id AND src.id=m.from_storage_location_id
 LEFT JOIN storage_location dst ON dst.organization_id=m.organization_id AND dst.id=m.to_storage_location_id
 LEFT JOIN receiving_line rl ON rl.organization_id=m.organization_id AND rl.id=m.receiving_line_id
 LEFT JOIN procurement_po_receiving_link link ON link.organization_id=rl.organization_id AND link.receiving_record_id=rl.receiving_record_id
 LEFT JOIN finance_gl_opening_stock_value o ON o.organization_id=m.organization_id AND o.movement_id=m.id
    AND m.movement_type='INITIALIZE_OPENING' AND o.quantity=m.quantity AND o.unit_code=m.unit_code
 LEFT JOIN finance_stock_ap_acquisition_basis a ON a.organization_id=m.organization_id AND a.movement_id=m.id;
