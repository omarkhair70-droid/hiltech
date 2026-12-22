-- V0159: separately reviewed, source-bound stocktake financial journal.
-- No physical stock or treasury movement. OTHER_INCOME is not sales.
ALTER TABLE finance_gl_account DROP CONSTRAINT finance_gl_account_account_kind_check;
ALTER TABLE finance_gl_account ADD CONSTRAINT finance_gl_account_account_kind_check CHECK(account_kind IN(
 'SUPPLIER_PAYABLE','EXPENSE','INVENTORY_ASSET','FIXED_ASSET','TAX_RECOVERABLE',
 'OTHER_ASSET','CUSTOMER_RECEIVABLE','SALES_REVENUE','TAX_PAYABLE','BANK_ASSET','CASH_ASSET',
 'EMPLOYEE_ADVANCE_ASSET','EMPLOYEE_IMPREST_ASSET','PAYROLL_EXPENSE','PAYROLL_PAYABLE','PAYROLL_DEDUCTION_PAYABLE','EQUITY','OTHER_LIABILITY','OTHER_INCOME'));
CREATE TABLE finance_stocktake_posting_proposal (
 id uuid PRIMARY KEY,operation_id uuid NOT NULL UNIQUE,
 organization_id uuid NOT NULL REFERENCES organization(id) ON DELETE RESTRICT,
 adjustment_id uuid NOT NULL UNIQUE REFERENCES inventory_adjustment_request(id) ON DELETE RESTRICT,
 movement_id uuid NOT NULL UNIQUE REFERENCES stock_movement(id) ON DELETE RESTRICT,
 cost_flow_id uuid UNIQUE REFERENCES finance_stock_cost_flow(id) ON DELETE RESTRICT,
 delta_quantity numeric(20,6) NOT NULL CHECK(delta_quantity<>0),
 amount numeric(24,6) NOT NULL CHECK(amount>0),
 currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
 period_id uuid NOT NULL,inventory_account_id uuid NOT NULL,counterpart_account_id uuid NOT NULL,
 valuation_reference varchar(240) NOT NULL CHECK(length(btrim(valuation_reference)) BETWEEN 8 AND 240),
 treatment_reference varchar(240) NOT NULL CHECK(length(btrim(treatment_reference)) BETWEEN 8 AND 240),
 evidence_id uuid UNIQUE REFERENCES evidence(id) ON DELETE RESTRICT,
 evidence_sha256 char(64) CHECK(evidence_sha256 ~ '^[a-f0-9]{64}$'),
 subject_version bigint NOT NULL CHECK(subject_version>0),
 policy_key varchar(80) NOT NULL CHECK(policy_key ~ '^[A-Z][A-Z0-9_]{2,79}$'),
 policy_version integer NOT NULL CHECK(policy_version>0),
 prepared_by_user_id uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
 created_at timestamptz NOT NULL,
 FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id) ON DELETE RESTRICT,
 FOREIGN KEY(organization_id,inventory_account_id) REFERENCES finance_gl_account(organization_id,id) ON DELETE RESTRICT,
 FOREIGN KEY(organization_id,counterpart_account_id) REFERENCES finance_gl_account(organization_id,id) ON DELETE RESTRICT,
 CHECK(inventory_account_id<>counterpart_account_id),
 CHECK((delta_quantity<0 AND cost_flow_id IS NOT NULL AND evidence_id IS NULL AND evidence_sha256 IS NULL)
    OR (delta_quantity>0 AND cost_flow_id IS NULL AND evidence_id IS NOT NULL AND evidence_sha256 IS NOT NULL))
);
CREATE TRIGGER finance_stocktake_posting_proposal_immutable BEFORE UPDATE OR DELETE ON finance_stocktake_posting_proposal
 FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_stocktake_posting_proposal_no_truncate BEFORE TRUNCATE ON finance_stocktake_posting_proposal
 FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

-- Posted surplus is a cost root. No circular dependency on cost allocation.
CREATE VIEW finance_stocktake_posted_journal AS
 SELECT p.*,j.id AS journal_id,j.posted_at,j.posted_by_user_id
 FROM finance_stocktake_posting_proposal p JOIN finance_settlement_gl_journal j
 ON j.organization_id=p.organization_id AND j.source_type='STOCKTAKE_ADJUSTMENT' AND j.source_id=p.id;

CREATE OR REPLACE VIEW finance_stock_cost_root AS
 SELECT organization_id,movement_id,stock_item_id,quantity,unit_code,currency,carrying_amount,inventory_account_id,journal_id
 FROM finance_stock_movement_cost_coverage WHERE cost_state IN('OPENING_VALUED','PURCHASE_VALUED')
 UNION ALL
 SELECT p.organization_id,p.movement_id,a.stock_item_id,p.delta_quantity,a.unit_code,p.currency,
   p.amount,p.inventory_account_id,p.journal_id
 FROM finance_stocktake_posted_journal p JOIN finance_stocktake_applied_adjustment a
  ON a.organization_id=p.organization_id AND a.movement_id=p.movement_id
  AND a.adjustment_id=p.adjustment_id AND a.delta_quantity=p.delta_quantity
 WHERE p.delta_quantity>0;

CREATE VIEW finance_stocktake_posting_proposal_current AS
 SELECT p.*,a.stock_item_id,a.storage_location_id,a.approval_request_id AS physical_approval_id,
   a.expected_quantity,a.counted_quantity,a.unit_code,a.occurred_at,a.applied_at,
   i.item_code,i.name AS item_name,
   CASE WHEN p.delta_quantity<0 THEN p.counterpart_account_id ELSE p.inventory_account_id END AS debit_account_id,
   CASE WHEN p.delta_quantity<0 THEN p.inventory_account_id ELSE p.counterpart_account_id END AS credit_account_id
 FROM finance_stocktake_posting_proposal p
 JOIN finance_stocktake_applied_adjustment a ON a.organization_id=p.organization_id AND a.adjustment_id=p.adjustment_id
  AND a.movement_id=p.movement_id AND a.delta_quantity=p.delta_quantity
 JOIN stock_item i ON i.organization_id=a.organization_id AND i.id=a.stock_item_id
 JOIN finance_gl_account inv ON inv.organization_id=p.organization_id AND inv.id=p.inventory_account_id
  AND inv.state='APPROVED' AND inv.account_kind='INVENTORY_ASSET' AND (inv.currency IS NULL OR inv.currency=p.currency)
 JOIN finance_gl_account other ON other.organization_id=p.organization_id AND other.id=p.counterpart_account_id
  AND other.state='APPROVED' AND (other.currency IS NULL OR other.currency=p.currency)
  AND other.account_kind=(CASE WHEN p.delta_quantity<0 THEN 'EXPENSE' ELSE 'OTHER_INCOME' END)
 JOIN finance_gl_period period ON period.organization_id=p.organization_id AND period.id=p.period_id
  AND period.state='OPEN'
  AND (a.occurred_at AT TIME ZONE 'UTC')::date BETWEEN period.date_start AND period.date_end
  AND (p.created_at AT TIME ZONE 'UTC')::date BETWEEN period.date_start AND period.date_end
 LEFT JOIN finance_stock_cost_flow_current f ON f.organization_id=p.organization_id AND f.id=p.cost_flow_id
 WHERE p.created_at>=a.applied_at AND p.prepared_by_user_id<>a.applied_by
 AND NOT EXISTS(SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=p.organization_id AND c.period_id=p.period_id)
 AND ((p.delta_quantity<0 AND f.movement_id=p.movement_id AND f.quantity=abs(p.delta_quantity)
       AND f.amount=p.amount AND f.currency=p.currency AND f.inventory_account_id=p.inventory_account_id
       AND f.recorded_at<=p.created_at AND f.authorization_reference=p.valuation_reference)
   OR (p.delta_quantity>0 AND EXISTS(
      SELECT 1 FROM evidence e JOIN evidence_upload_session u ON u.evidence_id=e.id
      WHERE e.organization_id=p.organization_id AND e.id=p.evidence_id
        AND e.target_type='FINANCE_STOCKTAKE_VALUATION' AND e.target_id=p.adjustment_id
        AND e.sha256=p.evidence_sha256 AND e.storage_state='READY' AND u.state='READY'
        AND e.finalized_at IS NOT NULL AND e.finalized_at<=p.created_at AND u.finalized_at IS NOT NULL
        AND e.object_key_ref IS NOT NULL AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
        AND e.content_type IN('application/pdf','image/png','image/jpeg')
        AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY')));

CREATE FUNCTION finance_stocktake_proposal_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 PERFORM i.id FROM stock_item i JOIN finance_stocktake_applied_adjustment a
   ON a.organization_id=i.organization_id AND a.stock_item_id=i.id
  WHERE a.organization_id=NEW.organization_id AND a.adjustment_id=NEW.adjustment_id
 FOR NO KEY UPDATE OF i;
 IF NOT FOUND OR NEW.valuation_reference<>btrim(NEW.valuation_reference) OR NEW.valuation_reference ~ '[[:cntrl:]]'
   OR NEW.treatment_reference<>btrim(NEW.treatment_reference) OR NEW.treatment_reference ~ '[[:cntrl:]]'
   OR NOT EXISTS(SELECT 1 FROM finance_stocktake_posting_proposal_current p WHERE p.organization_id=NEW.organization_id AND p.id=NEW.id)
   OR NOT EXISTS(SELECT 1 FROM approval_policy_version v WHERE v.organization_id=NEW.organization_id
       AND v.policy_key=NEW.policy_key AND v.version_number=NEW.policy_version AND v.lifecycle_state='ACTIVE'
       AND v.approval_required AND v.step_mode='SINGLE' AND v.effective_from<=NEW.created_at
       AND (v.effective_to IS NULL OR v.effective_to>NEW.created_at))
   OR NOT EXISTS(SELECT 1 FROM organization_membership m JOIN user_identity u ON u.id=m.user_identity_id
       WHERE m.organization_id=NEW.organization_id AND u.id=NEW.prepared_by_user_id AND u.status='ACTIVE'
       AND m.state='ACTIVE' AND m.valid_from<=NEW.created_at AND (m.valid_until IS NULL OR m.valid_until>NEW.created_at))
 THEN RAISE EXCEPTION 'Exact stocktake cost or restricted valuation proof and active review policy required' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stocktake_proposal_guard AFTER INSERT ON finance_stocktake_posting_proposal
 FOR EACH ROW EXECUTE FUNCTION finance_stocktake_proposal_guard();

ALTER TABLE finance_settlement_gl_journal
 DROP CONSTRAINT finance_settlement_gl_journal_source_type_check,
 DROP CONSTRAINT finance_settlement_gl_journal_source_kind_check,
 DROP CONSTRAINT finance_settlement_gl_source_scope_check,
 ADD CONSTRAINT finance_settlement_gl_journal_source_type_check CHECK(source_type IN(
 'BANK_ALLOCATION','CASH_VOUCHER','BANK_VOID','EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE','EXPENSE_REIMBURSEMENT','PAYROLL_RECOVERY','PAYROLL_OPENING_PAYMENT','FINANCING_RECEIPT','FINANCING_REPAYMENT','STOCK_CONSUMPTION','STOCKTAKE_ADJUSTMENT')),
 ADD CONSTRAINT finance_settlement_gl_journal_source_kind_check CHECK(source_kind IN('AP','AR','EA','EI','ER','PR','PO','FC','FL','SC','ST')),
 ADD CONSTRAINT finance_settlement_gl_source_scope_check CHECK(
    (source_type IN('BANK_ALLOCATION','CASH_VOUCHER','BANK_VOID') AND source_kind IN('AP','AR')
       AND source_journal_id IS NOT NULL AND employee_funding_record_id IS NULL AND expense_claim_id IS NULL)
 OR (source_type IN('EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE') AND source_kind IN('EA','EI')
       AND source_journal_id IS NULL AND employee_funding_record_id IS NOT NULL AND expense_claim_id IS NULL)
 OR (source_type='EXPENSE_REIMBURSEMENT' AND source_kind='ER'
       AND source_journal_id IS NULL AND employee_funding_record_id IS NULL AND expense_claim_id IS NOT NULL)
 OR (((source_type='PAYROLL_RECOVERY' AND source_kind='PR') OR (source_type='PAYROLL_OPENING_PAYMENT' AND source_kind='PO'))
       AND source_journal_id IS NULL AND employee_funding_record_id IS NOT NULL AND expense_claim_id IS NULL)
 OR (((source_type='FINANCING_RECEIPT' AND source_kind IN('FC','FL')) OR (source_type='FINANCING_REPAYMENT' AND source_kind='FL')) AND source_journal_id IS NULL
       AND employee_funding_record_id IS NULL AND expense_claim_id IS NULL)
 OR (source_type='STOCKTAKE_ADJUSTMENT' AND source_kind='ST' AND source_journal_id IS NULL
       AND employee_funding_record_id IS NULL AND expense_claim_id IS NULL)
 OR (source_type='STOCK_CONSUMPTION' AND source_kind='SC' AND source_journal_id IS NULL
       AND employee_funding_record_id IS NULL AND expense_claim_id IS NULL));

CREATE OR REPLACE VIEW finance_settlement_gl_source_v2 AS
WITH funding AS (
 SELECT f.*,CASE WHEN f.draft_kind='EMPLOYEE_ADVANCE' THEN 'EA' ELSE 'EI' END AS custody_kind,
        CASE WHEN f.draft_kind='EMPLOYEE_ADVANCE' THEN 'EMPLOYEE_ADVANCE_ASSET' ELSE 'EMPLOYEE_IMPREST_ASSET' END AS custody_account_kind,
        p.display_name AS employee_name
 FROM finance_employee_custody_source f
 JOIN employee e ON e.id=f.employee_id AND e.organization_id=f.organization_id
 JOIN person p ON p.id=e.person_id
)
SELECT s.*,NULL::uuid AS employee_funding_record_id,NULL::uuid AS expense_claim_id,NULL::varchar AS required_debit_kind
 FROM finance_settlement_gl_source s
UNION ALL
SELECT f.organization_id,'EMPLOYEE_FUNDING',f.id,f.custody_kind,NULL::uuid,f.approval_request_id,
 f.amount,f.currency,f.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 f.employee_id,f.employee_name,NULL::uuid,NULL::uuid,g.id,f.id,NULL::uuid,f.custody_account_kind
FROM funding f
JOIN finance_bank_statement_intake_line b ON b.organization_id=f.organization_id AND b.id=f.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=f.currency AND g.state='APPROVED'
UNION ALL
SELECT r.organization_id,CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'IMPREST_EXPENSE' ELSE 'EMPLOYEE_RETURN' END,
 r.id,f.custody_kind,NULL::uuid,r.approval_request_id,r.amount,r.currency,r.recorded_at,
 CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'EVIDENCE' ELSE 'BANK' END,b.account_id,
 CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'Accepted custody receipts' ELSE a.bank_name || ' · ' || a.masked_account_reference END,
 r.employee_id,f.employee_name,NULL::uuid,g.id,coalesce(f.opening_control_account_id,j.debit_account_id),f.id,NULL::uuid,
 CASE WHEN r.action='IMPREST_RECEIPTS_ACCEPTED' THEN 'COST' ELSE NULL END
FROM finance_employee_settlement_record r
JOIN funding f ON f.organization_id=r.organization_id AND f.id=r.funding_record_id
LEFT JOIN finance_settlement_gl_journal j ON j.organization_id=f.organization_id AND j.source_type='EMPLOYEE_FUNDING' AND j.source_id=f.id
LEFT JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
LEFT JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
UNION ALL
SELECT r.organization_id,'EXPENSE_REIMBURSEMENT',r.id,'ER',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 r.employee_id,p.display_name,NULL::uuid,NULL::uuid,g.id,NULL::uuid,r.expense_draft_id,'COST'
FROM finance_expense_reimbursement_record r
JOIN employee e ON e.id=r.employee_id AND e.organization_id=r.organization_id
JOIN person p ON p.id=e.person_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
UNION ALL
SELECT r.organization_id,'PAYROLL_RECOVERY',r.id,'PR',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 r.employee_id,p.display_name,NULL::uuid,g.id,o.recovery_account_id,o.id,NULL::uuid,NULL::varchar
FROM finance_employee_settlement_record r
JOIN finance_payroll_recovery_obligation o ON o.organization_id=r.organization_id AND o.id=r.funding_record_id
JOIN employee e ON e.organization_id=r.organization_id AND e.id=r.employee_id JOIN person p ON p.id=e.person_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.action='PAYROLL_RECOVERY_CONFIRMED'
UNION ALL
SELECT r.organization_id,'PAYROLL_OPENING_PAYMENT',r.id,'PO',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 r.employee_id,p.display_name,NULL::uuid,o.control_account_id,g.id,o.id,NULL::uuid,NULL::varchar
FROM finance_employee_settlement_record r
JOIN finance_gl_opening_payroll_obligation o ON o.organization_id=r.organization_id AND o.id=r.funding_record_id
JOIN employee e ON e.organization_id=r.organization_id AND e.id=r.employee_id JOIN person p ON p.id=e.person_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.action='PAYROLL_OPENING_PAID'
UNION ALL
SELECT r.organization_id,'FINANCING_RECEIPT',r.id,
 CASE WHEN f.source_kind='OWNER_CAPITAL' THEN 'FC' ELSE 'FL' END,NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 f.id,f.funder_reference::varchar(160),NULL::uuid,g.id,f.control_account_id,NULL::uuid,NULL::uuid,NULL::varchar
FROM finance_financing_receipt_record r
JOIN finance_financing_source f ON f.organization_id=r.organization_id AND f.id=r.financing_source_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.movement_kind='RECEIPT'
UNION ALL
SELECT r.organization_id,'FINANCING_REPAYMENT',r.id,
 'FL',NULL::uuid,r.approval_request_id,
 r.amount,r.currency,r.recorded_at,'BANK',b.account_id,a.bank_name || ' · ' || a.masked_account_reference,
 f.id,f.funder_reference::varchar(160),NULL::uuid,f.control_account_id,g.id,NULL::uuid,NULL::uuid,NULL::varchar
FROM finance_financing_receipt_record r
JOIN finance_financing_source f ON f.organization_id=r.organization_id AND f.id=r.financing_source_id
JOIN finance_bank_statement_intake_line b ON b.organization_id=r.organization_id AND b.id=r.bank_statement_line_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id
LEFT JOIN finance_gl_account g ON g.organization_id=b.organization_id AND g.treasury_bank_account_id=b.account_id
 AND g.currency=r.currency AND g.state='APPROVED'
WHERE r.movement_kind='PRINCIPAL_REPAY' AND f.source_kind IN('OWNER_LOAN','EXTERNAL_LOAN')
UNION ALL
SELECT p.organization_id,'STOCK_CONSUMPTION',p.id,'SC',NULL::uuid,a.id,
 p.amount,p.currency,a.completed_at,'STOCK',NULL::uuid,
 ('Consumed stock · '||p.item_code)::text,p.project_id,p.item_name::varchar(160),NULL::uuid,
 p.expense_account_id,p.inventory_account_id,NULL::uuid,NULL::uuid,NULL::varchar
FROM finance_stock_consumption_proposal_current p
JOIN approval_request a ON a.organization_id=p.organization_id AND a.subject_type='FINANCE_STOCK_CONSUMPTION'
 AND a.subject_id=p.id AND a.subject_version=p.subject_version AND a.policy_key=p.policy_key
 AND a.policy_version=p.policy_version AND a.requester_user_id=p.prepared_by_user_id
 AND a.state='APPROVED' AND a.completed_at>=p.created_at
WHERE EXISTS(SELECT 1 FROM approval_decision d WHERE d.approval_request_id=a.id
 AND d.subject_version=a.subject_version AND d.decision='APPROVE' AND d.actor_user_id<>p.prepared_by_user_id)
UNION ALL
SELECT p.organization_id,'STOCKTAKE_ADJUSTMENT',p.id,'ST',NULL::uuid,a.id,
 p.amount,p.currency,a.completed_at,'STOCK',NULL::uuid,
 (CASE WHEN p.delta_quantity<0 THEN 'Stocktake shortage · ' ELSE 'Stocktake surplus · ' END||p.item_code)::text,
 p.adjustment_id,p.item_name::varchar(160),NULL::uuid,
 p.debit_account_id,p.credit_account_id,NULL::uuid,NULL::uuid,NULL::varchar
FROM finance_stocktake_posting_proposal_current p JOIN approval_request a
 ON a.organization_id=p.organization_id AND a.subject_type='FINANCE_STOCKTAKE_POSTING'
 AND a.subject_id=p.id AND a.subject_version=p.subject_version AND a.policy_key=p.policy_key
 AND a.policy_version=p.policy_version AND a.requester_user_id=p.prepared_by_user_id
 AND a.state='APPROVED' AND a.completed_at>=p.created_at
WHERE EXISTS(SELECT 1 FROM approval_decision d WHERE d.approval_request_id=a.id
 AND d.subject_version=a.subject_version AND d.decision='APPROVE' AND d.actor_user_id<>p.prepared_by_user_id);

CREATE FUNCTION finance_stocktake_posting_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_stocktake_posting_proposal_current%ROWTYPE;
BEGIN
 IF NEW.source_type<>'STOCKTAKE_ADJUSTMENT' THEN RETURN NEW; END IF;
 SELECT * INTO p FROM finance_stocktake_posting_proposal_current WHERE organization_id=NEW.organization_id AND id=NEW.source_id;
 IF NOT FOUND THEN RAISE EXCEPTION 'Current exact stocktake proposal required' USING ERRCODE='23514'; END IF;
 PERFORM 1 FROM stock_item WHERE organization_id=p.organization_id AND id=p.stock_item_id FOR NO KEY UPDATE;
 SELECT * INTO p FROM finance_stocktake_posting_proposal_current WHERE organization_id=NEW.organization_id AND id=NEW.source_id;
 IF NOT FOUND OR p.period_id<>NEW.period_id OR p.prepared_by_user_id=NEW.posted_by_user_id
  OR NEW.accounting_treatment_ref IS NOT NULL
  OR NOT EXISTS(SELECT 1 FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id
      JOIN approval_policy_version v ON v.organization_id=a.organization_id AND v.policy_key=a.policy_key AND v.version_number=a.policy_version
    WHERE a.organization_id=p.organization_id AND a.id=NEW.source_approval_id AND a.subject_type='FINANCE_STOCKTAKE_POSTING'
      AND a.subject_id=p.id AND a.subject_version=p.subject_version AND a.policy_key=p.policy_key AND a.policy_version=p.policy_version
      AND a.requester_user_id=p.prepared_by_user_id AND a.state='APPROVED' AND a.completed_at>=p.created_at AND a.completed_at<=NEW.posted_at
      AND d.decision='APPROVE' AND d.subject_version=p.subject_version
      AND d.actor_user_id<>p.prepared_by_user_id AND d.actor_user_id<>NEW.posted_by_user_id
      AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE'
      AND v.effective_from<=NEW.posted_at AND (v.effective_to IS NULL OR v.effective_to>NEW.posted_at))
  OR NOT EXISTS(SELECT 1 FROM organization_membership m JOIN user_identity u ON u.id=m.user_identity_id
     WHERE m.organization_id=NEW.organization_id AND u.id=NEW.posted_by_user_id AND u.status='ACTIVE'
       AND m.state='ACTIVE' AND m.valid_from<=NEW.posted_at AND (m.valid_until IS NULL OR m.valid_until>NEW.posted_at))
 THEN RAISE EXCEPTION 'Exact independently approved stocktake journal required' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stocktake_posting_guard BEFORE INSERT ON finance_settlement_gl_journal
 FOR EACH ROW EXECUTE FUNCTION finance_stocktake_posting_guard();

CREATE OR REPLACE VIEW finance_stock_full_cost_coverage AS
 SELECT b.organization_id,b.movement_id,b.stock_item_id,b.item_code,b.item_name,b.movement_type,b.quantity,b.unit_code,
   b.occurred_at,b.recorded_at,b.project_id,b.site_id,b.work_order_id,b.from_location_code,b.to_location_code,b.purchase_order_id,
   CASE WHEN f.id IS NOT NULL AND current_flow.id IS NULL THEN 'COST_FLOW_SOURCE_CHANGED'
        WHEN current_flow.id IS NOT NULL AND b.movement_type='CONSUME' THEN 'CONSUMPTION_COST_ALLOCATED'
        WHEN posted.journal_id IS NOT NULL AND a.delta_quantity>0 THEN 'SURPLUS_COST_POSTED'
        WHEN posted.journal_id IS NOT NULL AND current_flow.id IS NOT NULL AND a.delta_quantity<0 THEN 'SHORTAGE_COST_POSTED'
        WHEN current_flow.id IS NOT NULL AND b.movement_type='ADJUSTMENT' AND a.delta_quantity<0 THEN 'SHORTAGE_COST_ALLOCATED'
        WHEN b.movement_type='ADJUSTMENT' AND a.movement_id IS NULL THEN 'ADJUSTMENT_SOURCE_UNVERIFIED'
        WHEN b.movement_type='ADJUSTMENT' AND a.delta_quantity<0 THEN 'SHORTAGE_COST_REQUIRED'
        WHEN b.movement_type='ADJUSTMENT' AND a.delta_quantity>0 THEN 'SURPLUS_VALUATION_REQUIRED'
        WHEN current_flow.id IS NOT NULL THEN 'COST_FLOW_ALLOCATED' ELSE b.cost_state END AS cost_state,
   coalesce(current_flow.currency,surplus.currency,b.currency) AS currency,
   coalesce(current_flow.amount,surplus.amount,b.carrying_amount) AS carrying_amount,
   coalesce(current_flow.inventory_account_id,surplus.inventory_account_id,b.inventory_account_id) AS inventory_account_id,
   coalesce(current_flow.root_journal_id,surplus.journal_id,b.journal_id) AS journal_id,
   coalesce(current_flow.authorization_reference,surplus.valuation_reference,b.source_reference) AS source_reference,
   current_flow.source_movement_id,f.id AS flow_id,
   a.adjustment_id,a.approval_request_id AS adjustment_approval_id,a.delta_quantity AS adjustment_delta,
   a.expected_quantity AS adjustment_expected_quantity,a.counted_quantity AS adjustment_counted_quantity,posted.journal_id AS adjustment_journal_id
 FROM finance_stock_movement_cost_coverage b LEFT JOIN finance_stock_cost_flow f
   ON f.organization_id=b.organization_id AND f.movement_id=b.movement_id
 LEFT JOIN finance_stock_cost_flow_current current_flow
   ON current_flow.organization_id=f.organization_id AND current_flow.id=f.id
 LEFT JOIN finance_stocktake_applied_adjustment a ON a.organization_id=b.organization_id AND a.movement_id=b.movement_id
 LEFT JOIN finance_stocktake_posted_journal posted ON posted.organization_id=b.organization_id AND posted.movement_id=b.movement_id
 LEFT JOIN finance_stocktake_posted_journal surplus ON surplus.organization_id=b.organization_id AND surplus.movement_id=b.movement_id AND surplus.delta_quantity>0 AND a.movement_id IS NOT NULL;
