-- Commercial claims settle a dispatched-cost balance already posted to clearing.
ALTER TABLE finance_gl_account DROP CONSTRAINT finance_gl_account_account_kind_check;
ALTER TABLE finance_gl_account ADD CONSTRAINT finance_gl_account_account_kind_check CHECK(account_kind IN(
 'SUPPLIER_PAYABLE','EXPENSE','INVENTORY_ASSET','FIXED_ASSET','TAX_RECOVERABLE','OTHER_ASSET','CUSTOMER_RECEIVABLE',
 'SALES_REVENUE','TAX_PAYABLE','BANK_ASSET','CASH_ASSET','EMPLOYEE_ADVANCE_ASSET','EMPLOYEE_IMPREST_ASSET',
 'PAYROLL_EXPENSE','PAYROLL_PAYABLE','PAYROLL_DEDUCTION_PAYABLE','EQUITY','OTHER_LIABILITY','OTHER_INCOME','SUPPLIER_RECEIVABLE'));

ALTER TABLE finance_supplier_credit_adjustment_posted ADD UNIQUE (organization_id,id);

CREATE TABLE finance_supplier_claim_proposal (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    reversal_id uuid NOT NULL,
    action varchar(16) NOT NULL CHECK (action IN ('RECOGNIZE','REFUND','WRITE_OFF')),
    period_id uuid NOT NULL,
    account_id uuid NOT NULL,
    bank_line_id uuid,
    amount numeric(24,6) NOT NULL CHECK (amount>0),
    document_reference varchar(180) NOT NULL CHECK (length(btrim(document_reference))>=3 AND document_reference !~ '[[:cntrl:]]'),
    document_on date NOT NULL,
    reason varchar(500) NOT NULL CHECK (length(btrim(reason))>=8 AND reason !~ '[[:cntrl:]]'),
    policy_version integer NOT NULL CHECK (policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK (reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE (organization_id,id),
    FOREIGN KEY (organization_id,reversal_id) REFERENCES finance_supplier_credit_adjustment_posted(organization_id,id),
    FOREIGN KEY (organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY (organization_id,account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY (bank_line_id,organization_id) REFERENCES finance_bank_statement_intake_line(id,organization_id),
    CHECK ((action='REFUND') = (bank_line_id IS NOT NULL))
);
CREATE INDEX supplier_claim_proposal_register ON finance_supplier_claim_proposal(organization_id,prepared_at DESC);

CREATE TABLE finance_supplier_claim_posted (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    proposal_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    posted_by uuid NOT NULL REFERENCES user_identity(id),
    posted_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK (length(btrim(correlation_id))>0),
    FOREIGN KEY (organization_id,proposal_id) REFERENCES finance_supplier_claim_proposal(organization_id,id)
);
CREATE INDEX supplier_claim_posted_org ON finance_supplier_claim_posted(organization_id,posted_at DESC);
CREATE INDEX supplier_claim_proposal_source ON finance_supplier_claim_proposal(organization_id,reversal_id,action);
CREATE INDEX supplier_claim_proposal_bank ON finance_supplier_claim_proposal(organization_id,bank_line_id) WHERE bank_line_id IS NOT NULL;

CREATE VIEW finance_supplier_claim_journal AS
SELECT j.*,p.reversal_id,p.action,p.period_id,p.account_id,p.bank_line_id,p.amount,p.document_reference,p.document_on,
       p.reason,r.credit_id,r.payable_journal_id,r.currency,r.account_id AS clearing_account_id,
       c.supplier_organization_id,
       CASE WHEN p.action='RECOGNIZE' THEN r.account_id ELSE recognition.account_id END AS credit_account_id
FROM finance_supplier_claim_posted j
JOIN finance_supplier_claim_proposal p ON p.organization_id=j.organization_id AND p.id=j.proposal_id
JOIN finance_supplier_credit_adjustment_journal r ON r.organization_id=p.organization_id AND r.id=p.reversal_id AND r.action='REVERSE'
JOIN finance_supplier_credit_posted x ON x.organization_id=r.organization_id AND x.id=r.credit_id
JOIN finance_supplier_credit_note_intake c ON c.organization_id=x.organization_id AND c.id=x.note_id
LEFT JOIN LATERAL (
    SELECT rp.account_id FROM finance_supplier_claim_proposal rp
    JOIN finance_supplier_claim_posted rj ON rj.organization_id=rp.organization_id AND rj.proposal_id=rp.id
    WHERE rp.organization_id=p.organization_id AND rp.reversal_id=p.reversal_id AND rp.action='RECOGNIZE' AND p.action<>'RECOGNIZE'
) recognition ON true;

CREATE VIEW finance_supplier_claim_line AS
SELECT organization_id,id AS journal_id,1 AS line_number,account_id AS gl_account_id,'DEBIT'::varchar AS side,amount
FROM finance_supplier_claim_journal
UNION ALL
SELECT organization_id,id,2,credit_account_id,'CREDIT',amount FROM finance_supplier_claim_journal;

CREATE VIEW finance_supplier_claim_source AS
SELECT r.organization_id,r.id AS reversal_id,r.credit_id,r.payable_journal_id,r.currency,r.account_id AS clearing_account_id,
       r.carrying_amount,c.supplier_organization_id,s.display_name AS supplier,c.credit_note_reference,
       k.id AS recognition_id,k.account_id AS receivable_account_id,k.posted_at AS recognized_at,
       coalesce(k.posted_at,r.posted_at) AS opened_at,
       CASE WHEN k.id IS NULL THEN r.carrying_amount ELSE k.amount-coalesce(used.total,0) END AS available_amount
FROM finance_supplier_credit_adjustment_journal r
JOIN finance_gl_account a ON a.organization_id=r.organization_id AND a.id=r.account_id AND a.account_kind='OTHER_ASSET'
JOIN finance_supplier_credit_posted x ON x.organization_id=r.organization_id AND x.id=r.credit_id
JOIN finance_supplier_credit_note_intake c ON c.organization_id=x.organization_id AND c.id=x.note_id
JOIN organization s ON s.id=c.supplier_organization_id
LEFT JOIN finance_supplier_claim_journal k ON k.organization_id=r.organization_id AND k.reversal_id=r.id AND k.action='RECOGNIZE'
LEFT JOIN LATERAL (SELECT sum(j.amount) AS total FROM finance_supplier_claim_journal j
    WHERE j.organization_id=r.organization_id AND j.reversal_id=r.id AND j.action IN ('REFUND','WRITE_OFF')) used ON k.id IS NOT NULL
WHERE r.action='REVERSE' AND NOT EXISTS (
    SELECT 1 FROM finance_supplier_credit_adjustment_posted j
    WHERE j.organization_id=r.organization_id AND j.credit_id=r.credit_id AND j.action='CLEAR_EXPENSE');

CREATE VIEW finance_supplier_claim_basis AS
SELECT p.id AS proposal_id,p.action,p.period_id,p.account_id,p.bank_line_id,p.document_on,p.amount,s.*,
       bank.original_line_sha256
FROM finance_supplier_claim_proposal p
JOIN finance_supplier_claim_source s ON s.organization_id=p.organization_id AND s.reversal_id=p.reversal_id
JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id AND f.state='OPEN'
JOIN finance_gl_account a ON a.organization_id=p.organization_id AND a.id=p.account_id AND a.state='APPROVED'
    AND (a.currency IS NULL OR a.currency=s.currency)
LEFT JOIN finance_supplier_payment_return_bank_source bank ON bank.organization_id=p.organization_id AND bank.id=p.bank_line_id
WHERE p.document_on BETWEEN f.date_start AND f.date_end AND p.document_on >= (s.opened_at AT TIME ZONE 'UTC')::date
  AND p.amount<=s.available_amount
  AND NOT EXISTS (SELECT 1 FROM finance_supplier_claim_posted posted
      WHERE posted.organization_id=p.organization_id AND posted.proposal_id=p.id)
  AND NOT EXISTS (SELECT 1 FROM finance_gl_period_close z WHERE z.organization_id=f.organization_id AND z.period_id=f.id)
  AND ((p.action='RECOGNIZE' AND s.recognition_id IS NULL AND p.amount=s.carrying_amount AND a.account_kind='SUPPLIER_RECEIVABLE')
    OR (s.recognition_id IS NOT NULL AND EXISTS (
      SELECT 1 FROM finance_gl_account ar WHERE ar.organization_id=s.organization_id AND ar.id=s.receivable_account_id
        AND ar.account_kind='SUPPLIER_RECEIVABLE' AND ar.state='APPROVED' AND (ar.currency IS NULL OR ar.currency=s.currency))
      AND ((p.action='WRITE_OFF' AND a.account_kind='EXPENSE') OR
        (p.action='REFUND' AND a.account_kind='BANK_ASSET' AND a.treasury_bank_account_id=bank.account_id
          AND bank.currency=s.currency AND bank.booked_on>=(s.opened_at AT TIME ZONE 'UTC')::date
          AND bank.booked_on<=p.document_on AND bank.remaining_credit>=p.amount
          AND NOT EXISTS (SELECT 1 FROM finance_supplier_claim_proposal existing
            JOIN finance_supplier_claim_posted posted ON posted.organization_id=existing.organization_id AND posted.proposal_id=existing.id
            WHERE existing.organization_id=p.organization_id AND existing.reversal_id=p.reversal_id AND existing.bank_line_id=p.bank_line_id)))));

CREATE FUNCTION guard_supplier_claim_posting() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_supplier_claim_proposal;
        fiscal finance_gl_period;
        payable uuid;
        basis finance_supplier_claim_basis;
BEGIN
    SELECT * INTO STRICT p FROM finance_supplier_claim_proposal WHERE organization_id=NEW.organization_id AND id=NEW.proposal_id;
    SELECT r.payable_journal_id INTO payable FROM finance_supplier_credit_adjustment_journal r
        WHERE r.organization_id=p.organization_id AND r.id=p.reversal_id AND r.action='REVERSE';
    IF payable IS NULL THEN RAISE EXCEPTION 'Exact dispatch clearing journal required' USING ERRCODE='23514'; END IF;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=p.organization_id AND id=payable FOR UPDATE;
    IF p.bank_line_id IS NOT NULL THEN
        PERFORM 1 FROM finance_bank_statement_intake_line WHERE organization_id=p.organization_id AND id=p.bank_line_id FOR UPDATE;
    END IF;
    SELECT * INTO STRICT fiscal FROM finance_gl_period WHERE organization_id=p.organization_id AND id=p.period_id FOR UPDATE;
    SELECT * INTO basis FROM finance_supplier_claim_basis WHERE organization_id=p.organization_id AND proposal_id=p.id;
    IF NOT FOUND OR p.prepared_at>NEW.posted_at OR basis.opened_at>NEW.posted_at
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
CREATE TRIGGER supplier_claim_posting_guard BEFORE INSERT ON finance_supplier_claim_posted
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_claim_posting();
CREATE TRIGGER supplier_claim_posting_immutable BEFORE UPDATE OR DELETE ON finance_supplier_claim_posted
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_claim_posting_no_truncate BEFORE TRUNCATE ON finance_supplier_claim_posted
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_claim_proposal_immutable BEFORE UPDATE OR DELETE ON finance_supplier_claim_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_claim_proposal_no_truncate BEFORE TRUNCATE ON finance_supplier_claim_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE OR REPLACE VIEW finance_supplier_credit_adjustment_source AS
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
WHERE (r.id IS NULL OR (ca.id IS NOT NULL AND NOT EXISTS (
    SELECT 1 FROM finance_supplier_claim_proposal p
    JOIN finance_supplier_claim_posted j ON j.organization_id=p.organization_id AND j.proposal_id=p.id
    WHERE p.organization_id=r.organization_id AND p.reversal_id=r.id AND p.action='RECOGNIZE')))
  AND NOT EXISTS (SELECT 1 FROM finance_supplier_credit_adjustment_posted x
      WHERE x.organization_id=c.organization_id AND x.credit_id=c.id AND x.action='CLEAR_EXPENSE')
  AND NOT EXISTS (SELECT 1 FROM finance_ap_journal_reversal x
      WHERE x.organization_id=c.organization_id AND x.original_journal_id=c.payable_journal_id);

CREATE OR REPLACE VIEW finance_bank_committed_usage AS
 SELECT organization_id,bank_statement_line_id,allocated_amount AS amount FROM finance_cash_allocation_effective
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_employee_funding_record
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_employee_settlement_record WHERE bank_statement_line_id IS NOT NULL
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_expense_reimbursement_record
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_payroll_bank_usage
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_financing_receipt_record
 UNION ALL SELECT organization_id,bank_statement_line_id,CASE WHEN correction_of IS NULL THEN amount ELSE -amount END FROM finance_supplier_payment_return_posted
 UNION ALL SELECT organization_id,bank_line_id,amount FROM finance_supplier_claim_journal WHERE action='REFUND';

CREATE OR REPLACE VIEW finance_bank_reconciliation_snapshot AS
WITH recognized_bank_events AS (
 SELECT organization_id,bank_statement_line_id,id AS event_id,
        source_kind || '_JOURNAL' AS source_kind,
        source_journal_id AS source_id,
        allocated_amount::numeric(24,6) AS amount
 FROM finance_cash_allocation_effective
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,
        ('FUNDING_' || draft_kind)::varchar AS source_kind,
        employee_draft_id AS source_id,amount::numeric(24,6)
 FROM finance_employee_funding_record
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,
        ('SETTLEMENT_' || action)::varchar AS source_kind,
        funding_record_id AS source_id,amount::numeric(24,6)
 FROM finance_employee_settlement_record
 WHERE bank_statement_line_id IS NOT NULL
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,
        'EXPENSE_REIMBURSEMENT' AS source_kind,
        expense_draft_id AS source_id,amount::numeric(24,6)
 FROM finance_expense_reimbursement_record
 UNION ALL
 SELECT e.organization_id,e.bank_statement_line_id,e.id,
        ('PAYROLL_' || e.action)::varchar AS source_kind,
        e.instruction_id AS source_id,e.amount::numeric(24,6)
 FROM finance_payroll_result_event e
 WHERE e.bank_statement_line_id IS NOT NULL AND NOT EXISTS(
   SELECT 1 FROM finance_payroll_result_event correction
   WHERE correction.organization_id=e.organization_id AND correction.corrects_event_id=e.id)
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,CASE WHEN movement_kind='RECEIPT' THEN 'FINANCING_RECEIPT' ELSE 'FINANCING_REPAYMENT' END AS source_kind,
        financing_source_id AS source_id,amount::numeric(24,6)
 FROM finance_financing_receipt_record
 UNION ALL
 SELECT organization_id,bank_statement_line_id,id,CASE WHEN correction_of IS NULL THEN 'SUPPLIER_PAYMENT_RETURN' ELSE 'SUPPLIER_PAYMENT_RETURN_CORRECTION' END,
    original_payment_journal_id,CASE WHEN correction_of IS NULL THEN amount ELSE -amount END
 FROM finance_supplier_payment_return_posted
 UNION ALL
 SELECT organization_id,bank_line_id,id,'SUPPLIER_COMMERCIAL_REFUND',reversal_id,amount
 FROM finance_supplier_claim_journal WHERE action='REFUND'
), matching AS (
 SELECT organization_id,bank_statement_line_id,
        sum(amount)::numeric(24,6) AS matched_amount,
        string_agg(concat_ws(':',event_id,source_kind,source_id,amount),
          '+' ORDER BY event_id) AS match_sources
 FROM recognized_bank_events
 GROUP BY organization_id,bank_statement_line_id
)
SELECT h.organization_id,h.id AS intake_id,h.account_id,h.statement_sha256,
       h.statement_lines_sha256,h.currency,h.opening_balance,h.closing_balance,
       h.expected_line_count,
       count(b.id)::bigint AS actual_line_count,
       coalesce(sum(b.amount) FILTER (WHERE b.flow='CREDIT'),0)::numeric(24,6) AS total_credit,
       coalesce(sum(b.amount) FILTER (WHERE b.flow='DEBIT'),0)::numeric(24,6) AS total_debit,
       coalesce(sum(coalesce(m.matched_amount,0)),0)::numeric(24,6) AS total_matched,
       coalesce(bool_and(coalesce(m.matched_amount,0)=b.amount),false) AS fully_matched,
       encode(sha256(convert_to(
         coalesce(string_agg(concat_ws(':',
           b.id,b.external_transaction_id,b.booked_on,b.flow,b.currency,
           b.amount,b.original_line_sha256,coalesce(m.matched_amount,0),
           coalesce(m.match_sources,'NONE')),
           '|' ORDER BY b.id),'EMPTY'),'UTF8')),'hex') AS match_sha256
FROM finance_bank_statement_intake h
JOIN finance_bank_statement_intake_line b
 ON b.organization_id=h.organization_id AND b.intake_id=h.id
LEFT JOIN matching m ON m.organization_id=b.organization_id
 AND m.bank_statement_line_id=b.id
GROUP BY h.organization_id,h.id;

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
    j.account_id,j.credit_account_id,j.bank_line_id,j.currency,j.amount)
 FROM finance_supplier_claim_journal j WHERE j.organization_id=p.organization_id AND j.period_id=p.id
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
), commercial_facts AS (
    SELECT jsonb_build_array('COMMERCIAL_CLAIM',j.id,j.reversal_id,j.approval_request_id,j.action,j.document_reference,
        j.document_on,j.account_id,j.credit_account_id,j.currency,j.amount,j.period_id,j.bank_line_id,b.original_line_sha256)::text AS fact,
        a.id IS NULL OR i.journal_id IS NULL OR i.line_count<>2 OR i.invalid_line_count<>0
          OR i.debit<>j.amount OR i.credit<>j.amount
          OR (j.action='REFUND' AND (b.id IS NULL OR b.flow<>'CREDIT' OR b.currency<>j.currency OR b.amount<j.amount)) AS exception
    FROM finance_supplier_claim_journal j JOIN periods period ON period.id=j.period_id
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
