-- Correction reverses the accounting allocation against the imported credit.
-- The original bank statement line and return journal remain immutable.
ALTER TABLE finance_supplier_payment_return_posted ADD UNIQUE(id,organization_id);
ALTER TABLE finance_supplier_payment_return_proposal ADD COLUMN correction_of uuid,
    ADD FOREIGN KEY(correction_of,organization_id) REFERENCES finance_supplier_payment_return_posted(id,organization_id);
ALTER TABLE finance_supplier_payment_return_posted ADD COLUMN correction_of uuid,
    ADD FOREIGN KEY(correction_of,organization_id) REFERENCES finance_supplier_payment_return_posted(id,organization_id),
    ADD CHECK(correction_of IS NULL OR correction_of<>id);
CREATE INDEX supplier_bank_return_corrections ON finance_supplier_payment_return_posted(organization_id,correction_of)
    WHERE correction_of IS NOT NULL;

CREATE VIEW finance_supplier_payment_return_correction_basis AS
SELECT x.organization_id,x.id AS original_return_id,p.original_event_id,x.bank_statement_line_id,x.payable_journal_id,
    x.original_payment_journal_id,x.payable_account_id,x.bank_account_id,x.currency,p.bank_line_fingerprint,
    line.booked_on,line.account_id AS bank_register_id,x.posted_at,x.amount-coalesce(corrected.amount,0) AS remaining_return,
    b.outstanding_amount-coalesce(in_flight.amount,0) AS available_payable
FROM finance_supplier_payment_return_posted x
JOIN finance_supplier_payment_return_proposal p ON p.organization_id=x.organization_id AND p.id=x.proposal_id
JOIN finance_bank_statement_intake_line line ON line.organization_id=x.organization_id AND line.id=x.bank_statement_line_id
    AND line.original_line_sha256=p.bank_line_fingerprint AND line.flow='CREDIT' AND line.currency=x.currency
JOIN finance_ap_ar_source_balance b ON b.organization_id=x.organization_id AND b.journal_id=x.payable_journal_id
    AND b.source_kind='AP' AND NOT b.reversed AND b.currency=x.currency
LEFT JOIN LATERAL(SELECT sum(c.amount) AS amount FROM finance_supplier_payment_return_posted c
    WHERE c.organization_id=x.organization_id AND c.correction_of=x.id) corrected ON true
LEFT JOIN LATERAL(SELECT sum(i.reserved_amount) AS amount FROM finance_supplier_instruction_control i
    WHERE i.organization_id=x.organization_id AND i.payable_journal_id=x.payable_journal_id AND i.handoff_recorded) in_flight ON true
WHERE x.correction_of IS NULL;

CREATE OR REPLACE VIEW finance_supplier_payment_return_line AS
SELECT organization_id,id AS journal_id,1 AS line_number,bank_account_id AS gl_account_id,
    CASE WHEN correction_of IS NULL THEN 'DEBIT' ELSE 'CREDIT' END::varchar AS side,amount
FROM finance_supplier_payment_return_posted
UNION ALL
SELECT organization_id,id,2,payable_account_id,
    CASE WHEN correction_of IS NULL THEN 'CREDIT' ELSE 'DEBIT' END::varchar,amount
FROM finance_supplier_payment_return_posted;


CREATE OR REPLACE VIEW finance_supplier_payment_refundable_debit AS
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
LEFT JOIN LATERAL (SELECT sum(CASE WHEN p.correction_of IS NULL THEN p.amount ELSE -p.amount END) AS amount FROM finance_supplier_payment_return_posted p
    WHERE p.organization_id=e.organization_id AND p.original_payment_journal_id=j.id) r ON true
WHERE e.event_type='BANK_DEBIT_CONFIRMED'
    AND NOT EXISTS(SELECT 1 FROM finance_ap_journal_reversal v WHERE v.organization_id=j.organization_id AND v.original_journal_id=i.payable_journal_id);

CREATE OR REPLACE VIEW finance_bank_committed_usage AS
 SELECT organization_id,bank_statement_line_id,allocated_amount AS amount FROM finance_cash_allocation_effective
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_employee_funding_record
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_employee_settlement_record WHERE bank_statement_line_id IS NOT NULL
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_expense_reimbursement_record
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_payroll_bank_usage
 UNION ALL SELECT organization_id,bank_statement_line_id,amount FROM finance_financing_receipt_record
 UNION ALL SELECT organization_id,bank_statement_line_id,CASE WHEN correction_of IS NULL THEN amount ELSE -amount END FROM finance_supplier_payment_return_posted;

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
 SELECT organization_id,'AP'::varchar,payable_journal_id,CASE WHEN correction_of IS NULL THEN -amount ELSE amount END FROM finance_supplier_payment_return_posted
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

CREATE OR REPLACE FUNCTION guard_supplier_payment_return_posted() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_supplier_payment_return_proposal;
        debit finance_supplier_payment_refundable_debit;
        bank finance_supplier_payment_return_bank_source;
        fiscal finance_gl_period;
        correction finance_supplier_payment_return_correction_basis;
        bank_register uuid;
BEGIN
    SELECT * INTO p FROM finance_supplier_payment_return_proposal WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
    IF NOT FOUND OR NEW.correction_of IS DISTINCT FROM p.correction_of OR NEW.bank_statement_line_id<>p.bank_statement_line_id
        OR NEW.amount<>p.amount OR NEW.posted_at<p.prepared_at
    THEN RAISE EXCEPTION 'Exact immutable approved supplier return proposal required' USING ERRCODE='23514'; END IF;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.payable_journal_id FOR UPDATE;
    PERFORM 1 FROM finance_bank_statement_intake_line WHERE organization_id=NEW.organization_id AND id=NEW.bank_statement_line_id FOR UPDATE;
    SELECT * INTO fiscal FROM finance_gl_period WHERE organization_id=NEW.organization_id AND id=NEW.period_id FOR UPDATE;
    IF NOT FOUND OR fiscal.state<>'OPEN' OR (NEW.posted_at AT TIME ZONE 'UTC')::date NOT BETWEEN fiscal.date_start AND fiscal.date_end
        OR EXISTS(SELECT 1 FROM finance_gl_period_close c WHERE c.organization_id=fiscal.organization_id AND c.period_id=fiscal.id)
    THEN RAISE EXCEPTION 'Bank payment return requires an open fiscal period' USING ERRCODE='23514'; END IF;
    IF NEW.correction_of IS NULL THEN
    SELECT * INTO debit FROM finance_supplier_payment_refundable_debit WHERE organization_id=p.organization_id AND event_id=p.original_event_id;
        IF NOT FOUND THEN RAISE EXCEPTION 'Original confirmed supplier debit is unavailable' USING ERRCODE='23514'; END IF;
        SELECT * INTO bank FROM finance_supplier_payment_return_bank_source WHERE organization_id=NEW.organization_id AND id=NEW.bank_statement_line_id;
        IF NOT FOUND OR bank.original_line_sha256<>p.bank_line_fingerprint
            OR bank.account_id<>debit.bank_register_id OR bank.currency<>debit.currency OR bank.booked_on<debit.booked_on
            OR bank.booked_on>(NEW.posted_at AT TIME ZONE 'UTC')::date OR NEW.amount>bank.remaining_credit
            OR NEW.amount>debit.remaining_return
            OR (NEW.payable_journal_id,NEW.original_payment_journal_id,NEW.bank_account_id,NEW.payable_account_id,NEW.currency)
           IS DISTINCT FROM (debit.payable_journal_id,debit.original_payment_journal_id,debit.bank_account_id,debit.payable_account_id,debit.currency)
        THEN RAISE EXCEPTION 'Payment return must match the exact original debit and remaining imported credit' USING ERRCODE='23514'; END IF;
        bank_register:=bank.account_id;
    ELSE
        SELECT * INTO correction FROM finance_supplier_payment_return_correction_basis
        WHERE organization_id=NEW.organization_id AND original_return_id=NEW.correction_of;
        IF NOT FOUND OR correction.original_event_id<>p.original_event_id OR correction.bank_statement_line_id<>p.bank_statement_line_id
           OR correction.bank_line_fingerprint<>p.bank_line_fingerprint OR NEW.posted_at<correction.posted_at
           OR NEW.amount>correction.remaining_return OR NEW.amount>correction.available_payable
           OR (NEW.payable_journal_id,NEW.original_payment_journal_id,NEW.bank_account_id,NEW.payable_account_id,NEW.currency)
           IS DISTINCT FROM (correction.payable_journal_id,correction.original_payment_journal_id,correction.bank_account_id,
                correction.payable_account_id,correction.currency)
        THEN RAISE EXCEPTION 'Return correction exceeds the original return or unreserved open payable' USING ERRCODE='23514'; END IF;
        bank_register:=correction.bank_register_id;
    END IF;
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
            (a.id=NEW.bank_account_id AND a.account_kind='BANK_ASSET' AND a.treasury_bank_account_id=bank_register)
            OR (a.id=NEW.payable_account_id AND a.account_kind='SUPPLIER_PAYABLE')))<>2
    THEN RAISE EXCEPTION 'Exact independently approved bank return and original accounts required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_allocation_void_after_supplier_bank_return() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE original uuid;
BEGIN
    IF NEW.source_kind<>'AP' THEN RETURN NEW; END IF;
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.source_journal_id FOR UPDATE;
    SELECT j.id INTO original FROM finance_settlement_gl_journal j WHERE j.organization_id=NEW.organization_id
        AND j.source_type='BANK_ALLOCATION' AND j.source_id=NEW.original_record_id;
    IF coalesce((SELECT sum(CASE WHEN r.correction_of IS NULL THEN r.amount ELSE -r.amount END)
        FROM finance_supplier_payment_return_posted r WHERE r.organization_id=NEW.organization_id AND r.original_payment_journal_id=original),0)>0
    THEN RAISE EXCEPTION 'A returned physical payment cannot be voided as a mistaken bank match' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;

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
), facts AS (
    SELECT * FROM credit_facts UNION ALL SELECT * FROM bank_facts UNION ALL SELECT * FROM replacement_facts
)
SELECT count(fact),count(*) FILTER(WHERE exception),
    encode(sha256(convert_to(coalesce(string_agg(fact,E'\n' ORDER BY fact COLLATE "C"),''),'UTF8')),'hex')
FROM scope LEFT JOIN facts ON true GROUP BY scope.id
$$;
