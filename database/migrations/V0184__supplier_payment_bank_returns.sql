ALTER TABLE finance_supplier_payment_event ADD UNIQUE(id,organization_id);
CREATE TABLE finance_supplier_payment_return_proposal (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    original_event_id uuid NOT NULL,
    bank_statement_line_id uuid NOT NULL,
    amount numeric(24,6) NOT NULL CHECK(amount>0),
    reason varchar(180) NOT NULL CHECK(length(btrim(reason)) BETWEEN 8 AND 180),
    bank_line_fingerprint char(64) NOT NULL CHECK(bank_line_fingerprint ~ '^[0-9a-f]{64}$'),
    subject_version bigint NOT NULL CHECK(subject_version>0),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL,
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE(id,organization_id),
    FOREIGN KEY(original_event_id,organization_id) REFERENCES finance_supplier_payment_event(id,organization_id),
    FOREIGN KEY(bank_statement_line_id,organization_id) REFERENCES finance_bank_statement_intake_line(id,organization_id),
    FOREIGN KEY(reviewer_binding_id,organization_id) REFERENCES approval_authority_binding(id,organization_id)
);

CREATE TABLE finance_supplier_payment_return_posted (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    proposal_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    payable_journal_id uuid NOT NULL,
    original_payment_journal_id uuid NOT NULL,
    bank_statement_line_id uuid NOT NULL,
    period_id uuid NOT NULL,
    bank_account_id uuid NOT NULL,
    payable_account_id uuid NOT NULL,
    amount numeric(24,6) NOT NULL CHECK(amount>0),
    currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
    posted_by uuid NOT NULL REFERENCES user_identity(id),
    posted_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK(length(btrim(correlation_id))>0),
    FOREIGN KEY(proposal_id,organization_id) REFERENCES finance_supplier_payment_return_proposal(id,organization_id),
    FOREIGN KEY(organization_id,payable_journal_id) REFERENCES finance_ap_posted_journal(organization_id,id),
    FOREIGN KEY(organization_id,original_payment_journal_id) REFERENCES finance_settlement_gl_journal(organization_id,id),
    FOREIGN KEY(bank_statement_line_id,organization_id) REFERENCES finance_bank_statement_intake_line(id,organization_id),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY(organization_id,bank_account_id) REFERENCES finance_gl_account(organization_id,id),
    FOREIGN KEY(organization_id,payable_account_id) REFERENCES finance_gl_account(organization_id,id)
);
CREATE INDEX supplier_payment_return_ap ON finance_supplier_payment_return_posted(organization_id,payable_journal_id);
CREATE INDEX supplier_payment_return_original ON finance_supplier_payment_return_posted(organization_id,original_payment_journal_id);
CREATE INDEX supplier_payment_return_bank ON finance_supplier_payment_return_posted(organization_id,bank_statement_line_id);

CREATE VIEW finance_supplier_payment_return_line AS
 SELECT organization_id,id AS journal_id,1 AS line_number,bank_account_id AS gl_account_id,'DEBIT'::varchar AS side,amount
 FROM finance_supplier_payment_return_posted
 UNION ALL
 SELECT organization_id,id,2,payable_account_id,'CREDIT',amount FROM finance_supplier_payment_return_posted;

CREATE VIEW finance_supplier_payment_refundable_debit AS
SELECT e.organization_id,e.id AS event_id,i.payable_journal_id,j.id AS original_payment_journal_id,i.bank_account_id AS bank_register_id,
    j.credit_account_id AS bank_account_id,j.debit_account_id AS payable_account_id,j.currency,j.amount AS original_amount,
    b.booked_on,b.external_transaction_id AS original_reference,o.display_name AS supplier,
    j.amount-coalesce(r.amount,0) AS remaining_return
FROM finance_supplier_payment_event e
JOIN finance_supplier_payment_instruction i ON i.id=e.instruction_id AND i.organization_id=e.organization_id
JOIN finance_cash_allocation_effective a ON a.id=e.allocation_id AND a.organization_id=e.organization_id
    AND a.source_kind='AP' AND a.source_journal_id=i.payable_journal_id AND a.currency=i.currency
JOIN finance_bank_statement_intake_line b ON b.organization_id=a.organization_id AND b.id=a.bank_statement_line_id
    AND b.account_id=i.bank_account_id AND b.flow='DEBIT' AND b.currency=a.currency
JOIN finance_settlement_gl_journal j ON j.organization_id=a.organization_id AND j.source_id=a.id AND j.amount=a.allocated_amount
    AND j.source_type='BANK_ALLOCATION' AND j.source_kind='AP' AND j.source_journal_id=i.payable_journal_id AND j.currency=a.currency
JOIN finance_ap_ar_source_balance source ON source.journal_id=i.payable_journal_id AND source.organization_id=i.organization_id AND source.source_kind='AP'
JOIN organization o ON o.id=source.counterparty_id
LEFT JOIN LATERAL (SELECT sum(p.amount) AS amount FROM finance_supplier_payment_return_posted p
    WHERE p.organization_id=e.organization_id AND p.original_payment_journal_id=j.id) r ON true
WHERE e.event_type='BANK_DEBIT_CONFIRMED'
    AND NOT EXISTS(SELECT 1 FROM finance_ap_journal_reversal v WHERE v.organization_id=j.organization_id AND v.original_journal_id=i.payable_journal_id);

CREATE VIEW finance_supplier_payment_return_bank_source AS
SELECT b.organization_id,b.id,b.account_id,b.currency,b.booked_on,b.external_transaction_id,b.original_line_sha256,
    b.amount-coalesce(u.used,0) AS remaining_credit
FROM finance_bank_statement_intake_line b
JOIN finance_bank_statement_intake h ON h.organization_id=b.organization_id AND h.id=b.intake_id AND h.account_id=b.account_id
JOIN finance_bank_account_register a ON a.organization_id=b.organization_id AND a.id=b.account_id AND a.state='APPROVED' AND a.currency=b.currency
LEFT JOIN LATERAL (SELECT sum(x.amount) AS used FROM finance_bank_committed_usage x
    WHERE x.organization_id=b.organization_id AND x.bank_statement_line_id=b.id) u ON true
WHERE b.flow='CREDIT' AND NOT EXISTS (SELECT 1 FROM finance_gl_opening_journal o WHERE o.organization_id=b.organization_id
    AND o.currency=b.currency AND b.booked_on<o.opening_date);

CREATE FUNCTION guard_supplier_payment_return_posted() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_supplier_payment_return_proposal;
        debit finance_supplier_payment_refundable_debit;
        bank finance_supplier_payment_return_bank_source;
        fiscal finance_gl_period;
BEGIN
    SELECT * INTO STRICT p FROM finance_supplier_payment_return_proposal WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.payable_journal_id FOR UPDATE;
    PERFORM 1 FROM finance_bank_statement_intake_line WHERE organization_id=NEW.organization_id AND id=NEW.bank_statement_line_id FOR UPDATE;
    SELECT * INTO fiscal FROM finance_gl_period WHERE organization_id=NEW.organization_id AND id=NEW.period_id FOR UPDATE;
    IF NOT FOUND OR fiscal.state<>'OPEN' OR (NEW.posted_at AT TIME ZONE 'UTC')::date NOT BETWEEN fiscal.date_start AND fiscal.date_end
        OR EXISTS(SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=fiscal.organization_id AND c.period_id=fiscal.id)
    THEN RAISE EXCEPTION 'Bank payment return requires an open fiscal period' USING ERRCODE='23514'; END IF;
    SELECT * INTO debit FROM finance_supplier_payment_refundable_debit WHERE organization_id=p.organization_id AND event_id=p.original_event_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Original confirmed supplier debit is unavailable' USING ERRCODE='23514'; END IF;
    SELECT * INTO bank FROM finance_supplier_payment_return_bank_source WHERE organization_id=NEW.organization_id AND id=NEW.bank_statement_line_id;
    IF NOT FOUND OR NEW.bank_statement_line_id<>p.bank_statement_line_id OR bank.original_line_sha256<>p.bank_line_fingerprint
        OR bank.account_id<>debit.bank_register_id OR bank.currency<>debit.currency OR bank.booked_on<debit.booked_on
        OR bank.booked_on>(NEW.posted_at AT TIME ZONE 'UTC')::date OR NEW.amount<>p.amount OR NEW.amount>bank.remaining_credit
        OR NEW.amount>debit.remaining_return OR NEW.posted_at<p.prepared_at
        OR (NEW.payable_journal_id,NEW.original_payment_journal_id,NEW.bank_account_id,NEW.payable_account_id,NEW.currency)
       IS DISTINCT FROM (debit.payable_journal_id,debit.original_payment_journal_id,debit.bank_account_id,debit.payable_account_id,debit.currency)
    THEN RAISE EXCEPTION 'Payment return must match the exact original debit and remaining imported credit' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id
        JOIN approval_authority_binding b ON b.organization_id=p.organization_id AND b.id=p.reviewer_binding_id AND b.principal_user_id=d.actor_user_id
        WHERE a.id=NEW.approval_request_id AND a.organization_id=p.organization_id AND a.subject_id=p.id
          AND a.subject_type='FINANCE_SUPPLIER_PAYMENT_RETURN' AND a.policy_key='FINANCE_SUPPLIER_PAYMENT_RETURN_REVIEW'
          AND a.subject_version=p.subject_version AND a.policy_version=p.policy_version AND a.requester_user_id=p.prepared_by
          AND a.state='APPROVED' AND a.completed_at<=NEW.posted_at AND d.decision='APPROVE' AND d.subject_version=p.subject_version
          AND d.actor_user_id<>p.prepared_by AND NEW.posted_by NOT IN (p.prepared_by,d.actor_user_id)
    ) OR (SELECT count(*) FROM finance_gl_account a WHERE a.organization_id=NEW.organization_id AND a.state='APPROVED'
        AND (a.currency IS NULL OR a.currency=NEW.currency) AND (
            (a.id=NEW.bank_account_id AND a.account_kind='BANK_ASSET' AND a.treasury_bank_account_id=bank.account_id)
            OR (a.id=NEW.payable_account_id AND a.account_kind='SUPPLIER_PAYABLE')))<>2
    THEN RAISE EXCEPTION 'Exact independently approved bank return and original accounts required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_payment_return_post_guard BEFORE INSERT ON finance_supplier_payment_return_posted
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_payment_return_posted();

CREATE FUNCTION guard_allocation_void_after_supplier_bank_return() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE original uuid;
BEGIN
    IF NEW.source_kind<>'AP' THEN RETURN NEW; END IF;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.source_journal_id FOR UPDATE;
    SELECT j.id INTO original FROM finance_settlement_gl_journal j WHERE j.organization_id=NEW.organization_id
        AND j.source_type='BANK_ALLOCATION' AND j.source_id=NEW.original_record_id;
    IF EXISTS(SELECT 1 FROM finance_supplier_payment_return_posted r WHERE r.organization_id=NEW.organization_id AND r.original_payment_journal_id=original)
    THEN RAISE EXCEPTION 'A returned physical payment cannot be voided as a mistaken bank match' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_return_allocation_void_guard BEFORE INSERT ON finance_cash_allocation_void_record
    FOR EACH ROW EXECUTE FUNCTION guard_allocation_void_after_supplier_bank_return();

CREATE TRIGGER supplier_payment_return_proposal_immutable BEFORE UPDATE OR DELETE ON finance_supplier_payment_return_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_payment_return_posted_immutable BEFORE UPDATE OR DELETE ON finance_supplier_payment_return_posted
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_payment_return_posted_no_truncate BEFORE TRUNCATE ON finance_supplier_payment_return_posted
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();


CREATE OR REPLACE VIEW finance_bank_committed_usage AS
 SELECT organization_id,bank_statement_line_id,allocated_amount AS amount FROM finance_cash_allocation_effective
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_employee_funding_record
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_employee_settlement_record WHERE bank_statement_line_id IS NOT NULL
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_expense_reimbursement_record
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_payroll_bank_usage
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_financing_receipt_record
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_supplier_payment_return_posted;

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
 SELECT organization_id,bank_statement_line_id,id,'SUPPLIER_PAYMENT_RETURN',original_payment_journal_id,amount
 FROM finance_supplier_payment_return_posted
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
 SELECT organization_id,'AP'::varchar,payable_journal_id,-amount FROM finance_supplier_payment_return_posted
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
     r.bank_statement_line_id,r.bank_account_id,r.payable_account_id,r.amount,r.currency)
 FROM finance_supplier_payment_return_posted r WHERE r.organization_id=p.organization_id AND r.period_id=p.id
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
 GROUP BY j.organization_id,j.period_id,j.id,j.currency,j.posted_at;

CREATE OR REPLACE FUNCTION finance_cash_allocation_record_guard()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_cash_allocation_proposal%ROWTYPE;
        bank finance_bank_statement_intake_line%ROWTYPE;
        source_amount numeric(24,6);
        source_currency char(3);
        source_hash char(64);
        old_source_total numeric(24,6);
        old_bank_total numeric(24,6);
        old_cash_total numeric;
        source_matched uuid;
        evidence finance_bank_statement_intake%ROWTYPE;
BEGIN
 SELECT * INTO p FROM finance_cash_allocation_proposal
   WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
 IF p.id IS NULL OR p.source_kind<>NEW.source_kind
    OR p.source_journal_id<>NEW.source_journal_id
    OR p.bank_statement_line_id<>NEW.bank_statement_line_id
    OR p.currency<>NEW.currency OR p.allocated_amount<>NEW.allocated_amount
    OR p.approval_subject_version<>NEW.approval_subject_version
    OR p.policy_key<>NEW.policy_key
    OR p.prepared_by_user_id=NEW.recorded_by_user_id THEN
  RAISE EXCEPTION 'Cash allocation must exactly match prepared immutable proposal'
   USING ERRCODE='23514';
 END IF;
  SELECT j.id,j.gross_amount,j.currency,j.ledger_fingerprint_sha256
 INTO source_matched,source_amount,source_currency,source_hash
 FROM finance_lock_obligation_source(NEW.organization_id,NEW.source_kind,NEW.source_journal_id) j;
 IF NEW.source_kind='AP' AND EXISTS(
   SELECT 1 FROM finance_ap_journal_reversal r
   WHERE r.organization_id=NEW.organization_id
     AND r.original_journal_id=NEW.source_journal_id
 ) THEN
   RAISE EXCEPTION 'Reversed AP cannot be linked to new bank payment'
     USING ERRCODE='23514';
 END IF;
 IF source_matched IS NULL OR source_currency<>NEW.currency
    OR source_hash<>p.source_journal_sha256 THEN
  RAISE EXCEPTION 'Original posted accounting journal required'
    USING ERRCODE='23514';
 END IF;
 SELECT * INTO bank FROM finance_bank_statement_intake_line
  WHERE id=NEW.bank_statement_line_id AND organization_id=NEW.organization_id
  FOR UPDATE;
 SELECT * INTO evidence FROM finance_bank_statement_intake
  WHERE id=bank.intake_id AND organization_id=NEW.organization_id;
 IF bank.id IS NULL OR evidence.id IS NULL
    OR evidence.statement_sha256<>p.bank_statement_sha256
    OR bank.currency<>NEW.currency OR EXISTS(SELECT 1 FROM finance_gl_opening_obligation o
       WHERE o.organization_id=NEW.organization_id AND o.source_kind=NEW.source_kind AND o.id=NEW.source_journal_id
         AND bank.booked_on<o.opening_date) OR
    (NEW.source_kind='AR' AND bank.flow<>'CREDIT') OR
    (NEW.source_kind='AP' AND bank.flow<>'DEBIT') THEN
   RAISE EXCEPTION 'Verified company bank credit/debit required'
     USING ERRCODE='23514';
 END IF;
 SELECT coalesce(sum(allocated_amount),0) INTO old_source_total
 FROM finance_cash_allocation_effective
 WHERE organization_id=NEW.organization_id AND source_kind=NEW.source_kind
   AND source_journal_id=NEW.source_journal_id;
  SELECT coalesce(sum(amount),0) INTO old_bank_total
 FROM finance_bank_committed_usage WHERE organization_id=NEW.organization_id AND bank_statement_line_id=NEW.bank_statement_line_id;
 SELECT coalesce(sum(amount),0) INTO old_cash_total
 FROM finance_cash_voucher_record WHERE organization_id=NEW.organization_id AND source_kind=NEW.source_kind
   AND source_journal_id=NEW.source_journal_id;
 IF (CASE WHEN NEW.source_kind='AP' THEN coalesce((
       SELECT outstanding_amount FROM finance_ap_ar_source_balance b WHERE b.organization_id=NEW.organization_id
         AND b.source_kind='AP' AND b.journal_id=NEW.source_journal_id AND NOT b.reversed
     ),0)<NEW.allocated_amount ELSE old_source_total+old_cash_total+NEW.allocated_amount>source_amount END)
    OR old_bank_total+NEW.allocated_amount>bank.amount THEN
  RAISE EXCEPTION 'Source, bank or employee funding cannot be over-allocated'
    USING ERRCODE='23514';
 END IF;
 -- All policy, separation and decision checks must belong to the
 -- same exact approved request. Avoid PL/pgSQL record/SQL alias ambiguity
 -- in nested EXISTS during the actual BEFORE INSERT trigger.
 IF NOT EXISTS (
   SELECT 1 FROM approval_request approved_request
   WHERE approved_request.id=NEW.approval_request_id
     AND approved_request.organization_id=NEW.organization_id
     AND approved_request.state='APPROVED'
     AND approved_request.subject_type='FINANCE_AP_AR_CASH_ALLOCATION'
     AND approved_request.subject_id=p.id
     AND approved_request.subject_version=p.approval_subject_version
     AND approved_request.policy_key=p.policy_key
     AND approved_request.requester_user_id=p.prepared_by_user_id
     AND approved_request.requester_user_id<>NEW.recorded_by_user_id
     AND approved_request.completed_at IS NOT NULL
     AND approved_request.completed_at<=NEW.recorded_at
     AND EXISTS (
       SELECT 1 FROM approval_decision decision_row
       WHERE decision_row.approval_request_id=approved_request.id
         AND decision_row.decision='APPROVE'
         AND decision_row.subject_version=approved_request.subject_version
         AND decision_row.actor_user_id<>approved_request.requester_user_id
         AND decision_row.actor_user_id<>NEW.recorded_by_user_id
     )
     AND EXISTS (
       SELECT 1 FROM approval_policy_version active_policy
       WHERE active_policy.organization_id=NEW.organization_id
         AND active_policy.policy_key=approved_request.policy_key
         AND active_policy.version_number=approved_request.policy_version
         AND active_policy.lifecycle_state='ACTIVE'
         AND active_policy.approval_required=true
         AND active_policy.step_mode='SINGLE'
         AND active_policy.effective_from<=NEW.recorded_at
         AND (active_policy.effective_to IS NULL
              OR active_policy.effective_to>NEW.recorded_at)
     )
 ) THEN
   RAISE EXCEPTION 'Independent original-bound bank allocation approval required'
     USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END; $$;

CREATE OR REPLACE FUNCTION finance_cash_voucher_guard()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_cash_voucher_proposal%ROWTYPE;
        b finance_cashbox_register%ROWTYPE;
        a approval_request%ROWTYPE;
        src_hash char(64);
        src_amount numeric(24,6);
        src_currency char(3);
        total_bank numeric(24,6);
        total_cash numeric(24,6);
        current_cash numeric(24,6);
BEGIN
 SELECT * INTO p FROM finance_cash_voucher_proposal
 WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
 IF p.id IS NULL OR p.cashbox_id<>NEW.cashbox_id
   OR p.source_kind<>NEW.source_kind
   OR p.source_journal_id<>NEW.source_journal_id
   OR p.direction<>NEW.direction OR p.amount<>NEW.amount
   OR p.currency<>NEW.currency OR p.prepared_by_user_id=NEW.recorded_by_user_id THEN
  RAISE EXCEPTION 'Cash voucher must equal immutable reviewed proposal'
   USING ERRCODE='23514';
 END IF;
 -- All bank and cash allocation writers serialize on the source journal
 -- BEFORE locking their cash carrier (bank statement line / cashbox).
  SELECT gross_amount,currency,ledger_fingerprint_sha256 INTO src_amount,src_currency,src_hash
 FROM finance_lock_obligation_source(NEW.organization_id,NEW.source_kind,NEW.source_journal_id);
 IF NEW.source_kind='AP' AND EXISTS(SELECT 1 FROM finance_ap_journal_reversal r
     WHERE r.organization_id=NEW.organization_id AND r.original_journal_id=NEW.source_journal_id)
 THEN RAISE EXCEPTION 'Cannot cash-pay reversed supplier payable' USING ERRCODE='23514'; END IF;
 IF EXISTS(SELECT 1 FROM finance_gl_opening_obligation o WHERE o.organization_id=NEW.organization_id
     AND o.source_kind=NEW.source_kind AND o.id=NEW.source_journal_id AND (NEW.recorded_at AT TIME ZONE 'UTC')::date<o.opening_date)
 THEN RAISE EXCEPTION 'Cannot allocate a pre-cutover cash voucher to an opening obligation' USING ERRCODE='23514'; END IF;

 SELECT * INTO b FROM finance_cashbox_register
  WHERE id=NEW.cashbox_id AND organization_id=NEW.organization_id FOR UPDATE;
 IF b.id IS NULL OR b.status<>'ACTIVE' OR b.currency<>NEW.currency
    OR b.custodian_user_id<>NEW.recorded_by_user_id
    OR src_amount IS NULL OR src_currency<>NEW.currency
    OR src_hash<>p.source_ledger_sha256 THEN
  RAISE EXCEPTION 'Approved company cashbox custodian and source required'
    USING ERRCODE='23514';
 END IF;
 IF (NEW.source_kind='AR' AND NEW.direction<>'RECEIPT') OR
    (NEW.source_kind='AP' AND NEW.direction<>'PAYMENT') THEN
  RAISE EXCEPTION 'Cash voucher direction contradicts accounting source'
   USING ERRCODE='23514';
 END IF;
 IF NOT EXISTS(
  SELECT 1 FROM evidence e
  JOIN evidence_upload_session u ON u.evidence_id=e.id
  WHERE e.id=NEW.custody_evidence_id AND e.organization_id=NEW.organization_id
    AND e.target_type='FINANCE_CASH_VOUCHER'
    AND e.target_id=p.id AND e.storage_state='READY'
    AND u.state='READY' AND e.finalized_at IS NOT NULL
    AND u.finalized_at IS NOT NULL AND e.sha256=u.expected_sha256
    AND e.size_bytes=u.expected_size_bytes
    AND e.object_key_ref IS NOT NULL
    AND e.client_visibility_mode='INTERNAL_ONLY'
 ) THEN
  RAISE EXCEPTION 'Physical signed receipt/payment custody evidence required'
   USING ERRCODE='23514';
 END IF;
 SELECT COALESCE(SUM(allocated_amount),0) INTO total_bank
  FROM finance_cash_allocation_effective
  WHERE organization_id=NEW.organization_id AND source_kind=NEW.source_kind
    AND source_journal_id=NEW.source_journal_id;
 SELECT COALESCE(SUM(amount),0) INTO total_cash
  FROM finance_cash_voucher_record
  WHERE organization_id=NEW.organization_id AND source_kind=NEW.source_kind
    AND source_journal_id=NEW.source_journal_id;
 IF (CASE WHEN NEW.source_kind='AP' THEN coalesce((
        SELECT outstanding_amount FROM finance_ap_ar_source_balance b WHERE b.organization_id=NEW.organization_id
          AND b.source_kind='AP' AND b.journal_id=NEW.source_journal_id AND NOT b.reversed
     ),0)<NEW.amount ELSE total_bank+total_cash+NEW.amount>src_amount END) THEN
  RAISE EXCEPTION 'Cash and bank together exceed source invoice'
   USING ERRCODE='23514';
 END IF;
 SELECT COALESCE(SUM(CASE WHEN direction='RECEIPT' THEN amount ELSE -amount END),0)
 INTO current_cash FROM finance_cash_voucher_record
  WHERE organization_id=NEW.organization_id AND cashbox_id=NEW.cashbox_id;
 IF NEW.direction='PAYMENT' AND
    b.opening_balance+current_cash<NEW.amount THEN
  RAISE EXCEPTION 'Cashbox cannot pay money it does not hold'
   USING ERRCODE='23514';
 END IF;
 SELECT * INTO a FROM approval_request
 WHERE id=NEW.approval_request_id AND organization_id=NEW.organization_id;
 IF a.id IS NULL OR a.state<>'APPROVED'
   OR a.subject_type<>'FINANCE_CASH_VOUCHER'
   OR a.subject_id<>p.id OR a.subject_version<>p.approval_subject_version
   OR a.policy_key<>p.policy_key
   OR a.requester_user_id<>p.prepared_by_user_id
   OR a.completed_at IS NULL OR a.completed_at>NEW.recorded_at
   OR a.requester_user_id=NEW.recorded_by_user_id
   OR NOT EXISTS(
      SELECT 1 FROM approval_decision d
      WHERE d.approval_request_id=a.id AND d.decision='APPROVE'
        AND d.subject_version=a.subject_version
        AND d.actor_user_id<>p.prepared_by_user_id
        AND d.actor_user_id<>NEW.recorded_by_user_id)
   OR NOT EXISTS(
      SELECT 1 FROM approval_policy_version v
      WHERE v.organization_id=NEW.organization_id AND v.policy_key=a.policy_key
        AND v.version_number=a.policy_version
        AND v.lifecycle_state='ACTIVE' AND v.approval_required=true
        AND v.step_mode='SINGLE' AND v.effective_from<=NEW.recorded_at
        AND (v.effective_to IS NULL OR v.effective_to>NEW.recorded_at)
   ) THEN
   RAISE EXCEPTION 'Independent approved receipt/payment with custody required'
     USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END; $$;
