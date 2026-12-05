CREATE TABLE finance_supplier_credit_posted (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    note_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    payable_journal_id uuid NOT NULL,
    period_id uuid NOT NULL,
    dispatch_movement_id uuid NOT NULL REFERENCES stock_movement(id),
    source_movement_id uuid NOT NULL REFERENCES stock_movement(id),
    stock_item_id uuid NOT NULL,
    payable_account_id uuid NOT NULL,
    inventory_account_id uuid NOT NULL,
    tax_account_id uuid,
    quantity numeric(20,6) NOT NULL CHECK(quantity>0),
    carrying_amount numeric(24,6) NOT NULL CHECK(carrying_amount>0),
    tax_amount numeric(24,6) NOT NULL CHECK(tax_amount>=0),
    currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
    posted_by uuid NOT NULL REFERENCES user_identity(id),
    posted_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK(length(btrim(correlation_id))>0),
    FOREIGN KEY(note_id,organization_id) REFERENCES finance_supplier_credit_note_intake(id,organization_id),
    FOREIGN KEY(organization_id,payable_journal_id) REFERENCES finance_ap_posted_journal(organization_id,id),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY(organization_id,payable_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,inventory_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,tax_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(stock_item_id,organization_id) REFERENCES stock_item(id,organization_id),
    CHECK((tax_amount=0)=(tax_account_id IS NULL))
);
CREATE INDEX supplier_credit_ap_balance ON finance_supplier_credit_posted(organization_id,payable_journal_id);
CREATE INDEX supplier_credit_stock_basis ON finance_supplier_credit_posted(organization_id,source_movement_id);
CREATE INDEX supplier_credit_dispatch ON finance_supplier_credit_posted(organization_id,dispatch_movement_id);
CREATE INDEX supplier_credit_period ON finance_supplier_credit_posted(organization_id,period_id);

CREATE VIEW finance_supplier_credit_posted_line AS
SELECT organization_id,id AS journal_id,1 AS line_number,payable_account_id AS gl_account_id,'DEBIT'::varchar AS side,
    carrying_amount+tax_amount AS amount FROM finance_supplier_credit_posted
UNION ALL SELECT organization_id,id,2,inventory_account_id,'CREDIT',carrying_amount FROM finance_supplier_credit_posted
UNION ALL SELECT organization_id,id,3,tax_account_id,'CREDIT',tax_amount FROM finance_supplier_credit_posted WHERE tax_amount>0;

CREATE VIEW finance_supplier_credit_posting_basis AS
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
      WHERE f.organization_id=n.organization_id AND f.source_movement_id=received.id AND (m.recorded_at,m.id)>(dispatch.recorded_at,dispatch.id))
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted x JOIN stock_movement m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
      WHERE x.organization_id=n.organization_id AND x.source_movement_id=received.id AND (m.recorded_at,m.id)>(dispatch.recorded_at,dispatch.id))
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_pool_event a
      WHERE a.organization_id=n.organization_id AND a.stock_item_id=dispatch.stock_item_id AND a.pool_kind='LOCATION'
        AND a.pool_id=dispatch.from_storage_location_id AND (a.recorded_at,a.movement_id)<(dispatch.recorded_at,dispatch.id)
        AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_resolved_movement v WHERE v.organization_id=a.organization_id AND v.movement_id=a.movement_id))
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted x WHERE x.note_id=n.id);

CREATE FUNCTION guard_supplier_credit_posting() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE b finance_supplier_credit_posting_basis;
        p finance_gl_period;
        reserved numeric;
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.payable_journal_id FOR UPDATE;
    PERFORM 1 FROM stock_item WHERE organization_id=NEW.organization_id AND id=NEW.stock_item_id FOR NO KEY UPDATE;
    SELECT * INTO STRICT p FROM finance_gl_period WHERE organization_id=NEW.organization_id AND id=NEW.period_id FOR UPDATE;
    IF p.state<>'OPEN' OR (NEW.posted_at AT TIME ZONE 'UTC')::date NOT BETWEEN p.date_start AND p.date_end
        OR EXISTS(SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=p.organization_id AND c.period_id=p.id)
    THEN RAISE EXCEPTION 'Current open fiscal period required for supplier credit' USING ERRCODE='23514'; END IF;
    SELECT * INTO STRICT b FROM finance_supplier_credit_posting_basis WHERE organization_id=NEW.organization_id AND note_id=NEW.note_id;
    SELECT coalesce(sum(i.reserved_amount),0) INTO reserved FROM finance_supplier_instruction_control i
        WHERE i.organization_id=b.organization_id AND i.payable_journal_id=b.payable_journal_id AND i.handoff_recorded;
    IF (NEW.approval_request_id,NEW.payable_journal_id,NEW.dispatch_movement_id,NEW.source_movement_id,NEW.stock_item_id,
        NEW.payable_account_id,NEW.inventory_account_id,NEW.tax_account_id,NEW.quantity,NEW.carrying_amount,NEW.tax_amount,NEW.currency)
        IS DISTINCT FROM (b.approval_request_id,b.payable_journal_id,b.dispatch_movement_id,b.source_movement_id,b.stock_item_id,
        b.payable_account_id,b.inventory_account_id,b.tax_account_id,b.quantity,b.carrying_amount,b.tax_amount,b.currency)
        OR NEW.posted_by IN (b.preparer,b.reviewer) OR NEW.posted_at<b.approved_at OR NEW.posted_at<b.dispatched_at
        OR b.net_amount<>NEW.carrying_amount OR NEW.carrying_amount+NEW.tax_amount+reserved>b.outstanding_amount
        OR (NEW.tax_amount>0 AND b.prior_tax_credits+NEW.tax_amount>b.original_recoverable_tax)
    THEN RAISE EXCEPTION 'Credit needs exact carrying cost, documented tax and available approved payable' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_posting_guard BEFORE INSERT ON finance_supplier_credit_posted
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_credit_posting();
CREATE TRIGGER supplier_credit_posting_immutable BEFORE UPDATE OR DELETE ON finance_supplier_credit_posted
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_credit_posting_no_truncate BEFORE TRUNCATE ON finance_supplier_credit_posted
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE FUNCTION guard_ap_payment_net_of_supplier_credit() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE sized numeric;
        remaining numeric;
BEGIN
    IF NEW.source_kind<>'AP' THEN RETURN NEW; END IF;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.source_journal_id FOR UPDATE;
    IF NOT FOUND OR NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted x
        WHERE x.organization_id=NEW.organization_id AND x.payable_journal_id=NEW.source_journal_id) THEN RETURN NEW; END IF;
    sized:=CASE WHEN TG_TABLE_NAME='finance_cash_allocation_record' THEN (to_jsonb(NEW)->>'allocated_amount')::numeric
        ELSE (to_jsonb(NEW)->>'amount')::numeric END;
    SELECT outstanding_amount INTO remaining FROM finance_ap_ar_source_balance
        WHERE organization_id=NEW.organization_id AND source_kind='AP' AND journal_id=NEW.source_journal_id AND NOT reversed;
    IF remaining IS NULL OR sized>remaining THEN
        RAISE EXCEPTION 'Payment exceeds liability after posted supplier credit' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_bank_allocation_guard BEFORE INSERT ON finance_cash_allocation_record
    FOR EACH ROW EXECUTE FUNCTION guard_ap_payment_net_of_supplier_credit();
CREATE TRIGGER supplier_credit_cash_voucher_guard BEFORE INSERT ON finance_cash_voucher_record
    FOR EACH ROW EXECUTE FUNCTION guard_ap_payment_net_of_supplier_credit();

CREATE FUNCTION guard_ap_reversal_with_supplier_credit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.original_journal_id FOR UPDATE;
    IF EXISTS(SELECT 1 FROM finance_supplier_credit_posted WHERE organization_id=NEW.organization_id AND payable_journal_id=NEW.original_journal_id)
    THEN RAISE EXCEPTION 'Resolve posted supplier credits before reversing the original invoice' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_ap_reversal_guard BEFORE INSERT ON finance_ap_journal_reversal
    FOR EACH ROW EXECUTE FUNCTION guard_ap_reversal_with_supplier_credit();


CREATE OR REPLACE VIEW finance_ap_ar_source_balance AS
WITH recognized_movements AS (
 SELECT organization_id,source_kind,source_journal_id,
        allocated_amount AS amount
 FROM finance_cash_allocation_effective
 UNION ALL
 SELECT organization_id,source_kind,source_journal_id,
        amount
 FROM finance_cash_voucher_record
), credit_used AS (
 SELECT organization_id,payable_journal_id,sum(carrying_amount+tax_amount) AS amount
 FROM finance_supplier_credit_posted GROUP BY organization_id,payable_journal_id
), cash_used AS (
 SELECT organization_id,source_kind,source_journal_id,
        sum(amount) AS allocated_amount
 FROM recognized_movements
 GROUP BY organization_id,source_kind,source_journal_id
)
SELECT j.organization_id, 'AP'::varchar(2) AS source_kind,
       j.id AS journal_id, p.supplier_organization_id AS counterparty_id,
       j.currency,j.posted_at AS recognized_at,
       NULL::date AS contractual_due_date,
       j.gross_amount,
       coalesce(c.allocated_amount,0::numeric) AS allocated_amount,
       CASE WHEN r.id IS NOT NULL THEN NULL::numeric
         ELSE j.gross_amount-coalesce(c.allocated_amount,0::numeric)-coalesce(cr.amount,0)
       END AS outstanding_amount,
       (r.id IS NOT NULL) AS reversed,
       CASE WHEN r.id IS NOT NULL AND c.allocated_amount>0
            THEN 'REVERSED_WITH_BANK_ALLOCATION_EXCEPTION'
            WHEN r.id IS NOT NULL THEN 'REVERSED_NO_OUTSTANDING'
            WHEN cr.amount>0 AND coalesce(c.allocated_amount,0)+cr.amount>j.gross_amount THEN 'OVERALLOCATED_EXCEPTION'
            WHEN cr.amount>0 AND coalesce(c.allocated_amount,0)+cr.amount=j.gross_amount THEN 'SETTLED_WITH_CREDIT'
            WHEN cr.amount>0 THEN 'PARTIALLY_SETTLED_WITH_CREDIT'
            WHEN c.allocated_amount IS NULL THEN 'UNALLOCATED' 
            WHEN c.allocated_amount<j.gross_amount THEN 'PARTIALLY_ALLOCATED'
            WHEN c.allocated_amount=j.gross_amount
                 THEN 'ALLOCATED_NOT_BANK_RECONCILED'
            ELSE 'OVERALLOCATED_EXCEPTION'
       END AS accounting_state
FROM finance_ap_posted_journal j
JOIN finance_ap_posting_proposal p ON p.id=j.proposal_id
 AND p.organization_id=j.organization_id
LEFT JOIN cash_used c ON c.organization_id=j.organization_id
 AND c.source_kind='AP' AND c.source_journal_id=j.id
LEFT JOIN credit_used cr ON cr.organization_id=j.organization_id AND cr.payable_journal_id=j.id
LEFT JOIN finance_ap_journal_reversal r ON r.organization_id=j.organization_id
 AND r.original_journal_id=j.id
UNION ALL
SELECT j.organization_id, 'AR'::varchar(2) AS source_kind,
       j.id AS journal_id, i.customer_organization_id AS counterparty_id,
       j.currency,j.posted_at AS recognized_at,
       i.due_date AS contractual_due_date,j.gross_amount,
       coalesce(c.allocated_amount,0::numeric) AS allocated_amount,
       j.gross_amount-coalesce(c.allocated_amount,0::numeric) AS outstanding_amount,
       false AS reversed,
       CASE WHEN c.allocated_amount IS NULL THEN 'UNALLOCATED'
            WHEN c.allocated_amount<j.gross_amount THEN 'PARTIALLY_ALLOCATED'
            WHEN c.allocated_amount=j.gross_amount
                 THEN 'ALLOCATED_NOT_BANK_RECONCILED'
            ELSE 'OVERALLOCATED_EXCEPTION'
       END AS accounting_state
FROM finance_ar_posted_journal j
JOIN finance_ar_issued_invoice i ON i.id=j.issued_invoice_id
 AND i.organization_id=j.organization_id
LEFT JOIN cash_used c ON c.organization_id=j.organization_id
 AND c.source_kind='AR' AND c.source_journal_id=j.id
UNION ALL
SELECT j.organization_id,j.source_kind,j.id,j.counterparty_id,j.currency,j.posted_at,
       j.contractual_due_date,j.gross_amount,coalesce(c.allocated_amount,0::numeric),
       j.gross_amount-coalesce(c.allocated_amount,0::numeric),false,
       CASE WHEN c.allocated_amount IS NULL THEN 'UNALLOCATED'
            WHEN c.allocated_amount<j.gross_amount THEN 'PARTIALLY_ALLOCATED'
            WHEN c.allocated_amount=j.gross_amount THEN 'ALLOCATED_NOT_BANK_RECONCILED'
            ELSE 'OVERALLOCATED_EXCEPTION' END
FROM finance_gl_opening_obligation j
LEFT JOIN cash_used c ON c.organization_id=j.organization_id
 AND c.source_kind=j.source_kind AND c.source_journal_id=j.id;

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

CREATE VIEW finance_supplier_dispatch_credit_coverage AS
SELECT x.organization_id,x.dispatch_movement_id,sum(x.quantity) AS quantity,sum(x.carrying_amount) AS amount,
    min(x.currency) AS currency,(array_agg(x.inventory_account_id ORDER BY x.id))[1] AS inventory_account_id,
    (array_agg(x.source_movement_id ORDER BY x.id))[1] AS source_movement_id,
    (array_agg(x.payable_journal_id ORDER BY x.id))[1] AS payable_journal_id,
    min(b.invoice_number) AS source_reference
FROM finance_supplier_credit_posted x
JOIN finance_stock_ap_acquisition_basis b ON b.organization_id=x.organization_id AND b.movement_id=x.source_movement_id
JOIN stock_movement m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
GROUP BY x.organization_id,x.dispatch_movement_id,m.quantity
HAVING sum(x.quantity)=m.quantity AND count(DISTINCT x.currency)=1 AND count(DISTINCT x.source_movement_id)=1;

CREATE OR REPLACE VIEW finance_stock_cost_resolved_movement AS
 SELECT organization_id,movement_id FROM finance_stock_cost_root
 UNION ALL SELECT organization_id,movement_id FROM finance_stock_cost_flow_current
 UNION ALL SELECT organization_id,dispatch_movement_id FROM finance_supplier_dispatch_credit_coverage;

CREATE OR REPLACE VIEW finance_stock_full_cost_coverage AS
 SELECT b.organization_id,b.movement_id,b.stock_item_id,b.item_code,b.item_name,b.movement_type,b.quantity,b.unit_code,
   b.occurred_at,b.recorded_at,b.project_id,b.site_id,b.work_order_id,b.from_location_code,b.to_location_code,b.purchase_order_id,
   CASE WHEN credit.dispatch_movement_id IS NOT NULL THEN 'SUPPLIER_RETURN_CREDIT_POSTED'
        WHEN f.id IS NOT NULL AND current_flow.id IS NULL THEN 'COST_FLOW_SOURCE_CHANGED'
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
       'CONSUMPTION_COST_ALLOCATED','SHORTAGE_COST_ALLOCATED','SHORTAGE_COST_POSTED','SURPLUS_COST_POSTED','SUPPLIER_RETURN_CREDIT_POSTED')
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

CREATE OR REPLACE VIEW finance_stock_current_gl_balance AS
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
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_supplier_credit_posted j
   JOIN finance_supplier_credit_posted_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 )
 SELECT l.organization_id,l.gl_account_id AS inventory_account_id,l.currency,
    sum(CASE WHEN l.side='DEBIT' THEN l.amount ELSE -l.amount END) AS ledger_amount
 FROM inventory_lines l JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
   AND a.account_kind='INVENTORY_ASSET'
 GROUP BY l.organization_id,l.gl_account_id,l.currency;

CREATE OR REPLACE VIEW finance_gl_period_close_source AS
SELECT p.id AS period_id,p.organization_id,p.date_start,p.date_end,p.state,e.journal_count,
 encode(sha256(convert_to(concat_ws('|','FINANCE_GL_PERIOD_CLOSE_SOURCE_V3',
    p.id::text,p.organization_id::text,p.date_start::text,p.date_end::text,p.state,
    e.journal_count::text,COALESCE(e.event_fingerprints,'EMPTY')),'UTF8')),'hex') AS snapshot_sha256
FROM finance_gl_period p CROSS JOIN LATERAL (
 SELECT COUNT(*)::bigint AS journal_count,string_agg(x.fingerprint,'|' ORDER BY x.fingerprint) AS event_fingerprints
 FROM (
 SELECT concat_ws(':','AP',j.id::text,j.payable_candidate_id::text,j.gross_amount::text,j.currency,j.ledger_fingerprint_sha256) AS fingerprint
 FROM finance_ap_posted_journal j WHERE j.organization_id=p.organization_id AND j.fiscal_period_id=p.id
 UNION ALL
 SELECT concat_ws(':','AP_REV',r.id::text,r.original_journal_id::text,r.gross_amount::text,r.currency,r.source_ledger_fingerprint_sha256)
 FROM finance_ap_journal_reversal r WHERE r.organization_id=p.organization_id AND r.target_period_id=p.id
 UNION ALL
 SELECT concat_ws(':','AR',a.id::text,a.issued_invoice_id::text,a.gross_amount::text,a.currency,a.ledger_fingerprint_sha256)
 FROM finance_ar_posted_journal a WHERE a.organization_id=p.organization_id AND a.fiscal_period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SETTLEMENT',s.id::text,s.source_type,s.source_id::text,s.source_journal_id::text,
    s.source_approval_id::text,s.debit_account_id::text,s.credit_account_id::text,s.amount::text,s.currency,
    COALESCE(s.original_settlement_id::text,'-'),
    s.employee_funding_record_id::text,s.expense_claim_id::text,s.accounting_treatment_ref)
 FROM finance_settlement_gl_journal s WHERE s.organization_id=p.organization_id AND s.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','PAYROLL_GL',j.id::text,j.entry_type,j.run_version_id::text,j.release_id::text,
    j.source_event_id::text,j.original_journal_id::text,j.debit_account_id::text,j.credit_account_id::text,
    j.amount::text,j.currency,extract(epoch FROM j.source_recorded_at)::text,
    CASE WHEN j.component_allocations<>'[]'::jsonb THEN encode(sha256(convert_to(j.component_allocations::text,'UTF8')),'hex') END,
    (SELECT encode(sha256(convert_to(jsonb_build_array(s.recovery_account_id,s.recovery_schedule)::text,'UTF8')),'hex')
       FROM finance_payroll_recovery_source s WHERE s.organization_id=j.organization_id AND s.run_version_id=j.run_version_id
         AND j.entry_type='PAYROLL_ACCRUAL'))
 FROM finance_payroll_gl_journal j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','OPENING_BALANCE',j.id::text,j.currency,j.opening_date::text,
    encode(sha256(convert_to(jsonb_build_array(j.company_reference,j.source_reference,j.lines)::text,'UTF8')),'hex'))
 FROM finance_gl_opening_journal j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_CREDIT',j.id,j.note_id,j.approval_request_id,j.payable_journal_id,j.dispatch_movement_id,
    j.source_movement_id,j.payable_account_id,j.inventory_account_id,j.tax_account_id,j.quantity,j.carrying_amount,j.tax_amount,j.currency)
 FROM finance_supplier_credit_posted j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 ) x
) e;

CREATE OR REPLACE VIEW finance_gl_period_journal_integrity AS
 SELECT j.organization_id,j.fiscal_period_id AS period_id,'AP'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_ap_posted_journal j LEFT JOIN finance_ap_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.fiscal_period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.fiscal_period_id AS period_id,'AR'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_ar_posted_journal j LEFT JOIN finance_ar_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.fiscal_period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.target_period_id AS period_id,'AP_REVERSAL'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.reversal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.reversal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_ap_journal_reversal j LEFT JOIN finance_ap_journal_reversal_line l ON l.organization_id=j.organization_id AND l.reversal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.target_period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id AS period_id,'SETTLEMENT'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_settlement_gl_journal j LEFT JOIN finance_settlement_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id AS period_id,'PAYROLL'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_payroll_gl_journal j LEFT JOIN finance_payroll_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id AS period_id,'OPENING'::text AS journal_family,j.id AS journal_id,j.currency,j.posted_at,
    count(l.journal_id) AS line_count,
    coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0) AS debit,
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0) AS credit,
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.side NOT IN('DEBIT','CREDIT') OR l.amount<=0 OR a.id IS NULL)) AS invalid_line_count
 FROM finance_gl_opening_journal j LEFT JOIN finance_gl_opening_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_CREDIT'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_credit_posted j
 LEFT JOIN finance_supplier_credit_posted_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at;
