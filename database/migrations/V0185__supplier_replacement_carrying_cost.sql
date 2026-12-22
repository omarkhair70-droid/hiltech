-- A like-for-like replacement received in the same open period moves the
-- exact carrying cost from the original purchase layer into the new receipt.
-- No additional AP, tax or inventory GL movement is due for this transfer.
CREATE VIEW finance_supplier_replacement_source AS
SELECT x.organization_id, replacement.id AS movement_id, dispatch.id AS dispatch_movement_id,
    original.id AS source_movement_id, replacement.stock_item_id, replacement.unit_code,replacement.movement_type,
    replacement.quantity, replacement.recorded_at, replacement.occurred_at, replacement.recorded_by,
    dispatch.recorded_at AS dispatch_recorded_at, dispatch.occurred_at AS dispatched_at,
    dispatch.recorded_by AS dispatched_by, response.recorded_by AS response_recorded_by,
    dispatch.from_storage_location_id AS location_id
FROM procurement_supplier_replacement_receipt x
JOIN procurement_supplier_return_response response ON response.organization_id=x.organization_id AND response.id=x.response_id
    AND response.response_kind='REPLACEMENT_PROMISED' AND response.supplier_organization_id=x.supplier_organization_id
JOIN procurement_supplier_return_dispatch delivery ON delivery.organization_id=response.organization_id AND delivery.id=response.dispatch_id
JOIN procurement_supplier_return_claim claim ON claim.organization_id=delivery.organization_id AND claim.id=delivery.claim_id
JOIN receiving_record receipt ON receipt.organization_id=x.organization_id AND receipt.id=x.receiving_record_id
    AND receipt.state='RECEIVED' AND receipt.source_type='RETURN' AND receipt.source_ref='SUPPLIER_REPLACEMENT:'||response.id::text
    AND receipt.delivery_document_ref=x.delivery_document_reference AND receipt.received_at=x.recorded_at
JOIN stock_movement replacement ON replacement.organization_id=x.organization_id AND replacement.id=x.id
    AND replacement.receiving_line_id=x.id AND replacement.movement_type='RECEIVE'
    AND replacement.quantity=x.quantity AND replacement.to_storage_location_id=receipt.destination_storage_location_id
JOIN stock_movement dispatch ON dispatch.organization_id=delivery.organization_id AND dispatch.supplier_return_dispatch_id=delivery.id
    AND dispatch.movement_type='SUPPLIER_RETURN' AND dispatch.stock_item_id=replacement.stock_item_id
    AND dispatch.unit_code=replacement.unit_code AND dispatch.from_storage_location_id=replacement.to_storage_location_id
JOIN stock_movement original ON original.organization_id=claim.organization_id AND original.receiving_line_id=claim.receiving_line_id
    AND original.movement_type='RECEIVE' AND original.stock_item_id=dispatch.stock_item_id
    AND original.unit_code=dispatch.unit_code AND original.to_storage_location_id=dispatch.from_storage_location_id
WHERE (original.recorded_at,original.id)<(dispatch.recorded_at,dispatch.id)
  AND (dispatch.recorded_at,dispatch.id)<(replacement.recorded_at,replacement.id)
  AND original.occurred_at<=dispatch.occurred_at AND dispatch.occurred_at<=replacement.occurred_at;

CREATE VIEW finance_supplier_replacement_cost_current AS
SELECT f.*,s.dispatch_movement_id,s.dispatch_recorded_at,s.dispatched_at
FROM finance_stock_cost_flow_current f JOIN finance_supplier_replacement_source s
  ON s.organization_id=f.organization_id AND s.movement_id=f.movement_id AND s.source_movement_id=f.source_movement_id;

CREATE VIEW finance_supplier_replacement_open_period AS
SELECT s.organization_id,s.movement_id,p.id AS period_id
FROM finance_supplier_replacement_source s JOIN finance_gl_period p ON p.organization_id=s.organization_id
    AND (s.dispatched_at AT TIME ZONE 'UTC')::date>=p.date_start
    AND (s.occurred_at AT TIME ZONE 'UTC')::date<=p.date_end AND p.state='OPEN'
WHERE NOT EXISTS(SELECT 1 FROM finance_gl_period_close z WHERE z.organization_id=p.organization_id AND z.period_id=p.id);

CREATE VIEW finance_supplier_replacement_cost_candidate AS
SELECT s.organization_id,s.movement_id,s.stock_item_id,s.movement_type,s.unit_code,s.quantity,
    l.movement_id AS source_movement_id,l.root_movement_id,l.root_journal_id,l.root_quantity,l.root_amount,
    l.currency,l.inventory_account_id,l.quantity AS source_quantity,l.amount AS source_amount,
    l.remaining_quantity,l.remaining_amount,
    finance_stock_acquisition_share(l.amount,l.used_quantity,l.used_quantity+s.quantity,l.quantity) AS amount,1::bigint AS layer_count
FROM finance_supplier_replacement_source s
JOIN finance_stock_ap_acquisition_basis b ON b.organization_id=s.organization_id AND b.movement_id=s.source_movement_id
JOIN finance_stock_cost_input_layer l ON l.organization_id=b.organization_id AND l.movement_id=b.movement_id
    AND l.root_movement_id=b.movement_id AND l.root_journal_id=b.journal_id AND l.remaining_quantity>=s.quantity
WHERE EXISTS (SELECT 1 FROM finance_supplier_replacement_open_period p
    JOIN finance_gl_period period ON period.organization_id=p.organization_id AND period.id=p.period_id
    WHERE p.organization_id=s.organization_id AND p.movement_id=s.movement_id
      AND (b.posted_at AT TIME ZONE 'UTC')::date<=period.date_end)
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_flow f WHERE f.organization_id=s.organization_id AND f.movement_id=s.movement_id)
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_flow f JOIN stock_movement m ON m.organization_id=f.organization_id AND m.id=f.movement_id
      LEFT JOIN finance_supplier_replacement_source other ON other.organization_id=f.organization_id AND other.movement_id=f.movement_id
      WHERE f.organization_id=s.organization_id AND f.source_movement_id=s.source_movement_id
        AND (coalesce(other.dispatch_recorded_at,m.recorded_at),coalesce(other.dispatch_movement_id,m.id))>(s.dispatch_recorded_at,s.dispatch_movement_id))
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted c
      JOIN stock_movement m ON m.organization_id=c.organization_id AND m.id=c.dispatch_movement_id
      WHERE c.organization_id=s.organization_id AND c.source_movement_id=s.source_movement_id
        AND (m.recorded_at,m.id)>(s.dispatch_recorded_at,s.dispatch_movement_id))
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_pool_event earlier
      WHERE earlier.organization_id=s.organization_id AND earlier.stock_item_id=s.stock_item_id AND earlier.unit_code=s.unit_code
        AND earlier.pool_kind='LOCATION' AND earlier.pool_id=s.location_id
        AND (earlier.recorded_at,earlier.movement_id)<(s.dispatch_recorded_at,s.dispatch_movement_id)
        AND (earlier.occurred_at>s.dispatched_at OR NOT EXISTS(SELECT 1 FROM finance_stock_cost_resolved_movement r
            WHERE r.organization_id=earlier.organization_id AND r.movement_id=earlier.movement_id)));

-- Lock the payable, item and fiscal period in the same order as supplier
-- credit posting. The ordinary stock allocation guard still verifies the
-- exact source and current finance membership using the same locked rows.
CREATE FUNCTION guard_supplier_replacement_cost_flow() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE s finance_supplier_replacement_source;
        fiscal_id uuid;
BEGIN
    SELECT * INTO s FROM finance_supplier_replacement_source WHERE organization_id=NEW.organization_id AND movement_id=NEW.movement_id;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF NEW.recorded_by_user_id IN (s.recorded_by,s.dispatched_by,s.response_recorded_by)
    THEN RAISE EXCEPTION 'Independent supplier replacement valuation required' USING ERRCODE='23514'; END IF;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.root_journal_id FOR UPDATE;
    PERFORM 1 FROM stock_item WHERE organization_id=NEW.organization_id AND id=NEW.stock_item_id FOR NO KEY UPDATE;
    SELECT period_id INTO fiscal_id FROM finance_supplier_replacement_open_period WHERE organization_id=s.organization_id AND movement_id=s.movement_id;
    PERFORM 1 FROM finance_gl_period WHERE organization_id=s.organization_id AND id=fiscal_id FOR UPDATE;
    IF NOT FOUND OR NOT EXISTS(SELECT 1 FROM finance_supplier_replacement_open_period p
       WHERE p.organization_id=s.organization_id AND p.movement_id=s.movement_id AND p.period_id=fiscal_id)
    THEN RAISE EXCEPTION 'Replacement transfer requires same open period' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_stock_cost_flow_00_supplier_replacement BEFORE INSERT ON finance_stock_cost_flow
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_replacement_cost_flow();

CREATE FUNCTION guard_ap_reversal_with_supplier_replacement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.original_journal_id FOR UPDATE;
    IF EXISTS(SELECT 1 FROM finance_supplier_replacement_cost_current WHERE organization_id=NEW.organization_id AND root_journal_id=NEW.original_journal_id)
    THEN RAISE EXCEPTION 'Resolve replacement inventory costs before reversing the original invoice' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_replacement_ap_reversal_guard BEFORE INSERT ON finance_ap_journal_reversal
    FOR EACH ROW EXECUTE FUNCTION guard_ap_reversal_with_supplier_replacement();


CREATE OR REPLACE VIEW finance_stock_cost_input_layer AS
 WITH inputs AS (
  SELECT r.organization_id,r.movement_id,r.stock_item_id,r.unit_code,r.quantity,
    r.carrying_amount AS amount,r.currency,r.inventory_account_id,
    r.movement_id AS root_movement_id,r.journal_id AS root_journal_id,
    r.quantity AS root_quantity,r.carrying_amount AS root_amount
  FROM finance_stock_cost_root r
  UNION ALL
  SELECT f.organization_id,f.movement_id,f.stock_item_id,m.unit_code,f.quantity,
    f.amount,f.currency,f.inventory_account_id,f.root_movement_id,f.root_journal_id,f.root_quantity,f.root_amount
  FROM finance_stock_cost_flow_current f JOIN stock_movement m ON m.organization_id=f.organization_id AND m.id=f.movement_id
  WHERE m.movement_type IN('TRANSFER','ISSUE','RETURN')
    OR EXISTS(SELECT 1 FROM finance_supplier_replacement_cost_current s
        WHERE s.organization_id=f.organization_id AND s.movement_id=f.movement_id)
 ), used AS (
  SELECT organization_id,source_movement_id,sum(quantity) AS quantity,sum(amount) AS amount
  FROM (
     SELECT organization_id,source_movement_id,quantity,amount FROM finance_stock_cost_flow
     UNION ALL
     SELECT organization_id,source_movement_id,quantity,carrying_amount FROM finance_supplier_credit_posted
  ) allocated GROUP BY organization_id,source_movement_id
 )
 SELECT x.*,coalesce(u.quantity,0) AS used_quantity,coalesce(u.amount,0) AS used_amount,
   x.quantity-coalesce(u.quantity,0) AS remaining_quantity,x.amount-coalesce(u.amount,0) AS remaining_amount
 FROM inputs x LEFT JOIN used u ON u.organization_id=x.organization_id AND u.source_movement_id=x.movement_id;

CREATE OR REPLACE VIEW finance_stock_cost_flow_candidate AS
 WITH possible AS (
  SELECT t.organization_id,t.id AS movement_id,t.stock_item_id,t.movement_type,t.unit_code,t.quantity,
    l.movement_id AS source_movement_id,l.root_movement_id,l.root_journal_id,l.root_quantity,l.root_amount,
    l.currency,l.inventory_account_id,l.quantity AS source_quantity,l.amount AS source_amount,
    l.remaining_quantity,l.remaining_amount,
    finance_stock_acquisition_share(l.amount,l.used_quantity,l.used_quantity+t.quantity,l.quantity) AS amount,
    count(*) OVER(PARTITION BY t.organization_id,t.id) AS layer_count
  FROM stock_movement t
  JOIN finance_stock_cost_pool_event e ON e.organization_id=t.organization_id AND e.movement_id=t.id AND e.direction='OUT'
  JOIN finance_stock_cost_pool_event incoming ON incoming.organization_id=e.organization_id
    AND incoming.stock_item_id=e.stock_item_id AND incoming.unit_code=e.unit_code AND incoming.direction='IN'
    AND incoming.pool_kind=e.pool_kind AND incoming.pool_id=e.pool_id
    AND incoming.employee_id IS NOT DISTINCT FROM e.employee_id
    AND (incoming.recorded_at,incoming.movement_id)<(e.recorded_at,e.movement_id) AND incoming.occurred_at<=e.occurred_at
  JOIN finance_stock_cost_input_layer l ON l.organization_id=incoming.organization_id AND l.movement_id=incoming.movement_id
  WHERE t.movement_type IN('TRANSFER','ISSUE','RETURN','CONSUME','ADJUSTMENT')
    AND t.quantity>0 AND t.occurred_at<=t.recorded_at AND l.remaining_quantity>0
    AND ((t.movement_type='TRANSFER' AND e.pool_kind='LOCATION' AND t.to_storage_location_id IS NOT NULL)
      OR (t.movement_type='ISSUE' AND e.pool_kind='LOCATION' AND t.work_requirement_instance_id IS NOT NULL
          AND t.recipient_target_type='EMPLOYEE' AND t.recipient_target_id IS NOT NULL)
      OR (t.movement_type IN('RETURN','CONSUME') AND e.pool_kind='CUSTODY'
          AND t.project_id IS NOT NULL AND t.site_id IS NOT NULL AND t.work_order_id IS NOT NULL)
      OR (t.movement_type='ADJUSTMENT' AND e.pool_kind='LOCATION' AND EXISTS(
          SELECT 1 FROM finance_stocktake_applied_adjustment a
          WHERE a.organization_id=t.organization_id AND a.movement_id=t.id AND a.delta_quantity<0)))
    AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_flow f WHERE f.organization_id=t.organization_id AND f.movement_id=t.id)
    AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_pool_event earlier
       WHERE earlier.organization_id=e.organization_id AND earlier.stock_item_id=e.stock_item_id AND earlier.unit_code=e.unit_code
         AND earlier.pool_kind=e.pool_kind AND earlier.pool_id=e.pool_id
         AND earlier.employee_id IS NOT DISTINCT FROM e.employee_id
         AND (earlier.recorded_at,earlier.movement_id)<(e.recorded_at,e.movement_id)
         AND (earlier.occurred_at>e.occurred_at OR NOT EXISTS(SELECT 1 FROM finance_stock_cost_resolved_movement r
             WHERE r.organization_id=earlier.organization_id AND r.movement_id=earlier.movement_id)))
    AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_flow later
       JOIN stock_movement lm ON lm.organization_id=later.organization_id AND lm.id=later.movement_id
       WHERE later.organization_id=t.organization_id AND later.stock_item_id=t.stock_item_id
         AND (lm.recorded_at,lm.id)>(t.recorded_at,t.id))
 )
 SELECT * FROM possible WHERE layer_count=1 AND quantity<=remaining_quantity
   AND amount>0 AND amount<=remaining_amount
 UNION ALL
 SELECT * FROM finance_supplier_replacement_cost_candidate
 WHERE amount>0 AND amount<=remaining_amount;

CREATE OR REPLACE VIEW finance_supplier_credit_posting_basis AS
SELECT n.organization_id,n.id AS note_id,p.id AS approval_request_id,j.id AS payable_journal_id,n.currency,n.quantity,
    n.net_amount,n.tax_amount,n.recorded_by AS preparer,d.actor_user_id AS reviewer,
    greatest(p.completed_at,d.decided_at) AS approved_at,dispatch.id AS dispatch_movement_id,
    dispatch.quantity AS dispatch_quantity,dispatch.occurred_at AS dispatched_at,dispatch.stock_item_id,
    root.movement_id AS source_movement_id,root.inventory_account_id,ctl.account_id AS payable_account_id,
    CASE WHEN n.tax_amount>0 THEN tax.account_id END AS tax_account_id,
    finance_stock_acquisition_share(layer.amount,layer.used_quantity,layer.used_quantity+n.quantity,layer.quantity) AS carrying_amount,
    b.outstanding_amount,
    (SELECT coalesce(sum(x.tax_amount),0) FROM finance_supplier_credit_posted x WHERE x.organization_id=n.organization_id
       AND x.payable_journal_id=j.id) AS prior_tax_credits,
    tax.amount AS original_recoverable_tax
FROM finance_supplier_credit_note_intake n
JOIN finance_supplier_credit_note_review r ON r.organization_id=n.organization_id AND r.credit_note_id=n.id
JOIN finance_supplier_credit_note_ready_proof e ON e.organization_id=n.organization_id AND e.note_id=n.id
    AND e.evidence_id=r.evidence_id AND e.sha256=r.evidence_sha256
JOIN approval_request p ON p.organization_id=r.organization_id AND p.subject_id=r.id
    AND p.subject_type='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW' AND p.policy_key='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW'
    AND p.subject_version=r.subject_version AND p.policy_version=r.policy_version AND p.requester_user_id=r.prepared_by AND p.state='APPROVED'
JOIN approval_decision d ON d.approval_request_id=p.id AND d.subject_version=p.subject_version AND d.decision='APPROVE' AND d.actor_user_id<>r.prepared_by
JOIN approval_authority_binding reviewer_binding ON reviewer_binding.organization_id=r.organization_id AND reviewer_binding.id=r.reviewer_binding_id
    AND reviewer_binding.principal_user_id=d.actor_user_id
JOIN finance_ap_posted_journal j ON j.organization_id=n.organization_id AND j.id=n.payable_journal_id
    AND j.ledger_fingerprint_sha256=r.payable_fingerprint AND j.currency=n.currency
JOIN finance_ap_ar_source_balance b ON b.organization_id=j.organization_id AND b.journal_id=j.id AND b.source_kind='AP' AND NOT b.reversed
JOIN procurement_supplier_return_response response ON response.organization_id=n.organization_id AND response.id=n.response_id
    AND response.response_kind='CREDIT_PROMISED' AND response.supplier_organization_id=n.supplier_organization_id
JOIN procurement_supplier_return_dispatch ds ON ds.organization_id=response.organization_id AND ds.id=response.dispatch_id
JOIN procurement_supplier_return_claim claim ON claim.organization_id=ds.organization_id AND claim.id=ds.claim_id
JOIN stock_movement dispatch ON dispatch.organization_id=ds.organization_id AND dispatch.supplier_return_dispatch_id=ds.id
    AND dispatch.movement_type='SUPPLIER_RETURN'
JOIN stock_movement received ON received.organization_id=claim.organization_id AND received.receiving_line_id=claim.receiving_line_id
    AND received.movement_type='RECEIVE' AND received.stock_item_id=dispatch.stock_item_id AND received.unit_code=dispatch.unit_code
    AND received.to_storage_location_id=dispatch.from_storage_location_id
JOIN finance_stock_ap_acquisition_basis root ON root.organization_id=received.organization_id AND root.movement_id=received.id
    AND root.journal_id=j.id AND root.currency=j.currency
JOIN finance_stock_cost_input_layer layer ON layer.organization_id=root.organization_id AND layer.movement_id=root.movement_id
    AND layer.root_movement_id=root.movement_id AND layer.remaining_quantity>=n.quantity
JOIN LATERAL (
    SELECT (array_agg(l.gl_account_id))[1] AS account_id,count(*) AS entries
    FROM finance_ap_posted_journal_line l JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
    WHERE l.organization_id=j.organization_id AND l.journal_id=j.id AND l.side='CREDIT'
      AND a.account_kind='SUPPLIER_PAYABLE' AND a.state='APPROVED' AND (a.currency IS NULL OR a.currency=n.currency)
) ctl ON ctl.entries=1
LEFT JOIN LATERAL (
    SELECT (array_agg(l.gl_account_id))[1] AS account_id,sum(l.amount) AS amount,count(*) AS entries
    FROM finance_ap_posted_journal_line l JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
    WHERE l.organization_id=j.organization_id AND l.journal_id=j.id AND l.side='DEBIT'
      AND a.account_kind='TAX_RECOVERABLE' AND a.state='APPROVED' AND (a.currency IS NULL OR a.currency=n.currency)
) tax ON tax.entries=1
JOIN finance_gl_account inv ON inv.organization_id=n.organization_id AND inv.id=root.inventory_account_id
    AND inv.account_kind='INVENTORY_ASSET' AND inv.state='APPROVED' AND (inv.currency IS NULL OR inv.currency=n.currency)
WHERE supplier_credit_document_seen(p.id,d.actor_user_id,e.evidence_id,e.sha256)
  AND (n.tax_amount=0 OR (tax.account_id IS NOT NULL AND p.completed_at>=e.finalized_at))
  AND (received.recorded_at,received.id)<(dispatch.recorded_at,dispatch.id)
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_flow f JOIN stock_movement m ON m.organization_id=f.organization_id AND m.id=f.movement_id
      LEFT JOIN finance_supplier_replacement_source replacement ON replacement.organization_id=f.organization_id AND replacement.movement_id=f.movement_id
      WHERE f.organization_id=n.organization_id AND f.source_movement_id=received.id
        AND (coalesce(replacement.dispatch_recorded_at,m.recorded_at),coalesce(replacement.dispatch_movement_id,m.id))>(dispatch.recorded_at,dispatch.id))
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted x JOIN stock_movement m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
      WHERE x.organization_id=n.organization_id AND x.source_movement_id=received.id AND (m.recorded_at,m.id)>(dispatch.recorded_at,dispatch.id))
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_pool_event a
      WHERE a.organization_id=n.organization_id AND a.stock_item_id=dispatch.stock_item_id AND a.pool_kind='LOCATION'
        AND a.pool_id=dispatch.from_storage_location_id AND (a.recorded_at,a.movement_id)<(dispatch.recorded_at,dispatch.id)
        AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_resolved_movement v WHERE v.organization_id=a.organization_id AND v.movement_id=a.movement_id))
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted x WHERE x.note_id=n.id);

CREATE OR REPLACE VIEW finance_supplier_dispatch_credit_coverage AS
WITH settled AS (
    SELECT organization_id,dispatch_movement_id,quantity,carrying_amount,currency,inventory_account_id,source_movement_id,
        payable_journal_id,id,false AS replacement
    FROM finance_supplier_credit_posted
    UNION ALL
    SELECT organization_id,dispatch_movement_id,quantity,amount,currency,inventory_account_id,source_movement_id,
        root_journal_id,id,true
    FROM finance_supplier_replacement_cost_current
)
SELECT x.organization_id,x.dispatch_movement_id,sum(x.quantity) AS quantity,sum(x.carrying_amount) AS amount,
    min(x.currency) AS currency,(array_agg(x.inventory_account_id ORDER BY x.id))[1] AS inventory_account_id,
    (array_agg(x.source_movement_id ORDER BY x.id))[1] AS source_movement_id,
    (array_agg(x.payable_journal_id ORDER BY x.id))[1] AS payable_journal_id,
    min(b.invoice_number) AS source_reference,bool_or(x.replacement) AS has_replacement
FROM settled x
JOIN finance_stock_ap_acquisition_basis b ON b.organization_id=x.organization_id AND b.movement_id=x.source_movement_id
JOIN stock_movement m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
GROUP BY x.organization_id,x.dispatch_movement_id,m.quantity
HAVING sum(x.quantity)=m.quantity AND count(DISTINCT x.currency)=1 AND count(DISTINCT x.source_movement_id)=1;


CREATE OR REPLACE VIEW finance_stock_full_cost_coverage AS
 SELECT b.organization_id,b.movement_id,b.stock_item_id,b.item_code,b.item_name,b.movement_type,b.quantity,b.unit_code,
   b.occurred_at,b.recorded_at,b.project_id,b.site_id,b.work_order_id,b.from_location_code,b.to_location_code,b.purchase_order_id,
   CASE WHEN credit.has_replacement THEN 'SUPPLIER_RETURN_COST_SETTLED'
        WHEN credit.dispatch_movement_id IS NOT NULL THEN 'SUPPLIER_RETURN_CREDIT_POSTED'
        WHEN f.id IS NOT NULL AND current_flow.id IS NULL THEN 'COST_FLOW_SOURCE_CHANGED'
        WHEN current_flow.id IS NOT NULL AND replacement.movement_id IS NOT NULL THEN 'SUPPLIER_REPLACEMENT_COST_TRANSFERRED'
        WHEN replacement.movement_id IS NOT NULL THEN 'SUPPLIER_REPLACEMENT_COST_REQUIRED'
        WHEN current_flow.id IS NOT NULL AND b.movement_type='CONSUME' THEN 'CONSUMPTION_COST_ALLOCATED'
        WHEN posted.journal_id IS NOT NULL AND a.delta_quantity>0 THEN 'SURPLUS_COST_POSTED'
        WHEN posted.journal_id IS NOT NULL AND current_flow.id IS NOT NULL AND a.delta_quantity<0 THEN 'SHORTAGE_COST_POSTED'
        WHEN current_flow.id IS NOT NULL AND b.movement_type='ADJUSTMENT' AND a.delta_quantity<0 THEN 'SHORTAGE_COST_ALLOCATED'
        WHEN b.movement_type='ADJUSTMENT' AND a.movement_id IS NULL THEN 'ADJUSTMENT_SOURCE_UNVERIFIED'
        WHEN b.movement_type='ADJUSTMENT' AND a.delta_quantity<0 THEN 'SHORTAGE_COST_REQUIRED'
        WHEN b.movement_type='ADJUSTMENT' AND a.delta_quantity>0 THEN 'SURPLUS_VALUATION_REQUIRED'
        WHEN current_flow.id IS NOT NULL THEN 'COST_FLOW_ALLOCATED' ELSE b.cost_state END AS cost_state,
   coalesce(credit.currency,current_flow.currency,surplus.currency,b.currency)::char(3) AS currency,
   coalesce(credit.amount,current_flow.amount,surplus.amount,b.carrying_amount) AS carrying_amount,
   coalesce(credit.inventory_account_id,current_flow.inventory_account_id,surplus.inventory_account_id,b.inventory_account_id) AS inventory_account_id,
   coalesce(credit.payable_journal_id,current_flow.root_journal_id,surplus.journal_id,b.journal_id) AS journal_id,
   coalesce(credit.source_reference,current_flow.authorization_reference,surplus.valuation_reference,b.source_reference)::varchar AS source_reference,
   coalesce(credit.source_movement_id,current_flow.source_movement_id) AS source_movement_id,f.id AS flow_id,
   a.adjustment_id,a.approval_request_id AS adjustment_approval_id,a.delta_quantity AS adjustment_delta,
   a.expected_quantity AS adjustment_expected_quantity,a.counted_quantity AS adjustment_counted_quantity,posted.journal_id AS adjustment_journal_id
 FROM finance_stock_movement_cost_coverage b
 LEFT JOIN finance_supplier_dispatch_credit_coverage credit ON credit.organization_id=b.organization_id AND credit.dispatch_movement_id=b.movement_id
 LEFT JOIN finance_supplier_replacement_source replacement ON replacement.organization_id=b.organization_id AND replacement.movement_id=b.movement_id
 LEFT JOIN finance_stock_cost_flow f
   ON f.organization_id=b.organization_id AND f.movement_id=b.movement_id
 LEFT JOIN finance_stock_cost_flow_current current_flow
   ON current_flow.organization_id=f.organization_id AND current_flow.id=f.id
 LEFT JOIN finance_stocktake_applied_adjustment a ON a.organization_id=b.organization_id AND a.movement_id=b.movement_id
 LEFT JOIN finance_stocktake_posted_journal posted ON posted.organization_id=b.organization_id AND posted.movement_id=b.movement_id
 LEFT JOIN finance_stocktake_posted_journal surplus ON surplus.organization_id=b.organization_id AND surplus.movement_id=b.movement_id AND surplus.delta_quantity>0 AND a.movement_id IS NOT NULL;

CREATE OR REPLACE VIEW finance_stock_current_valuation_item AS
 WITH movement_health AS (
  SELECT c.organization_id,c.stock_item_id,count(*) AS movement_count,
   count(*) FILTER(WHERE c.cost_state NOT IN('OPENING_VALUED','PURCHASE_VALUED','COST_FLOW_ALLOCATED',
       'CONSUMPTION_COST_ALLOCATED','SHORTAGE_COST_ALLOCATED','SHORTAGE_COST_POSTED','SURPLUS_COST_POSTED','SUPPLIER_RETURN_CREDIT_POSTED',
       'SUPPLIER_RETURN_COST_SETTLED','SUPPLIER_REPLACEMENT_COST_TRANSFERRED')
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
