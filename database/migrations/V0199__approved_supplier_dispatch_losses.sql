-- A refused dispatch can be expensed after independent confirmation that its
-- identified quantity is irrecoverable. A refusal is only a source, not a loss posting.
ALTER TABLE finance_supplier_claim_proposal
    ALTER COLUMN reversal_id DROP NOT NULL,
    DROP CONSTRAINT finance_supplier_claim_proposal_action_check,
    ADD CHECK (action IN ('RECOGNIZE','REFUND','WRITE_OFF','VOID_REFUND','DISPATCH_LOSS')),
    ADD CHECK ((action='DISPATCH_LOSS') = (reversal_id IS NULL));

CREATE TABLE finance_supplier_dispatch_loss_source (
    organization_id uuid NOT NULL,
    proposal_id uuid PRIMARY KEY,
    response_id uuid NOT NULL REFERENCES procurement_supplier_return_response(id),
    dispatch_movement_id uuid NOT NULL REFERENCES stock_movement(id),
    source_movement_id uuid NOT NULL REFERENCES stock_movement(id),
    payable_journal_id uuid NOT NULL,
    inventory_account_id uuid NOT NULL,
    stock_item_id uuid NOT NULL,
    supplier_organization_id uuid NOT NULL REFERENCES organization(id),
    quantity numeric(20,6) NOT NULL CHECK (quantity>0),
    currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    FOREIGN KEY (organization_id,proposal_id) REFERENCES finance_supplier_claim_proposal(organization_id,id),
    FOREIGN KEY (organization_id,payable_journal_id) REFERENCES finance_ap_posted_journal(organization_id,id),
    FOREIGN KEY (organization_id,inventory_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY (stock_item_id,organization_id) REFERENCES stock_item(id,organization_id)
);
CREATE INDEX supplier_dispatch_loss_response ON finance_supplier_dispatch_loss_source(organization_id,response_id);
CREATE INDEX supplier_dispatch_loss_original_layer ON finance_supplier_dispatch_loss_source(organization_id,source_movement_id);
CREATE TRIGGER supplier_dispatch_loss_source_immutable BEFORE UPDATE OR DELETE ON finance_supplier_dispatch_loss_source
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_dispatch_loss_source_no_truncate BEFORE TRUNCATE ON finance_supplier_dispatch_loss_source
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE VIEW finance_supplier_dispatch_loss_posted AS
SELECT j.organization_id,j.id,j.proposal_id,j.approval_request_id,j.posted_at,p.period_id,p.account_id,p.amount,
    x.response_id,x.source_movement_id,x.dispatch_movement_id,x.payable_journal_id,x.inventory_account_id,
    x.stock_item_id,x.supplier_organization_id,x.quantity,x.currency
FROM finance_supplier_claim_posted j
JOIN finance_supplier_claim_proposal p ON p.organization_id=j.organization_id AND p.id=j.proposal_id AND p.action='DISPATCH_LOSS'
JOIN finance_supplier_dispatch_loss_source x ON x.organization_id=p.organization_id AND x.proposal_id=p.id;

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
     UNION ALL
     SELECT organization_id,source_movement_id,quantity,amount FROM finance_supplier_dispatch_loss_posted
  ) allocated GROUP BY organization_id,source_movement_id
 )
 SELECT x.*,coalesce(u.quantity,0) AS used_quantity,coalesce(u.amount,0) AS used_amount,
   x.quantity-coalesce(u.quantity,0) AS remaining_quantity,x.amount-coalesce(u.amount,0) AS remaining_amount
 FROM inputs x LEFT JOIN used u ON u.organization_id=x.organization_id AND u.source_movement_id=x.movement_id;

CREATE OR REPLACE VIEW finance_supplier_dispatch_credit_coverage AS
WITH settled AS (
    SELECT organization_id,dispatch_movement_id,quantity,carrying_amount,currency,inventory_account_id,source_movement_id,
        payable_journal_id,id,false AS replacement,false AS loss
    FROM finance_supplier_credit_posted
    UNION ALL
    SELECT organization_id,dispatch_movement_id,quantity,amount,currency,inventory_account_id,source_movement_id,
        root_journal_id,id,true,false
    FROM finance_supplier_replacement_cost_current
    UNION ALL
    SELECT organization_id,dispatch_movement_id,quantity,amount,currency,inventory_account_id,source_movement_id,
        payable_journal_id,id,false,true FROM finance_supplier_dispatch_loss_posted
)
SELECT x.organization_id,x.dispatch_movement_id,sum(x.quantity) AS quantity,sum(x.carrying_amount) AS amount,
    min(x.currency) AS currency,(array_agg(x.inventory_account_id ORDER BY x.id))[1] AS inventory_account_id,
    (array_agg(x.source_movement_id ORDER BY x.id))[1] AS source_movement_id,
    (array_agg(x.payable_journal_id ORDER BY x.id))[1] AS payable_journal_id,
    min(b.invoice_number) AS source_reference,bool_or(x.replacement) AS has_replacement,
    bool_or(x.loss) AS has_loss,bool_and(x.loss) AS only_loss
FROM settled x
JOIN finance_stock_ap_acquisition_basis b ON b.organization_id=x.organization_id AND b.movement_id=x.source_movement_id
JOIN stock_movement m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
GROUP BY x.organization_id,x.dispatch_movement_id,m.quantity
HAVING sum(x.quantity)=m.quantity AND count(DISTINCT x.currency)=1 AND count(DISTINCT x.source_movement_id)=1;

CREATE OR REPLACE VIEW finance_stock_full_cost_coverage AS
 SELECT b.organization_id,b.movement_id,b.stock_item_id,b.item_code,b.item_name,b.movement_type,b.quantity,b.unit_code,
   b.occurred_at,b.recorded_at,b.project_id,b.site_id,b.work_order_id,b.from_location_code,b.to_location_code,b.purchase_order_id,
   CASE WHEN credit.only_loss THEN 'SUPPLIER_DISPATCH_LOSS_POSTED'
        WHEN credit.has_replacement OR credit.has_loss THEN 'SUPPLIER_RETURN_COST_SETTLED'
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
       'SUPPLIER_RETURN_COST_SETTLED','SUPPLIER_REPLACEMENT_COST_TRANSFERRED','SUPPLIER_DISPATCH_LOSS_POSTED')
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

CREATE VIEW finance_supplier_dispatch_loss_candidate AS
SELECT r.organization_id,r.id AS response_id,r.supplier_organization_id,r.document_reference AS supplier_reference,
    r.recorded_at AS refused_at,m.id AS dispatch_movement_id,m.occurred_at AS dispatched_at,m.stock_item_id,
    i.name AS item_name,m.unit_code,original.id AS source_movement_id,b.journal_id AS payable_journal_id,
    b.inventory_account_id,b.currency,b.posted_at AS acquisition_posted_at,r.quantity,expense.amount
FROM procurement_supplier_return_response r
JOIN procurement_supplier_return_dispatch d ON d.organization_id=r.organization_id AND d.id=r.dispatch_id
JOIN procurement_supplier_return_claim claim ON claim.organization_id=d.organization_id AND claim.id=d.claim_id
JOIN stock_movement m ON m.organization_id=d.organization_id AND m.supplier_return_dispatch_id=d.id
    AND m.movement_type='SUPPLIER_RETURN' AND m.quantity=claim.quantity
JOIN stock_item i ON i.organization_id=m.organization_id AND i.id=m.stock_item_id AND NOT i.serialized AND NOT i.lot_tracked
JOIN stock_movement original ON original.organization_id=claim.organization_id AND original.receiving_line_id=claim.receiving_line_id
    AND original.movement_type='RECEIVE' AND original.stock_item_id=m.stock_item_id
    AND original.unit_code=m.unit_code AND original.to_storage_location_id=m.from_storage_location_id
JOIN finance_stock_ap_acquisition_basis b ON b.organization_id=original.organization_id AND b.movement_id=original.id
JOIN finance_stock_cost_input_layer l ON l.organization_id=b.organization_id AND l.movement_id=b.movement_id
    AND l.root_movement_id=b.movement_id AND l.root_journal_id=b.journal_id AND l.remaining_quantity>=r.quantity
JOIN finance_gl_account inv ON inv.organization_id=b.organization_id AND inv.id=b.inventory_account_id
    AND inv.state='APPROVED' AND inv.account_kind='INVENTORY_ASSET' AND (inv.currency IS NULL OR inv.currency=b.currency)
CROSS JOIN LATERAL (SELECT finance_stock_acquisition_share(l.amount,l.used_quantity,l.used_quantity+r.quantity,l.quantity) AS amount) expense
WHERE r.response_kind='REFUSED' AND r.recorded_at>=m.recorded_at
 AND (original.recorded_at,original.id)<(m.recorded_at,m.id) AND original.occurred_at<=m.occurred_at
 AND expense.amount>0 AND expense.amount<=l.remaining_amount
 AND NOT EXISTS (SELECT 1 FROM finance_supplier_dispatch_loss_posted p WHERE p.organization_id=r.organization_id AND p.response_id=r.id)
 AND NOT EXISTS (
   SELECT 1 FROM finance_stock_cost_flow f JOIN stock_movement later ON later.organization_id=f.organization_id AND later.id=f.movement_id
   LEFT JOIN finance_supplier_replacement_source replacement ON replacement.organization_id=f.organization_id AND replacement.movement_id=f.movement_id
   WHERE f.organization_id=m.organization_id AND f.source_movement_id=original.id
     AND (coalesce(replacement.dispatch_recorded_at,later.recorded_at),coalesce(replacement.dispatch_movement_id,later.id))>(m.recorded_at,m.id))
 AND NOT EXISTS (
   SELECT 1 FROM finance_supplier_credit_posted c JOIN stock_movement later ON later.organization_id=c.organization_id AND later.id=c.dispatch_movement_id
   WHERE c.organization_id=m.organization_id AND c.source_movement_id=original.id AND (later.recorded_at,later.id)>(m.recorded_at,m.id))
 AND NOT EXISTS (
   SELECT 1 FROM finance_supplier_dispatch_loss_posted c JOIN stock_movement later ON later.organization_id=c.organization_id AND later.id=c.dispatch_movement_id
   WHERE c.organization_id=m.organization_id AND c.source_movement_id=original.id AND (later.recorded_at,later.id)>(m.recorded_at,m.id))
 AND NOT EXISTS (
   SELECT 1 FROM finance_stock_cost_pool_event e
   WHERE e.organization_id=m.organization_id AND e.stock_item_id=m.stock_item_id AND e.unit_code=m.unit_code
     AND e.pool_kind='LOCATION' AND e.pool_id=m.from_storage_location_id
     AND (e.recorded_at,e.movement_id)<(m.recorded_at,m.id)
     AND (e.occurred_at>m.occurred_at OR NOT EXISTS (SELECT 1 FROM finance_stock_cost_resolved_movement s
        WHERE s.organization_id=e.organization_id AND s.movement_id=e.movement_id)));

CREATE VIEW finance_supplier_dispatch_loss_ready AS
SELECT p.organization_id,p.id AS proposal_id,p.period_id,p.document_on,x.stock_item_id,x.payable_journal_id,
    c.refused_at AS opened_at,c.acquisition_posted_at
FROM finance_supplier_claim_proposal p
JOIN finance_supplier_dispatch_loss_source x ON x.organization_id=p.organization_id AND x.proposal_id=p.id
JOIN finance_supplier_dispatch_loss_candidate c ON c.organization_id=x.organization_id AND c.response_id=x.response_id
    AND (c.dispatch_movement_id,c.source_movement_id,c.payable_journal_id,c.inventory_account_id,c.stock_item_id,
         c.supplier_organization_id,c.quantity,c.currency,c.amount)
      = (x.dispatch_movement_id,x.source_movement_id,x.payable_journal_id,x.inventory_account_id,x.stock_item_id,
         x.supplier_organization_id,x.quantity,x.currency,p.amount)
JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id AND f.state='OPEN'
JOIN finance_gl_account a ON a.organization_id=p.organization_id AND a.id=p.account_id AND a.state='APPROVED'
    AND a.account_kind='EXPENSE' AND (a.currency IS NULL OR a.currency=c.currency)
WHERE p.action='DISPATCH_LOSS'
    AND (c.dispatched_at AT TIME ZONE 'UTC')::date BETWEEN f.date_start AND f.date_end
    AND p.document_on BETWEEN f.date_start AND f.date_end
    AND p.document_on >= (c.refused_at AT TIME ZONE 'UTC')::date
    AND p.document_on >= (c.acquisition_posted_at AT TIME ZONE 'UTC')::date
    AND NOT EXISTS (SELECT 1 FROM finance_gl_period_close closed WHERE closed.organization_id=f.organization_id AND closed.period_id=f.id);

CREATE VIEW finance_supplier_claim_reviewable AS
SELECT organization_id,proposal_id,period_id,document_on FROM finance_supplier_claim_basis
UNION ALL SELECT organization_id,proposal_id,period_id,document_on FROM finance_supplier_dispatch_loss_ready;

CREATE OR REPLACE FUNCTION guard_supplier_claim_posting() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_supplier_claim_proposal;
        fiscal finance_gl_period;
        payable uuid;
        basis finance_supplier_claim_basis;
        loss finance_supplier_dispatch_loss_source;
        opened timestamptz;
BEGIN
    SELECT * INTO STRICT p FROM finance_supplier_claim_proposal WHERE organization_id=NEW.organization_id AND id=NEW.proposal_id;
    IF p.action='DISPATCH_LOSS' THEN
        SELECT * INTO loss FROM finance_supplier_dispatch_loss_source WHERE organization_id=p.organization_id AND proposal_id=p.id;
        payable:=loss.payable_journal_id;
    ELSE
        SELECT r.payable_journal_id INTO payable FROM finance_supplier_credit_adjustment_journal r
        WHERE r.organization_id=p.organization_id AND r.id=p.reversal_id AND r.action='REVERSE';
    END IF;
    IF payable IS NULL THEN RAISE EXCEPTION 'Exact dispatch clearing journal required' USING ERRCODE='23514'; END IF;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=p.organization_id AND id=payable FOR UPDATE;
    IF p.action='DISPATCH_LOSS' THEN
        PERFORM 1 FROM stock_item WHERE organization_id=p.organization_id AND id=loss.stock_item_id FOR NO KEY UPDATE;
    END IF;
    IF p.bank_line_id IS NOT NULL THEN
        PERFORM 1 FROM finance_bank_statement_intake_line WHERE organization_id=p.organization_id AND id=p.bank_line_id FOR UPDATE;
    END IF;
    SELECT * INTO STRICT fiscal FROM finance_gl_period WHERE organization_id=p.organization_id AND id=p.period_id FOR UPDATE;
    IF p.action='DISPATCH_LOSS' THEN
        SELECT greatest(x.opened_at,x.acquisition_posted_at) INTO opened FROM finance_supplier_dispatch_loss_ready x
            WHERE x.organization_id=p.organization_id AND x.proposal_id=p.id;
    ELSE
        SELECT * INTO basis FROM finance_supplier_claim_basis WHERE organization_id=p.organization_id AND proposal_id=p.id;
        opened:=basis.opened_at;
    END IF;
    IF opened IS NULL OR p.prepared_at>NEW.posted_at OR opened>NEW.posted_at
        OR (p.action='VOID_REFUND' AND NOT EXISTS (
            SELECT 1 FROM finance_supplier_refund_correction_source o
            WHERE o.organization_id=p.organization_id AND o.original_refund_id=p.original_refund_id AND o.posted_at<=NEW.posted_at))
        OR (NEW.posted_at AT TIME ZONE 'UTC')::date NOT BETWEEN fiscal.date_start AND fiscal.date_end
        OR p.document_on>(NEW.posted_at AT TIME ZONE 'UTC')::date
    THEN RAISE EXCEPTION 'Current claim balance, bank credit and open fiscal period required' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request ar JOIN approval_decision d ON d.approval_request_id=ar.id
        JOIN approval_authority_binding b ON b.organization_id=p.organization_id AND b.id=p.reviewer_binding_id
            AND b.principal_user_id=d.actor_user_id AND b.version=p.reviewer_binding_version
        JOIN approval_policy_version pv ON pv.organization_id=p.organization_id AND pv.policy_key=ar.policy_key
            AND pv.version_number=p.policy_version
        WHERE ar.id=NEW.approval_request_id AND ar.organization_id=p.organization_id AND ar.subject_id=p.id
            AND ar.subject_type='FINANCE_SUPPLIER_COMMERCIAL_CLAIM' AND ar.policy_key='FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEW'
            AND ar.subject_version=1 AND ar.policy_version=p.policy_version AND ar.requester_user_id=p.prepared_by
            AND ar.state='APPROVED' AND ar.completed_at<=NEW.posted_at AND d.decided_at<=NEW.posted_at
            AND d.decision='APPROVE' AND d.subject_version=1
            AND d.actor_user_id<>p.prepared_by AND NEW.posted_by NOT IN (p.prepared_by,d.actor_user_id)
            AND pv.lifecycle_state='ACTIVE' AND pv.approval_required AND pv.step_mode='SINGLE'
            AND pv.authority_key='FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEWER'
            AND pv.effective_from<=NEW.posted_at AND (pv.effective_to IS NULL OR pv.effective_to>NEW.posted_at)
            AND b.active AND b.authority_key=pv.authority_key AND b.principal_type='USER'
            AND b.effective_from<=NEW.posted_at AND (b.effective_to IS NULL OR b.effective_to>NEW.posted_at)
    ) THEN RAISE EXCEPTION 'Current independent supplier claim approval required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE VIEW finance_supplier_claim_journal AS
SELECT j.*,p.reversal_id,p.action,p.period_id,p.account_id,p.bank_line_id,p.amount,p.document_reference,p.document_on,
       p.reason,r.credit_id,r.payable_journal_id,r.currency,r.account_id AS clearing_account_id,
       c.supplier_organization_id,
       CASE p.action WHEN 'RECOGNIZE' THEN r.account_id WHEN 'VOID_REFUND' THEN refund.account_id
            ELSE recognition.account_id END AS credit_account_id,p.original_refund_id
FROM finance_supplier_claim_posted j
JOIN finance_supplier_claim_proposal p ON p.organization_id=j.organization_id AND p.id=j.proposal_id
JOIN finance_supplier_credit_adjustment_journal r ON r.organization_id=p.organization_id AND r.id=p.reversal_id AND r.action='REVERSE'
JOIN finance_supplier_credit_posted x ON x.organization_id=r.organization_id AND x.id=r.credit_id
JOIN finance_supplier_credit_note_intake c ON c.organization_id=x.organization_id AND c.id=x.note_id
LEFT JOIN finance_supplier_claim_posted original ON original.organization_id=p.organization_id AND original.id=p.original_refund_id
LEFT JOIN finance_supplier_claim_proposal refund ON refund.organization_id=original.organization_id AND refund.id=original.proposal_id
LEFT JOIN LATERAL (
    SELECT rp.account_id FROM finance_supplier_claim_proposal rp
    JOIN finance_supplier_claim_posted rj ON rj.organization_id=rp.organization_id AND rj.proposal_id=rp.id
    WHERE rp.organization_id=p.organization_id AND rp.reversal_id=p.reversal_id AND rp.action='RECOGNIZE' AND p.action<>'RECOGNIZE'
) recognition ON true
UNION ALL
SELECT j.id,j.organization_id,j.operation_id,j.proposal_id,j.approval_request_id,j.posted_by,j.posted_at,j.correlation_id,
       NULL::uuid,p.action,p.period_id,p.account_id,NULL::uuid,p.amount,p.document_reference,p.document_on,p.reason,
       NULL::uuid,x.payable_journal_id,x.currency,NULL::uuid,x.supplier_organization_id,x.inventory_account_id,NULL::uuid
FROM finance_supplier_claim_posted j
JOIN finance_supplier_claim_proposal p ON p.organization_id=j.organization_id AND p.id=j.proposal_id AND p.action='DISPATCH_LOSS'
JOIN finance_supplier_dispatch_loss_source x ON x.organization_id=p.organization_id AND x.proposal_id=p.id;

CREATE FUNCTION guard_dispatch_loss_ap_reversal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.original_journal_id FOR UPDATE;
    IF EXISTS (SELECT 1 FROM finance_supplier_dispatch_loss_posted j
      WHERE j.organization_id=NEW.organization_id AND j.payable_journal_id=NEW.original_journal_id)
    THEN RAISE EXCEPTION 'Resolve posted supplier dispatch losses before reversing the original inventory acquisition' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END; $$;
CREATE TRIGGER supplier_dispatch_loss_ap_reversal_guard BEFORE INSERT ON finance_ap_journal_reversal
    FOR EACH ROW EXECUTE FUNCTION guard_dispatch_loss_ap_reversal();

CREATE OR REPLACE VIEW finance_supplier_replacement_cost_candidate AS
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
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_dispatch_loss_posted loss
      JOIN stock_movement m ON m.organization_id=loss.organization_id AND m.id=loss.dispatch_movement_id
      WHERE loss.organization_id=s.organization_id AND loss.source_movement_id=s.source_movement_id
        AND (m.recorded_at,m.id)>(s.dispatch_recorded_at,s.dispatch_movement_id))
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_pool_event earlier
      WHERE earlier.organization_id=s.organization_id AND earlier.stock_item_id=s.stock_item_id AND earlier.unit_code=s.unit_code
        AND earlier.pool_kind='LOCATION' AND earlier.pool_id=s.location_id
        AND (earlier.recorded_at,earlier.movement_id)<(s.dispatch_recorded_at,s.dispatch_movement_id)
        AND (earlier.occurred_at>s.dispatched_at OR NOT EXISTS(SELECT 1 FROM finance_stock_cost_resolved_movement r
            WHERE r.organization_id=earlier.organization_id AND r.movement_id=earlier.movement_id)));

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
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_dispatch_loss_posted loss
      JOIN stock_movement m ON m.organization_id=loss.organization_id AND m.id=loss.dispatch_movement_id
      WHERE loss.organization_id=n.organization_id AND loss.source_movement_id=received.id
        AND (m.recorded_at,m.id)>(dispatch.recorded_at,dispatch.id))
  AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_pool_event a
      WHERE a.organization_id=n.organization_id AND a.stock_item_id=dispatch.stock_item_id AND a.pool_kind='LOCATION'
        AND a.pool_id=dispatch.from_storage_location_id AND (a.recorded_at,a.movement_id)<(dispatch.recorded_at,dispatch.id)
        AND NOT EXISTS(SELECT 1 FROM finance_stock_cost_resolved_movement v WHERE v.organization_id=a.organization_id AND v.movement_id=a.movement_id))
  AND NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted x WHERE x.note_id=n.id);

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
    AND NOT EXISTS(SELECT 1 FROM finance_supplier_dispatch_loss_posted loss
       JOIN stock_movement m ON m.organization_id=loss.organization_id AND m.id=loss.dispatch_movement_id
       WHERE loss.organization_id=t.organization_id AND loss.source_movement_id=l.movement_id
          AND (m.recorded_at,m.id)>(t.recorded_at,t.id))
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
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_PAYMENT_RETURN',r.id,r.proposal_id,r.approval_request_id,r.original_payment_journal_id,
     r.bank_statement_line_id,r.bank_account_id,r.payable_account_id,r.amount,r.currency,r.correction_of)
 FROM finance_supplier_payment_return_posted r WHERE r.organization_id=p.organization_id AND r.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_CREDIT_ADJUSTMENT',j.id,j.proposal_id,j.approval_request_id,j.credit_id,j.action,
    j.account_id,j.clearing_account_id,j.payable_account_id,j.tax_account_id,j.carrying_amount,j.tax_amount,j.currency)
 FROM finance_supplier_credit_adjustment_journal j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 UNION ALL
 SELECT concat_ws(':','SUPPLIER_COMMERCIAL_CLAIM',j.id,j.proposal_id,j.reversal_id,j.approval_request_id,j.action,
    j.account_id,j.credit_account_id,j.bank_line_id,j.currency,j.amount,j.original_refund_id,
    loss.response_id,loss.dispatch_movement_id,loss.source_movement_id,loss.payable_journal_id,loss.quantity)
 FROM finance_supplier_claim_journal j LEFT JOIN finance_supplier_dispatch_loss_posted loss
   ON loss.organization_id=j.organization_id AND loss.id=j.id
 WHERE j.organization_id=p.organization_id AND j.period_id=p.id
 ) x
) e;

CREATE OR REPLACE FUNCTION finance_period_supplier_settlement_evidence(target_org uuid,target_period uuid,observed_at timestamptz)
RETURNS TABLE(source_count bigint,exception_count bigint,fingerprint text)
LANGUAGE sql STABLE AS $$
WITH scope AS (
    SELECT p.organization_id,p.id,p.date_start,(p.date_end+1)::timestamp AT TIME ZONE 'UTC' AS cutoff
    FROM finance_gl_period p WHERE p.organization_id=target_org AND p.id=target_period
), periods AS (
    SELECT p.id FROM finance_gl_period p JOIN scope s ON s.organization_id=p.organization_id
    WHERE p.id=s.id OR p.date_end<s.date_start
), credit_facts AS (
    SELECT jsonb_build_array('CREDIT',x.id,x.note_id,x.approval_request_id,x.payable_journal_id,
        x.period_id,x.dispatch_movement_id,x.source_movement_id,x.quantity,x.currency,x.carrying_amount,x.tax_amount,
        r.evidence_id,r.evidence_sha256,x.payable_account_id,x.inventory_account_id,x.tax_account_id)::text AS fact,
        n.id IS NULL OR m.id IS NULL OR e.id IS NULL OR a.id IS NULL
          OR n.net_amount<>x.carrying_amount OR n.tax_amount<>x.tax_amount OR integrity.journal_id IS NULL
          OR integrity.line_count<>CASE WHEN x.tax_amount=0 THEN 2 ELSE 3 END OR integrity.invalid_line_count<>0
          OR integrity.debit<>x.carrying_amount+x.tax_amount OR integrity.credit<>x.carrying_amount+x.tax_amount AS exception
    FROM finance_supplier_credit_posted x JOIN periods p ON p.id=x.period_id
    LEFT JOIN finance_supplier_credit_note_intake n ON n.organization_id=x.organization_id AND n.id=x.note_id
        AND n.payable_journal_id=x.payable_journal_id AND n.currency=x.currency AND n.quantity=x.quantity
    LEFT JOIN finance_supplier_credit_note_review r ON r.organization_id=n.organization_id AND r.credit_note_id=n.id
    LEFT JOIN evidence e ON e.organization_id=r.organization_id AND e.id=r.evidence_id AND e.sha256=r.evidence_sha256
        AND e.target_id=n.id AND e.target_type='FINANCE_SUPPLIER_CREDIT_NOTE_PDF'
    LEFT JOIN approval_request a ON a.organization_id=x.organization_id AND a.id=x.approval_request_id AND a.state='APPROVED'
        AND a.subject_type='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW' AND a.subject_id=r.id AND a.subject_version=r.subject_version
    LEFT JOIN stock_movement m ON m.organization_id=x.organization_id AND m.id=x.dispatch_movement_id
        AND m.stock_item_id=x.stock_item_id AND m.movement_type='SUPPLIER_RETURN'
    LEFT JOIN finance_gl_period_journal_integrity integrity ON integrity.organization_id=x.organization_id
        AND integrity.period_id=x.period_id AND integrity.journal_family='SUPPLIER_CREDIT' AND integrity.journal_id=x.id
    WHERE x.organization_id=target_org AND x.posted_at<=observed_at
), bank_facts AS (
    SELECT (jsonb_build_array('BANK_RETURN',x.id,x.proposal_id,x.approval_request_id,x.payable_journal_id,
        x.original_payment_journal_id,x.period_id,x.bank_statement_line_id,p.bank_line_fingerprint,
        x.amount,x.currency,x.bank_account_id,x.payable_account_id) ||
        CASE WHEN x.correction_of IS NULL THEN '[]'::jsonb ELSE jsonb_build_array(x.correction_of) END)::text AS fact,
        p.id IS NULL OR a.id IS NULL OR credit.id IS NULL OR debit.id IS NULL
          OR NOT EXISTS(SELECT 1 FROM finance_bank_committed_usage usage WHERE usage.organization_id=x.organization_id
              AND usage.bank_statement_line_id=x.bank_statement_line_id AND usage.amount=CASE WHEN x.correction_of IS NULL THEN x.amount ELSE -x.amount END)
          OR integrity.journal_id IS NULL OR integrity.line_count<>2 OR integrity.invalid_line_count<>0
          OR integrity.debit<>x.amount OR integrity.credit<>x.amount AS exception
    FROM finance_supplier_payment_return_posted x JOIN periods period ON period.id=x.period_id
    LEFT JOIN finance_supplier_payment_return_proposal p ON p.organization_id=x.organization_id AND p.id=x.proposal_id
        AND p.bank_statement_line_id=x.bank_statement_line_id AND p.amount=x.amount
        AND p.correction_of IS NOT DISTINCT FROM x.correction_of
    LEFT JOIN approval_request a ON a.organization_id=x.organization_id AND a.id=x.approval_request_id AND a.state='APPROVED'
        AND a.subject_type='FINANCE_SUPPLIER_PAYMENT_RETURN' AND a.subject_id=p.id AND a.subject_version=p.subject_version
    LEFT JOIN finance_bank_statement_intake_line credit ON credit.organization_id=x.organization_id AND credit.id=x.bank_statement_line_id
        AND credit.original_line_sha256=p.bank_line_fingerprint AND credit.flow='CREDIT' AND credit.currency=x.currency AND credit.amount>=x.amount
    LEFT JOIN finance_settlement_gl_journal debit ON debit.organization_id=x.organization_id AND debit.id=x.original_payment_journal_id
        AND debit.source_type='BANK_ALLOCATION' AND debit.source_kind='AP' AND debit.source_journal_id=x.payable_journal_id
        AND debit.amount>=x.amount AND debit.currency=x.currency AND debit.credit_account_id=x.bank_account_id AND debit.debit_account_id=x.payable_account_id
    LEFT JOIN finance_gl_period_journal_integrity integrity ON integrity.organization_id=x.organization_id
        AND integrity.period_id=x.period_id AND integrity.journal_family='SUPPLIER_PAYMENT_RETURN' AND integrity.journal_id=x.id
    WHERE x.organization_id=target_org AND x.posted_at<=observed_at
), replacement_facts AS (
    SELECT jsonb_build_array('REPLACEMENT',f.id,f.movement_id,s.dispatch_movement_id,f.source_movement_id,
        f.root_journal_id,f.quantity,f.amount,f.currency,f.inventory_account_id,f.authorization_reference)::text AS fact,
        current.id IS NULL OR NOT EXISTS(SELECT 1 FROM finance_ap_posted_journal x JOIN periods p ON p.id=x.fiscal_period_id
            WHERE x.organization_id=f.organization_id AND x.id=f.root_journal_id AND x.posted_at<=observed_at) AS exception
    FROM finance_stock_cost_flow f JOIN finance_supplier_replacement_source s
        ON s.organization_id=f.organization_id AND s.movement_id=f.movement_id
    LEFT JOIN finance_supplier_replacement_cost_current current ON current.organization_id=f.organization_id AND current.id=f.id
    CROSS JOIN scope
    WHERE f.organization_id=target_org AND s.occurred_at<scope.cutoff AND f.recorded_at<=observed_at
), adjustment_facts AS (
    SELECT jsonb_build_array('CREDIT_ADJUSTMENT',j.id,j.proposal_id,j.approval_request_id,j.credit_id,j.period_id,j.action,
        j.account_id,j.clearing_account_id,j.payable_account_id,j.tax_account_id,j.carrying_amount,j.tax_amount,j.currency,
        j.document_reference,j.document_on)::text AS fact,
        a.id IS NULL OR i.journal_id IS NULL OR i.invalid_line_count<>0
          OR i.line_count<>CASE WHEN j.action='REVERSE' AND j.tax_amount>0 THEN 3 ELSE 2 END
          OR i.debit<>j.carrying_amount+CASE WHEN j.action='REVERSE' THEN j.tax_amount ELSE 0 END
          OR i.credit<>i.debit AS exception
    FROM finance_supplier_credit_adjustment_journal j JOIN periods period ON period.id=j.period_id
    JOIN finance_supplier_credit_adjustment_proposal p ON p.organization_id=j.organization_id AND p.id=j.proposal_id
    LEFT JOIN approval_request a ON a.organization_id=j.organization_id AND a.id=j.approval_request_id
        AND a.subject_type='FINANCE_SUPPLIER_CREDIT_ADJUSTMENT' AND a.subject_id=p.id
        AND a.subject_version=p.subject_version AND a.state='APPROVED'
    LEFT JOIN finance_gl_period_journal_integrity i ON i.organization_id=j.organization_id
        AND i.period_id=j.period_id AND i.journal_family='SUPPLIER_CREDIT_ADJUSTMENT' AND i.journal_id=j.id
    WHERE j.organization_id=target_org AND j.posted_at<=observed_at
), commercial_facts AS (
    SELECT (jsonb_build_array('COMMERCIAL_CLAIM',j.id,j.reversal_id,j.approval_request_id,j.action,j.document_reference,
        j.document_on,j.account_id,j.credit_account_id,j.currency,j.amount,j.period_id,j.bank_line_id,b.original_line_sha256)
        || CASE WHEN j.original_refund_id IS NULL THEN '[]'::jsonb ELSE jsonb_build_array(j.original_refund_id) END
        || CASE WHEN loss.id IS NULL THEN '[]'::jsonb ELSE jsonb_build_array(loss.response_id,
            loss.dispatch_movement_id,loss.source_movement_id,loss.payable_journal_id,loss.quantity) END)::text AS fact,
        a.id IS NULL OR i.journal_id IS NULL OR i.line_count<>2 OR i.invalid_line_count<>0
          OR i.debit<>j.amount OR i.credit<>j.amount
          OR (j.action='DISPATCH_LOSS' AND (loss.id IS NULL OR dispatch.id IS NULL OR response.id IS NULL))
          OR (j.action IN ('REFUND','VOID_REFUND') AND (b.id IS NULL OR b.flow<>'CREDIT' OR b.currency<>j.currency OR b.amount<j.amount)) AS exception
    FROM finance_supplier_claim_journal j JOIN periods period ON period.id=j.period_id
    LEFT JOIN finance_supplier_dispatch_loss_posted loss ON loss.organization_id=j.organization_id AND loss.id=j.id
    LEFT JOIN stock_movement dispatch ON dispatch.organization_id=loss.organization_id AND dispatch.id=loss.dispatch_movement_id
        AND dispatch.stock_item_id=loss.stock_item_id AND dispatch.movement_type='SUPPLIER_RETURN'
    LEFT JOIN procurement_supplier_return_response response ON response.organization_id=loss.organization_id AND response.id=loss.response_id
        AND response.response_kind='REFUSED' AND response.quantity=loss.quantity
        AND response.supplier_organization_id=loss.supplier_organization_id
    LEFT JOIN approval_request a ON a.organization_id=j.organization_id AND a.id=j.approval_request_id
        AND a.subject_type='FINANCE_SUPPLIER_COMMERCIAL_CLAIM' AND a.subject_id=j.proposal_id AND a.state='APPROVED'
    LEFT JOIN finance_gl_period_journal_integrity i ON i.organization_id=j.organization_id
        AND i.period_id=j.period_id AND i.journal_family='SUPPLIER_COMMERCIAL_CLAIM' AND i.journal_id=j.id
    LEFT JOIN finance_bank_statement_intake_line b ON b.organization_id=j.organization_id AND b.id=j.bank_line_id
    WHERE j.organization_id=target_org AND j.posted_at<=observed_at
), facts AS (
    SELECT * FROM credit_facts UNION ALL SELECT * FROM bank_facts UNION ALL SELECT * FROM replacement_facts UNION ALL SELECT * FROM adjustment_facts UNION ALL SELECT * FROM commercial_facts
)
SELECT count(fact),count(*) FILTER(WHERE exception),
    encode(sha256(convert_to(coalesce(string_agg(fact,E'\n' ORDER BY fact COLLATE "C"),''),'UTF8')),'hex')
FROM scope LEFT JOIN facts ON true GROUP BY scope.id
$$;
