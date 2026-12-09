-- Capitalization binds an existing, posted debit to one asset. It does not
-- duplicate the purchase or cutover journal. Later actions create new GL lines.
ALTER TABLE finance_gl_account DROP CONSTRAINT finance_gl_account_account_kind_check;
ALTER TABLE finance_gl_account ADD CONSTRAINT finance_gl_account_account_kind_check CHECK(account_kind IN(
 'SUPPLIER_PAYABLE','EXPENSE','INVENTORY_ASSET','FIXED_ASSET','TAX_RECOVERABLE','OTHER_ASSET','CUSTOMER_RECEIVABLE',
 'SALES_REVENUE','TAX_PAYABLE','BANK_ASSET','CASH_ASSET','EMPLOYEE_ADVANCE_ASSET','EMPLOYEE_IMPREST_ASSET',
 'PAYROLL_EXPENSE','PAYROLL_PAYABLE','PAYROLL_DEDUCTION_PAYABLE','EQUITY','OTHER_LIABILITY','OTHER_INCOME','SUPPLIER_RECEIVABLE',
 'ACCUMULATED_DEPRECIATION'));

CREATE VIEW finance_asset_cost_source AS
SELECT j.organization_id,'AP'::text AS source_kind,j.id AS journal_id,l.line_number,l.gl_account_id,l.amount,j.currency,
    j.posted_at,c.id AS source_id
FROM finance_ap_posted_journal j
JOIN finance_payable_candidate c ON c.organization_id=j.organization_id AND c.id=j.payable_candidate_id
JOIN finance_ap_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id AND a.account_kind='FIXED_ASSET'
WHERE l.side='DEBIT' AND NOT EXISTS (
    SELECT 1 FROM finance_ap_journal_reversal r WHERE r.organization_id=j.organization_id AND r.original_journal_id=j.id)
UNION ALL
SELECT j.organization_id,'OPENING',j.id,l.line_number,l.gl_account_id,l.amount,j.currency,j.posted_at,j.id
FROM finance_gl_opening_journal j
JOIN finance_gl_opening_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id AND a.account_kind='FIXED_ASSET'
WHERE l.side='DEBIT';

CREATE TABLE finance_asset_accounting_proposal (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    asset_id uuid NOT NULL,
    period_id uuid NOT NULL,
    action varchar(16) NOT NULL CHECK (action IN ('CAPITALIZE','DEPRECIATE','DERECOGNIZE')),
    effective_on date NOT NULL,
    source_kind varchar(8) CHECK (source_kind IN ('AP','OPENING')),
    source_journal_id uuid,
    source_line_number integer CHECK (source_line_number>0),
    cost_account_id uuid,
    contra_account_id uuid,
    depreciation_account_id uuid,
    retirement_account_id uuid,
    residual_amount numeric(24,6) CHECK (residual_amount>=0),
    depreciation_amount numeric(24,6) CHECK (depreciation_amount>0),
    document_reference varchar(180) NOT NULL CHECK (length(btrim(document_reference))>=3 AND document_reference !~ '[[:cntrl:]]'),
    reason varchar(500) NOT NULL CHECK (length(btrim(reason))>=8 AND reason !~ '[[:cntrl:]]'),
    policy_version integer NOT NULL CHECK (policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK (reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE(organization_id,id),
    FOREIGN KEY(asset_id,organization_id) REFERENCES asset(id,organization_id),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY(organization_id,cost_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,contra_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,depreciation_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,retirement_account_id) REFERENCES finance_gl_account(organization_id,id),
    CHECK (CASE action
        WHEN 'CAPITALIZE' THEN num_nonnulls(source_kind,source_journal_id,source_line_number,cost_account_id,
            contra_account_id,depreciation_account_id,retirement_account_id,residual_amount)=8
        ELSE num_nonnulls(source_kind,source_journal_id,source_line_number,cost_account_id,
            contra_account_id,depreciation_account_id,retirement_account_id,residual_amount)=0 END),
    CHECK ((action='DEPRECIATE')=(depreciation_amount IS NOT NULL))
);
CREATE INDEX finance_asset_proposal_register ON finance_asset_accounting_proposal(organization_id,prepared_at DESC);

CREATE TABLE finance_asset_accounting_posted (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    proposal_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    posted_by uuid NOT NULL REFERENCES user_identity(id),
    posted_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK (length(btrim(correlation_id))>0),
    gross_amount numeric(24,6) NOT NULL CHECK (gross_amount>0),
    accumulated_amount numeric(24,6) NOT NULL CHECK (accumulated_amount BETWEEN 0 AND gross_amount),
    currency char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    retirement_outcome_id uuid UNIQUE REFERENCES asset_retirement_outcome(id),
    FOREIGN KEY(organization_id,proposal_id) REFERENCES finance_asset_accounting_proposal(organization_id,id)
);
CREATE INDEX finance_asset_posted_organization ON finance_asset_accounting_posted(organization_id,posted_at);

CREATE VIEW finance_asset_accounting_history AS
SELECT j.*,p.asset_id,p.period_id,p.action,p.effective_on,p.source_kind,p.source_journal_id,p.source_line_number,
    p.cost_account_id,p.contra_account_id,p.depreciation_account_id,p.retirement_account_id,p.residual_amount,
    p.depreciation_amount,p.document_reference,p.reason
FROM finance_asset_accounting_posted j JOIN finance_asset_accounting_proposal p
    ON p.organization_id=j.organization_id AND p.id=j.proposal_id;

CREATE VIEW finance_asset_accounting_basis AS
SELECT h.*,coalesce(d.accumulated,0) AS accumulated, last_entry.effective_on AS latest_effective_on,
    (retired.id IS NOT NULL) AS derecognized
FROM finance_asset_accounting_history h
LEFT JOIN LATERAL (
    SELECT sum(x.depreciation_amount) AS accumulated FROM finance_asset_accounting_history x
    WHERE x.organization_id=h.organization_id AND x.asset_id=h.asset_id AND x.action='DEPRECIATE'
) d ON true
LEFT JOIN LATERAL (
    SELECT x.effective_on FROM finance_asset_accounting_history x
    WHERE x.organization_id=h.organization_id AND x.asset_id=h.asset_id
    ORDER BY x.effective_on DESC,x.id LIMIT 1
) last_entry ON true
LEFT JOIN finance_asset_accounting_history retired ON retired.organization_id=h.organization_id
    AND retired.asset_id=h.asset_id AND retired.action='DERECOGNIZE'
WHERE h.action='CAPITALIZE';

CREATE VIEW finance_asset_accounting_ready AS
SELECT p.id AS proposal_id,p.organization_id,p.period_id,p.effective_on,
    coalesce(c.amount,b.gross_amount) AS gross_amount,coalesce(b.accumulated,0) AS accumulated_amount,
    coalesce(c.currency,b.currency)::char(3) AS currency,outcome.id AS retirement_outcome_id,
    CASE p.action WHEN 'CAPITALIZE' THEN c.posted_at WHEN 'DERECOGNIZE'
        THEN greatest(b.posted_at,outcome.recorded_at) ELSE b.posted_at END AS opened_at
FROM finance_asset_accounting_proposal p
JOIN asset a ON a.organization_id=p.organization_id AND a.id=p.asset_id
JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id AND f.state='OPEN'
LEFT JOIN finance_asset_accounting_basis b ON b.organization_id=p.organization_id AND b.asset_id=p.asset_id
LEFT JOIN finance_asset_cost_source c ON p.action='CAPITALIZE' AND c.organization_id=p.organization_id
    AND (c.source_kind,c.journal_id,c.line_number,c.gl_account_id)=(p.source_kind,p.source_journal_id,p.source_line_number,p.cost_account_id)
LEFT JOIN asset_retirement_outcome outcome ON p.action='DERECOGNIZE' AND outcome.organization_id=p.organization_id
    AND outcome.asset_id=p.asset_id AND outcome.result='RETIRED' AND outcome.finance_sale_journal_id IS NULL
LEFT JOIN asset_retirement_request disposal ON disposal.id=outcome.request_id AND disposal.organization_id=p.organization_id
JOIN finance_gl_account cost ON cost.organization_id=p.organization_id AND cost.id=coalesce(p.cost_account_id,b.cost_account_id)
    AND cost.account_kind='FIXED_ASSET' AND cost.state='APPROVED' AND (cost.currency IS NULL OR cost.currency=coalesce(c.currency,b.currency))
JOIN finance_gl_account contra ON contra.organization_id=p.organization_id AND contra.id=coalesce(p.contra_account_id,b.contra_account_id)
    AND contra.account_kind='ACCUMULATED_DEPRECIATION' AND contra.state='APPROVED'
    AND (contra.currency IS NULL OR contra.currency=coalesce(c.currency,b.currency))
JOIN finance_gl_account depreciation ON depreciation.organization_id=p.organization_id
    AND depreciation.id=coalesce(p.depreciation_account_id,b.depreciation_account_id) AND depreciation.account_kind='EXPENSE'
    AND depreciation.state='APPROVED' AND (depreciation.currency IS NULL OR depreciation.currency=coalesce(c.currency,b.currency))
JOIN finance_gl_account retirement ON retirement.organization_id=p.organization_id
    AND retirement.id=coalesce(p.retirement_account_id,b.retirement_account_id) AND retirement.account_kind='EXPENSE'
    AND retirement.state='APPROVED' AND (retirement.currency IS NULL OR retirement.currency=coalesce(c.currency,b.currency))
WHERE p.effective_on BETWEEN f.date_start AND f.date_end
  AND NOT EXISTS(SELECT 1 FROM finance_gl_period_close z WHERE z.organization_id=f.organization_id AND z.period_id=f.id)
  AND NOT EXISTS(SELECT 1 FROM finance_asset_accounting_posted z WHERE z.organization_id=p.organization_id AND z.proposal_id=p.id)
  AND CASE p.action
    WHEN 'CAPITALIZE' THEN b.id IS NULL AND c.amount>0 AND a.lifecycle_state IN('ACTIVE','RETIREMENT_REQUESTED')
        AND p.effective_on>=(c.posted_at AT TIME ZONE 'UTC')::date AND p.residual_amount<c.amount
        AND NOT EXISTS(SELECT 1 FROM finance_asset_accounting_history x WHERE x.organization_id=p.organization_id
            AND (x.source_kind,x.source_journal_id,x.source_line_number)=(p.source_kind,p.source_journal_id,p.source_line_number))
    WHEN 'DEPRECIATE' THEN b.id IS NOT NULL AND NOT b.derecognized AND a.lifecycle_state IN('ACTIVE','RETIREMENT_REQUESTED')
        AND p.effective_on>=b.latest_effective_on AND p.depreciation_amount<=b.gross_amount-b.residual_amount-b.accumulated
        AND NOT EXISTS(SELECT 1 FROM finance_asset_accounting_history x WHERE x.organization_id=p.organization_id
            AND x.asset_id=p.asset_id AND x.period_id=p.period_id AND x.action='DEPRECIATE')
    WHEN 'DERECOGNIZE' THEN b.id IS NOT NULL AND NOT b.derecognized AND a.lifecycle_state='RETIRED'
        AND disposal.proposed_disposition IN('SCRAP','WRITE_OFF') AND p.effective_on>=b.latest_effective_on
        AND p.effective_on=(outcome.recorded_at AT TIME ZONE 'UTC')::date END;

CREATE FUNCTION guard_finance_asset_accounting_posting() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_asset_accounting_proposal;
        f finance_gl_period;
        ready finance_asset_accounting_ready;
BEGIN
    SELECT * INTO STRICT p FROM finance_asset_accounting_proposal WHERE organization_id=NEW.organization_id AND id=NEW.proposal_id;
    IF p.source_kind='AP' THEN
        PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=p.organization_id AND id=p.source_journal_id FOR UPDATE;
    ELSIF p.source_kind='OPENING' THEN
        PERFORM 1 FROM finance_gl_opening_journal WHERE organization_id=p.organization_id AND id=p.source_journal_id FOR UPDATE;
    END IF;
    PERFORM 1 FROM asset WHERE organization_id=p.organization_id AND id=p.asset_id FOR NO KEY UPDATE;
    SELECT * INTO STRICT f FROM finance_gl_period WHERE organization_id=p.organization_id AND id=p.period_id FOR UPDATE;
    SELECT * INTO ready FROM finance_asset_accounting_ready WHERE organization_id=p.organization_id AND proposal_id=p.id;
    IF NOT FOUND OR p.prepared_at>NEW.posted_at OR ready.opened_at>NEW.posted_at
        OR (NEW.posted_at AT TIME ZONE 'UTC')::date NOT BETWEEN f.date_start AND f.date_end
        OR p.effective_on>(NEW.posted_at AT TIME ZONE 'UTC')::date
    THEN RAISE EXCEPTION 'Current fixed asset source and open fiscal period required' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request ar JOIN approval_decision d ON d.approval_request_id=ar.id
        JOIN approval_authority_binding b ON b.organization_id=p.organization_id AND b.id=p.reviewer_binding_id
            AND b.principal_user_id=d.actor_user_id AND b.version=p.reviewer_binding_version
        JOIN approval_policy_version pv ON pv.organization_id=p.organization_id AND pv.policy_key=ar.policy_key
            AND pv.version_number=p.policy_version
        WHERE ar.id=NEW.approval_request_id AND ar.organization_id=p.organization_id AND ar.subject_id=p.id
            AND ar.subject_type='FINANCE_ASSET_ACCOUNTING' AND ar.policy_key='FINANCE_ASSET_ACCOUNTING_REVIEW'
            AND ar.subject_version=1 AND ar.policy_version=p.policy_version AND ar.requester_user_id=p.prepared_by
            AND ar.state='APPROVED' AND ar.completed_at<=NEW.posted_at AND d.decided_at<=NEW.posted_at
            AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id<>p.prepared_by
            AND NEW.posted_by NOT IN (p.prepared_by,d.actor_user_id)
            AND pv.lifecycle_state='ACTIVE' AND pv.approval_required AND pv.step_mode='SINGLE'
            AND pv.authority_key='FINANCE_ASSET_ACCOUNTING_REVIEWER'
            AND pv.effective_from<=NEW.posted_at AND (pv.effective_to IS NULL OR pv.effective_to>NEW.posted_at)
            AND b.active AND b.authority_key=pv.authority_key AND b.principal_type='USER'
            AND b.effective_from<=NEW.posted_at AND (b.effective_to IS NULL OR b.effective_to>NEW.posted_at)
    ) THEN RAISE EXCEPTION 'Current independent fixed asset accounting approval required' USING ERRCODE='23514'; END IF;
    NEW.gross_amount:=ready.gross_amount;
    NEW.accumulated_amount:=ready.accumulated_amount;
    NEW.currency:=ready.currency;
    NEW.retirement_outcome_id:=ready.retirement_outcome_id;
    RETURN NEW;
END; $$;
CREATE TRIGGER finance_asset_accounting_post_guard BEFORE INSERT ON finance_asset_accounting_posted
    FOR EACH ROW EXECUTE FUNCTION guard_finance_asset_accounting_posting();

CREATE FUNCTION guard_fixed_asset_ap_reversal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.original_journal_id FOR UPDATE;
    IF EXISTS (SELECT 1 FROM finance_asset_accounting_history h WHERE h.organization_id=NEW.organization_id
        AND h.source_kind='AP' AND h.source_journal_id=NEW.original_journal_id)
    THEN RAISE EXCEPTION 'Resolve the approved asset capitalization before reversing its AP source' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END; $$;
CREATE TRIGGER fixed_asset_ap_reversal_guard BEFORE INSERT ON finance_ap_journal_reversal
    FOR EACH ROW EXECUTE FUNCTION guard_fixed_asset_ap_reversal();

CREATE TRIGGER finance_asset_proposal_immutable BEFORE UPDATE OR DELETE ON finance_asset_accounting_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_asset_proposal_no_truncate BEFORE TRUNCATE ON finance_asset_accounting_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_asset_posted_immutable BEFORE UPDATE OR DELETE ON finance_asset_accounting_posted
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_asset_posted_no_truncate BEFORE TRUNCATE ON finance_asset_accounting_posted
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE VIEW finance_asset_accounting_line AS
SELECT h.organization_id,h.id AS journal_id,l.line_number,l.gl_account_id,l.side,l.amount
FROM finance_asset_accounting_history h
JOIN finance_asset_accounting_basis b ON b.organization_id=h.organization_id AND b.asset_id=h.asset_id
CROSS JOIN LATERAL (VALUES
 (1,b.depreciation_account_id,'DEBIT',CASE WHEN h.action='DEPRECIATE' THEN h.depreciation_amount END),
 (2,b.contra_account_id,'CREDIT',CASE WHEN h.action='DEPRECIATE' THEN h.depreciation_amount END),
 (1,b.contra_account_id,'DEBIT',CASE WHEN h.action='DERECOGNIZE' THEN h.accumulated_amount END),
 (2,b.retirement_account_id,'DEBIT',CASE WHEN h.action='DERECOGNIZE' THEN h.gross_amount-h.accumulated_amount END),
 (3,b.cost_account_id,'CREDIT',CASE WHEN h.action='DERECOGNIZE' THEN h.gross_amount END)
) l(line_number,gl_account_id,side,amount)
WHERE l.amount>0;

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
 UNION ALL
 SELECT concat_ws(':','ASSET_ACCOUNTING',h.id,h.asset_id,h.proposal_id,h.approval_request_id,h.action,h.effective_on,
    h.currency,h.gross_amount,h.accumulated_amount,h.depreciation_amount,h.retirement_outcome_id,
    h.source_kind,h.source_journal_id,h.source_line_number,h.cost_account_id,h.contra_account_id,h.depreciation_account_id,
    h.retirement_account_id,h.residual_amount)
 FROM finance_asset_accounting_history h
 WHERE h.organization_id=p.organization_id AND h.period_id=p.id AND h.action<>'CAPITALIZE'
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
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_PAYMENT_RETURN'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_payment_return_posted j
 LEFT JOIN finance_supplier_payment_return_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_CREDIT_ADJUSTMENT'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_credit_adjustment_journal j
 LEFT JOIN finance_supplier_credit_adjustment_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT j.organization_id,j.period_id,'SUPPLIER_COMMERCIAL_CLAIM'::text,j.id,j.currency,j.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_supplier_claim_journal j
 LEFT JOIN finance_supplier_claim_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
 LEFT JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at
 UNION ALL
 SELECT h.organization_id,h.period_id,'ASSET_ACCOUNTING'::text,h.id,h.currency,h.posted_at,
    count(l.journal_id),coalesce(sum(l.amount) FILTER(WHERE l.side='DEBIT'),0),
    coalesce(sum(l.amount) FILTER(WHERE l.side='CREDIT'),0),
    count(*) FILTER(WHERE l.journal_id IS NOT NULL AND (l.amount<=0 OR a.id IS NULL))
 FROM finance_asset_accounting_history h
 LEFT JOIN finance_asset_accounting_line l ON l.organization_id=h.organization_id AND l.journal_id=h.id
 LEFT JOIN finance_gl_account a ON a.organization_id=h.organization_id AND a.id=l.gl_account_id
 WHERE h.action<>'CAPITALIZE'
 GROUP BY h.organization_id,h.period_id,h.id,h.currency,h.posted_at;
