-- Supplier credit corrections retain the original physical dispatch and its carrying layer.
-- The independently approved proposal specifies the account that absorbs the dispatched cost.
ALTER TABLE finance_supplier_credit_posted ADD UNIQUE (organization_id, id);

CREATE TABLE finance_supplier_credit_adjustment_proposal (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    credit_id uuid NOT NULL,
    action varchar(24) NOT NULL CHECK (action IN ('REVERSE', 'CLEAR_EXPENSE')),
    period_id uuid NOT NULL,
    account_id uuid NOT NULL,
    document_reference varchar(180) NOT NULL CHECK (length(btrim(document_reference))>=3 AND document_reference !~ '[[:cntrl:]]'),
    document_on date NOT NULL,
    reason varchar(500) NOT NULL CHECK (length(btrim(reason))>=8 AND reason !~ '[[:cntrl:]]'),
    subject_version bigint NOT NULL CHECK (subject_version>0),
    policy_version integer NOT NULL CHECK (policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK (reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE (organization_id,id),
    FOREIGN KEY (organization_id,credit_id) REFERENCES finance_supplier_credit_posted(organization_id,id),
    FOREIGN KEY (organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY (organization_id,account_id) REFERENCES finance_gl_account(organization_id,id)
);
CREATE INDEX supplier_credit_adjustment_proposal_org ON finance_supplier_credit_adjustment_proposal(organization_id,prepared_at DESC);

CREATE TABLE finance_supplier_credit_adjustment_posted (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    proposal_id uuid NOT NULL UNIQUE,
    credit_id uuid NOT NULL,
    action varchar(24) NOT NULL CHECK (action IN ('REVERSE', 'CLEAR_EXPENSE')),
    period_id uuid NOT NULL,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    posted_by uuid NOT NULL REFERENCES user_identity(id),
    posted_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK (length(btrim(correlation_id))>0),
    UNIQUE (organization_id,credit_id,action),
    FOREIGN KEY (organization_id,proposal_id) REFERENCES finance_supplier_credit_adjustment_proposal(organization_id,id),
    FOREIGN KEY (organization_id,credit_id) REFERENCES finance_supplier_credit_posted(organization_id,id),
    FOREIGN KEY (organization_id,period_id) REFERENCES finance_gl_period(organization_id,id)
);
CREATE INDEX supplier_credit_adjustment_period ON finance_supplier_credit_adjustment_posted(organization_id,period_id);

CREATE VIEW finance_supplier_credit_adjustment_source AS
SELECT c.organization_id,c.id AS credit_id,c.payable_journal_id,c.currency,c.carrying_amount,c.tax_amount,
    c.payable_account_id,c.tax_account_id,
    CASE WHEN r.id IS NULL THEN 'REVERSE' ELSE 'CLEAR_EXPENSE' END AS action,
    coalesce(r.posted_at,c.posted_at) AS opened_at,r.id AS reversal_id,
    ca.id AS clearing_account_id,ca.account_code AS clearing_account_code,ca.account_name AS clearing_account_name,
    s.display_name AS supplier,n.credit_note_reference AS credit_reference
FROM finance_supplier_credit_posted c
JOIN finance_supplier_credit_note_intake n ON n.organization_id=c.organization_id AND n.id=c.note_id
JOIN organization s ON s.id=n.supplier_organization_id
LEFT JOIN finance_supplier_credit_adjustment_posted r ON r.organization_id=c.organization_id AND r.credit_id=c.id AND r.action='REVERSE'
LEFT JOIN finance_supplier_credit_adjustment_proposal rp ON rp.organization_id=r.organization_id AND rp.id=r.proposal_id
LEFT JOIN finance_gl_account ca ON ca.organization_id=rp.organization_id AND ca.id=rp.account_id
    AND ca.account_kind='OTHER_ASSET' AND ca.state='APPROVED' AND (ca.currency IS NULL OR ca.currency=c.currency)
WHERE (r.id IS NULL OR ca.id IS NOT NULL)
  AND NOT EXISTS (SELECT 1 FROM finance_supplier_credit_adjustment_posted x
      WHERE x.organization_id=c.organization_id AND x.credit_id=c.id AND x.action='CLEAR_EXPENSE')
  AND NOT EXISTS (SELECT 1 FROM finance_ap_journal_reversal x
      WHERE x.organization_id=c.organization_id AND x.original_journal_id=c.payable_journal_id);

CREATE VIEW finance_supplier_credit_adjustment_basis AS
SELECT p.id AS proposal_id,p.period_id,p.account_id,p.document_on,s.*
FROM finance_supplier_credit_adjustment_proposal p
JOIN finance_supplier_credit_adjustment_source s USING (organization_id,credit_id,action)
JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id AND f.state='OPEN'
JOIN finance_gl_account a ON a.organization_id=p.organization_id AND a.id=p.account_id
    AND a.state='APPROVED' AND (a.currency IS NULL OR a.currency=s.currency)
WHERE p.document_on BETWEEN f.date_start AND f.date_end
  AND p.document_on >= (s.opened_at AT TIME ZONE 'UTC')::date
  AND (a.account_kind='EXPENSE' OR (p.action='REVERSE' AND a.account_kind='OTHER_ASSET'))
  AND NOT EXISTS (SELECT 1 FROM finance_gl_period_close z WHERE z.organization_id=f.organization_id AND z.period_id=f.id)
  AND (p.action<>'REVERSE' OR (
      EXISTS (SELECT 1 FROM finance_gl_account ap WHERE ap.organization_id=s.organization_id
          AND ap.id=s.payable_account_id AND ap.state='APPROVED' AND ap.account_kind='SUPPLIER_PAYABLE'
          AND (ap.currency IS NULL OR ap.currency=s.currency))
      AND (s.tax_amount=0 OR EXISTS (SELECT 1 FROM finance_gl_account t WHERE t.organization_id=s.organization_id
          AND t.id=s.tax_account_id AND t.state='APPROVED' AND t.account_kind='TAX_RECOVERABLE'
          AND (t.currency IS NULL OR t.currency=s.currency)))
  ));

CREATE FUNCTION guard_supplier_credit_adjustment_posting() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_supplier_credit_adjustment_proposal;
        c finance_supplier_credit_posted;
        source finance_supplier_credit_adjustment_basis;
        fiscal finance_gl_period;
BEGIN
    SELECT * INTO p FROM finance_supplier_credit_adjustment_proposal WHERE organization_id=NEW.organization_id AND id=NEW.proposal_id;
    IF NOT FOUND OR (p.credit_id,p.action,p.period_id) IS DISTINCT FROM (NEW.credit_id,NEW.action,NEW.period_id)
        OR p.prepared_at>NEW.posted_at
    THEN RAISE EXCEPTION 'Exact supplier credit adjustment proposal required' USING ERRCODE='23514'; END IF;
    SELECT * INTO STRICT c FROM finance_supplier_credit_posted WHERE organization_id=p.organization_id AND id=p.credit_id;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=c.organization_id AND id=c.payable_journal_id FOR UPDATE;
    SELECT * INTO STRICT fiscal FROM finance_gl_period WHERE organization_id=p.organization_id AND id=p.period_id FOR UPDATE;
    SELECT * INTO source FROM finance_supplier_credit_adjustment_basis WHERE organization_id=p.organization_id AND proposal_id=p.id;
    IF NOT FOUND OR source.opened_at>NEW.posted_at OR
        (NEW.posted_at AT TIME ZONE 'UTC')::date NOT BETWEEN fiscal.date_start AND fiscal.date_end OR
        p.document_on>(NEW.posted_at AT TIME ZONE 'UTC')::date
    THEN RAISE EXCEPTION 'Current credit correction source and open fiscal period required' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request ar JOIN approval_decision d ON d.approval_request_id=ar.id
        JOIN approval_authority_binding b ON b.organization_id=p.organization_id AND b.id=p.reviewer_binding_id
            AND b.principal_user_id=d.actor_user_id AND b.version=p.reviewer_binding_version
        JOIN approval_policy_version pv ON pv.organization_id=p.organization_id AND pv.policy_key=ar.policy_key
            AND pv.version_number=p.policy_version
        WHERE ar.id=NEW.approval_request_id AND ar.organization_id=p.organization_id AND ar.subject_id=p.id
            AND ar.subject_type='FINANCE_SUPPLIER_CREDIT_ADJUSTMENT' AND ar.policy_key='FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEW'
            AND ar.subject_version=p.subject_version AND ar.policy_version=p.policy_version AND ar.requester_user_id=p.prepared_by
            AND ar.state='APPROVED' AND ar.completed_at<=NEW.posted_at AND d.decided_at<=NEW.posted_at
            AND d.decision='APPROVE' AND d.subject_version=p.subject_version
            AND d.actor_user_id<>p.prepared_by AND NEW.posted_by NOT IN (p.prepared_by,d.actor_user_id)
            AND pv.lifecycle_state='ACTIVE' AND pv.approval_required AND pv.step_mode='SINGLE'
            AND pv.authority_key='FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEWER'
            AND pv.effective_from<=NEW.posted_at AND (pv.effective_to IS NULL OR pv.effective_to>NEW.posted_at)
            AND b.active AND b.authority_key=pv.authority_key AND b.principal_type='USER'
            AND b.effective_from<=NEW.posted_at AND (b.effective_to IS NULL OR b.effective_to>NEW.posted_at)
    ) THEN RAISE EXCEPTION 'Current independent approval and separate posting operator required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_adjustment_post_guard BEFORE INSERT ON finance_supplier_credit_adjustment_posted
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_credit_adjustment_posting();
CREATE TRIGGER supplier_credit_adjustment_proposal_immutable BEFORE UPDATE OR DELETE ON finance_supplier_credit_adjustment_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_credit_adjustment_proposal_no_truncate BEFORE TRUNCATE ON finance_supplier_credit_adjustment_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_credit_adjustment_posted_immutable BEFORE UPDATE OR DELETE ON finance_supplier_credit_adjustment_posted
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_credit_adjustment_posted_no_truncate BEFORE TRUNCATE ON finance_supplier_credit_adjustment_posted
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE VIEW finance_supplier_credit_adjustment_journal AS
SELECT j.*,p.account_id,p.document_reference,p.document_on,p.reason,c.payable_journal_id,c.currency,c.carrying_amount,
    c.payable_account_id,c.tax_account_id,c.tax_amount,r.account_id AS clearing_account_id
FROM finance_supplier_credit_adjustment_posted j
JOIN finance_supplier_credit_adjustment_proposal p ON p.organization_id=j.organization_id AND p.id=j.proposal_id
JOIN finance_supplier_credit_posted c ON c.organization_id=j.organization_id AND c.id=j.credit_id
LEFT JOIN finance_supplier_credit_adjustment_posted posted_reverse ON posted_reverse.organization_id=j.organization_id
    AND posted_reverse.credit_id=j.credit_id AND posted_reverse.action='REVERSE' AND j.action='CLEAR_EXPENSE'
LEFT JOIN finance_supplier_credit_adjustment_proposal r ON r.organization_id=posted_reverse.organization_id AND r.id=posted_reverse.proposal_id;

CREATE VIEW finance_supplier_credit_adjustment_line AS
SELECT organization_id,id AS journal_id,1 AS line_number,account_id AS gl_account_id,'DEBIT'::varchar AS side,carrying_amount AS amount
FROM finance_supplier_credit_adjustment_journal
UNION ALL
SELECT organization_id,id,2,payable_account_id,'CREDIT',carrying_amount+tax_amount
FROM finance_supplier_credit_adjustment_journal WHERE action='REVERSE'
UNION ALL
SELECT organization_id,id,3,tax_account_id,'DEBIT',tax_amount
FROM finance_supplier_credit_adjustment_journal WHERE action='REVERSE' AND tax_amount>0
UNION ALL
SELECT organization_id,id,2,clearing_account_id,'CREDIT',carrying_amount
FROM finance_supplier_credit_adjustment_journal WHERE action='CLEAR_EXPENSE';


CREATE OR REPLACE VIEW finance_ap_ar_source_balance AS
WITH recognized_movements AS (
 SELECT organization_id,source_kind,source_journal_id,
        allocated_amount AS amount
 FROM finance_cash_allocation_effective
 UNION ALL
 SELECT organization_id,source_kind,source_journal_id,
        amount
 FROM finance_cash_voucher_record
 UNION ALL
 SELECT organization_id,'AP'::varchar,payable_journal_id,CASE WHEN correction_of IS NULL THEN -amount ELSE amount END FROM finance_supplier_payment_return_posted
), credit_used AS (
 SELECT organization_id,payable_journal_id,sum(carrying_amount+tax_amount) AS amount
 FROM finance_supplier_credit_posted credit
 WHERE NOT EXISTS (SELECT 1 FROM finance_supplier_credit_adjustment_posted reverse
     WHERE reverse.organization_id=credit.organization_id AND reverse.credit_id=credit.id AND reverse.action='REVERSE')
 GROUP BY organization_id,payable_journal_id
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
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at;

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
), facts AS (
    SELECT * FROM credit_facts UNION ALL SELECT * FROM bank_facts UNION ALL SELECT * FROM replacement_facts UNION ALL SELECT * FROM adjustment_facts
)
SELECT count(fact),count(*) FILTER(WHERE exception),
    encode(sha256(convert_to(coalesce(string_agg(fact,E'\n' ORDER BY fact COLLATE "C"),''),'UTF8')),'hex')
FROM scope LEFT JOIN facts ON true GROUP BY scope.id
$$;
