-- Freeze the source-backed evidence for actual supplier accounting events
-- in the independently reviewed cutoff. Later-period events never enter
-- the fingerprint of an earlier period.
CREATE FUNCTION finance_period_supplier_settlement_evidence(target_org uuid,target_period uuid,observed_at timestamptz)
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
    SELECT jsonb_build_array('BANK_RETURN',x.id,x.proposal_id,x.approval_request_id,x.payable_journal_id,
        x.original_payment_journal_id,x.period_id,x.bank_statement_line_id,p.bank_line_fingerprint,
        x.amount,x.currency,x.bank_account_id,x.payable_account_id)::text AS fact,
        p.id IS NULL OR a.id IS NULL OR credit.id IS NULL OR debit.id IS NULL
          OR NOT EXISTS(SELECT 1 FROM finance_bank_committed_usage usage WHERE usage.organization_id=x.organization_id
              AND usage.bank_statement_line_id=x.bank_statement_line_id AND usage.amount=x.amount)
          OR integrity.journal_id IS NULL OR integrity.line_count<>2 OR integrity.invalid_line_count<>0
          OR integrity.debit<>x.amount OR integrity.credit<>x.amount AS exception
    FROM finance_supplier_payment_return_posted x JOIN periods period ON period.id=x.period_id
    LEFT JOIN finance_supplier_payment_return_proposal p ON p.organization_id=x.organization_id AND p.id=x.proposal_id
        AND p.bank_statement_line_id=x.bank_statement_line_id AND p.amount=x.amount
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

CREATE FUNCTION guard_finance_close_supplier_settlement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS(SELECT 1 FROM finance_period_supplier_settlement_evidence(NEW.organization_id,NEW.period_id,NEW.closed_at)
        WHERE exception_count>0)
    THEN RAISE EXCEPTION 'Unreconciled supplier settlement blocks financial close' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_period_close_supplier_settlement BEFORE INSERT ON finance_gl_period_close
    FOR EACH ROW EXECUTE FUNCTION guard_finance_close_supplier_settlement();
