-- V0157: a separately reviewed, exact consumption accounting proposal.
-- The physical consume and cost allocation already exist. Never duplicate
-- the stock movement or recognize an expense before its reviewed posting.
CREATE TABLE finance_stock_consumption_proposal (
 id uuid PRIMARY KEY,operation_id uuid NOT NULL UNIQUE,
 organization_id uuid NOT NULL REFERENCES organization(id) ON DELETE RESTRICT,
 flow_id uuid NOT NULL UNIQUE REFERENCES finance_stock_cost_flow(id) ON DELETE RESTRICT,
 movement_id uuid NOT NULL UNIQUE REFERENCES stock_movement(id) ON DELETE RESTRICT,
 period_id uuid NOT NULL,expense_account_id uuid NOT NULL,inventory_account_id uuid NOT NULL,
 project_id uuid NOT NULL,site_id uuid NOT NULL,work_order_id uuid NOT NULL,
 amount numeric(24,6) NOT NULL CHECK(amount>0),
 currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
 treatment_reference varchar(240) NOT NULL CHECK(length(btrim(treatment_reference)) BETWEEN 8 AND 240),
 subject_version bigint NOT NULL CHECK(subject_version>0),
 policy_key varchar(80) NOT NULL CHECK(policy_key ~ '^[A-Z][A-Z0-9_]{2,79}$'),
 policy_version integer NOT NULL CHECK(policy_version>0),
 prepared_by_user_id uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
 created_at timestamptz NOT NULL,
 FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id) ON DELETE RESTRICT,
 FOREIGN KEY(organization_id,expense_account_id) REFERENCES finance_gl_account(organization_id,id) ON DELETE RESTRICT,
 FOREIGN KEY(organization_id,inventory_account_id) REFERENCES finance_gl_account(organization_id,id) ON DELETE RESTRICT,
 CHECK(expense_account_id<>inventory_account_id)
);
CREATE TRIGGER finance_stock_consumption_proposal_immutable BEFORE UPDATE OR DELETE ON finance_stock_consumption_proposal
 FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_stock_consumption_proposal_no_truncate BEFORE TRUNCATE ON finance_stock_consumption_proposal
 FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE VIEW finance_stock_consumption_basis AS
 SELECT f.organization_id,f.id AS flow_id,f.movement_id,f.root_movement_id,f.root_journal_id,
   f.inventory_account_id,f.amount,f.currency,f.quantity,f.recorded_at,f.recorded_by_user_id,
   f.authorization_reference,m.project_id,m.site_id,m.work_order_id,m.work_requirement_instance_id,
   m.recipient_target_id,m.occurred_at,m.stock_item_id,m.unit_code,i.item_code,i.name AS item_name
 FROM finance_stock_cost_flow_current f
 JOIN stock_movement m ON m.organization_id=f.organization_id AND m.id=f.movement_id
 JOIN stock_item i ON i.organization_id=m.organization_id AND i.id=m.stock_item_id
 JOIN finance_gl_account g ON g.organization_id=f.organization_id AND g.id=f.inventory_account_id
  AND g.state='APPROVED' AND g.account_kind='INVENTORY_ASSET' AND (g.currency IS NULL OR g.currency=f.currency)
 WHERE m.movement_type='CONSUME' AND m.project_id IS NOT NULL AND m.site_id IS NOT NULL AND m.work_order_id IS NOT NULL;

CREATE VIEW finance_stock_consumption_proposal_current AS
 SELECT p.*,b.root_movement_id,b.root_journal_id,b.quantity,b.unit_code,b.stock_item_id,b.item_code,b.item_name,
   b.occurred_at,b.authorization_reference,b.recorded_at AS cost_recorded_at
 FROM finance_stock_consumption_proposal p JOIN finance_stock_consumption_basis b
  ON b.organization_id=p.organization_id AND b.flow_id=p.flow_id AND b.movement_id=p.movement_id
  AND b.inventory_account_id=p.inventory_account_id AND b.amount=p.amount AND b.currency=p.currency
  AND b.project_id=p.project_id AND b.site_id=p.site_id AND b.work_order_id=p.work_order_id
 JOIN finance_gl_account a ON a.organization_id=p.organization_id AND a.id=p.expense_account_id
  AND a.state='APPROVED' AND a.account_kind='EXPENSE' AND (a.currency IS NULL OR a.currency=p.currency)
 JOIN finance_gl_period t ON t.organization_id=p.organization_id AND t.id=p.period_id
  AND t.state='OPEN' AND (b.occurred_at AT TIME ZONE 'UTC')::date BETWEEN t.date_start AND t.date_end
  AND (p.created_at AT TIME ZONE 'UTC')::date BETWEEN t.date_start AND t.date_end
 WHERE p.created_at>=b.recorded_at
 AND NOT EXISTS(SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=t.organization_id AND c.period_id=t.id);

CREATE FUNCTION finance_stock_consumption_proposal_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE b finance_stock_consumption_basis%ROWTYPE;
BEGIN
 SELECT * INTO b FROM finance_stock_consumption_basis WHERE organization_id=NEW.organization_id AND flow_id=NEW.flow_id;
 IF NOT FOUND THEN RAISE EXCEPTION 'Only current allocated consumption can be reviewed' USING ERRCODE='23514'; END IF;
 PERFORM 1 FROM stock_item WHERE organization_id=b.organization_id AND id=b.stock_item_id FOR NO KEY UPDATE;
 SELECT * INTO b FROM finance_stock_consumption_basis WHERE organization_id=NEW.organization_id AND flow_id=NEW.flow_id;
 IF NOT FOUND OR b.movement_id<>NEW.movement_id OR b.inventory_account_id<>NEW.inventory_account_id
  OR b.amount<>NEW.amount OR b.currency<>NEW.currency OR b.project_id<>NEW.project_id
  OR b.site_id<>NEW.site_id OR b.work_order_id<>NEW.work_order_id OR b.recorded_at>NEW.created_at
  OR NEW.treatment_reference<>btrim(NEW.treatment_reference) OR NEW.treatment_reference ~ '[[:cntrl:]]'
  OR NOT EXISTS(SELECT 1 FROM finance_gl_account a WHERE a.organization_id=NEW.organization_id AND a.id=NEW.expense_account_id
    AND a.state='APPROVED' AND a.account_kind='EXPENSE' AND (a.currency IS NULL OR a.currency=NEW.currency))
  OR NOT EXISTS(SELECT 1 FROM finance_gl_period p WHERE p.organization_id=NEW.organization_id AND p.id=NEW.period_id AND p.state='OPEN'
    AND (b.occurred_at AT TIME ZONE 'UTC')::date BETWEEN p.date_start AND p.date_end
    AND (NEW.created_at AT TIME ZONE 'UTC')::date BETWEEN p.date_start AND p.date_end
    AND NOT EXISTS(SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=p.organization_id AND c.period_id=p.id))
  OR NOT EXISTS(SELECT 1 FROM approval_policy_version v WHERE v.organization_id=NEW.organization_id AND v.policy_key=NEW.policy_key
    AND v.version_number=NEW.policy_version AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE'
    AND v.effective_from<=NEW.created_at AND (v.effective_to IS NULL OR v.effective_to>NEW.created_at))
 THEN RAISE EXCEPTION 'Consumption proposal must match exact allocated stock, expense account, period and policy' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stock_consumption_proposal_guard BEFORE INSERT ON finance_stock_consumption_proposal
 FOR EACH ROW EXECUTE FUNCTION finance_stock_consumption_proposal_guard();

ALTER TABLE finance_settlement_gl_journal
 DROP CONSTRAINT finance_settlement_gl_journal_source_type_check,
 DROP CONSTRAINT finance_settlement_gl_journal_source_kind_check,
 DROP CONSTRAINT finance_settlement_gl_source_scope_check,
 ADD CONSTRAINT finance_settlement_gl_journal_source_type_check CHECK(source_type IN(
 'BANK_ALLOCATION','CASH_VOUCHER','BANK_VOID','EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE','EXPENSE_REIMBURSEMENT','PAYROLL_RECOVERY','PAYROLL_OPENING_PAYMENT','FINANCING_RECEIPT','FINANCING_REPAYMENT','STOCK_CONSUMPTION')),
 ADD CONSTRAINT finance_settlement_gl_journal_source_kind_check CHECK(source_kind IN('AP','AR','EA','EI','ER','PR','PO','FC','FL','SC')),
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
 AND d.subject_version=a.subject_version AND d.decision='APPROVE' AND d.actor_user_id<>p.prepared_by_user_id);

-- The shared settlement guard validates balanced amounts and approved chart.
-- This extra gate binds the independent approval and original period.
CREATE FUNCTION finance_stock_consumption_gl_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_stock_consumption_proposal_current%ROWTYPE;
BEGIN
 IF NEW.source_type<>'STOCK_CONSUMPTION' THEN RETURN NEW; END IF;
 SELECT * INTO p FROM finance_stock_consumption_proposal_current WHERE organization_id=NEW.organization_id AND id=NEW.source_id;
 IF NOT FOUND THEN RAISE EXCEPTION 'Current consumption proposal required' USING ERRCODE='23514'; END IF;
 PERFORM 1 FROM stock_item WHERE organization_id=p.organization_id AND id=p.stock_item_id FOR NO KEY UPDATE;
 SELECT * INTO p FROM finance_stock_consumption_proposal_current WHERE organization_id=NEW.organization_id AND id=NEW.source_id;
 IF NOT FOUND OR p.period_id<>NEW.period_id OR p.prepared_by_user_id=NEW.posted_by_user_id
  OR NOT EXISTS(SELECT 1 FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id
    JOIN approval_policy_version v ON v.organization_id=a.organization_id AND v.policy_key=a.policy_key AND v.version_number=a.policy_version
    WHERE a.organization_id=p.organization_id AND a.id=NEW.source_approval_id AND a.subject_type='FINANCE_STOCK_CONSUMPTION'
      AND a.subject_id=p.id AND a.subject_version=p.subject_version AND a.policy_key=p.policy_key AND a.policy_version=p.policy_version
      AND a.requester_user_id=p.prepared_by_user_id AND a.state='APPROVED'
      AND a.completed_at>=p.created_at AND a.completed_at<=NEW.posted_at
      AND d.decision='APPROVE' AND d.subject_version=p.subject_version
      AND d.actor_user_id<>p.prepared_by_user_id AND d.actor_user_id<>NEW.posted_by_user_id
      AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE'
      AND v.effective_from<=NEW.posted_at AND (v.effective_to IS NULL OR v.effective_to>NEW.posted_at))
 THEN RAISE EXCEPTION 'Separate preparer, current independent reviewer and posting actor required' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stock_consumption_gl_guard BEFORE INSERT ON finance_settlement_gl_journal
 FOR EACH ROW EXECUTE FUNCTION finance_stock_consumption_gl_guard();

-- Posted project cost uses immutable historical facts, not the live
-- acquisition view. Changed roots remain visible as exceptions, not erasure.
CREATE VIEW finance_stock_project_consumption AS
 SELECT p.organization_id,p.project_id,p.site_id,p.work_order_id,p.movement_id,p.flow_id,
   j.id AS journal_id,j.period_id,j.currency,j.amount,p.expense_account_id,p.inventory_account_id,j.posted_at,
   (current_flow.id IS NULL) AS source_changed
 FROM finance_settlement_gl_journal j JOIN finance_stock_consumption_proposal p
  ON p.organization_id=j.organization_id AND p.id=j.source_id AND j.source_type='STOCK_CONSUMPTION'
 LEFT JOIN finance_stock_cost_flow_current current_flow ON current_flow.organization_id=p.organization_id AND current_flow.id=p.flow_id;

-- A posted supplier acquisition with carrying descendants must not be
-- independently reversed until an explicit cost correction is designed.
CREATE FUNCTION finance_stock_acquisition_reverse_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 PERFORM i.id FROM stock_item i JOIN finance_stock_ap_acquisition_basis a
   ON a.organization_id=i.organization_id AND a.stock_item_id=i.id
  WHERE a.organization_id=NEW.organization_id AND a.journal_id=NEW.original_journal_id
  ORDER BY i.id FOR NO KEY UPDATE OF i;
 IF EXISTS(SELECT 1 FROM finance_stock_cost_flow f WHERE f.organization_id=NEW.organization_id AND f.root_journal_id=NEW.original_journal_id)
 THEN RAISE EXCEPTION 'Acquisition with allocated carrying descendants requires reviewed stock cost correction before reversal' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stock_acquisition_reverse_guard BEFORE INSERT ON finance_ap_journal_reversal
 FOR EACH ROW EXECUTE FUNCTION finance_stock_acquisition_reverse_guard();
