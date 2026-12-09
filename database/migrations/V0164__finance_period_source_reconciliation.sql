-- Accounting-period coverage of recorded, immutable source events. Keep cash
-- allocation corrections separate from their original match at the cutoff.
CREATE FUNCTION finance_period_source_reconciliation(target_org uuid, target_period uuid, observed_at timestamptz)
RETURNS TABLE (control_code text, source_count bigint, exception_count bigint, fingerprint text)
LANGUAGE sql STABLE AS $$
WITH scope AS (
    SELECT p.organization_id, p.id, p.date_start, (p.date_end + 1)::timestamp AT TIME ZONE 'UTC' AS cutoff
    FROM finance_gl_period p WHERE p.organization_id = target_org AND p.id = target_period
), periods AS (
    SELECT p.id FROM finance_gl_period p JOIN scope s USING (organization_id)
    WHERE p.id = s.id OR p.date_end < s.date_start
), settlements AS (
    SELECT j.* FROM finance_settlement_gl_journal j JOIN periods p ON p.id = j.period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
), payroll AS (
    SELECT j.* FROM finance_payroll_gl_journal j JOIN periods p ON p.id = j.period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
), recorded_settlements AS (
    SELECT 'BANK_ALLOCATION' AS kind, a.id, a.source_kind, a.source_journal_id, a.allocated_amount AS amount, a.currency, a.recorded_at
    FROM finance_cash_allocation_record a WHERE a.organization_id = target_org
    UNION ALL SELECT 'BANK_VOID', v.id, v.source_kind, v.source_journal_id, v.amount, v.currency, v.recorded_at
    FROM finance_cash_allocation_void_record v WHERE v.organization_id = target_org
    UNION ALL SELECT 'CASH_VOUCHER', v.id, v.source_kind, v.source_journal_id, v.amount, v.currency, v.recorded_at
    FROM finance_cash_voucher_record v WHERE v.organization_id = target_org
    UNION ALL SELECT 'EMPLOYEE_FUNDING', f.id, NULL, NULL, f.amount, f.currency, f.recorded_at
    FROM finance_employee_funding_record f WHERE f.organization_id = target_org
    UNION ALL SELECT CASE e.action WHEN 'IMPREST_RECEIPTS_ACCEPTED' THEN 'IMPREST_EXPENSE'
                 WHEN 'PAYROLL_RECOVERY_CONFIRMED' THEN 'PAYROLL_RECOVERY'
                 WHEN 'PAYROLL_OPENING_PAID' THEN 'PAYROLL_OPENING_PAYMENT' ELSE 'EMPLOYEE_RETURN' END,
        e.id, NULL, NULL, e.amount, e.currency, e.recorded_at
    FROM finance_employee_settlement_record e WHERE e.organization_id = target_org
    UNION ALL SELECT 'EXPENSE_REIMBURSEMENT', e.id, NULL, NULL, e.amount, e.currency, e.recorded_at
    FROM finance_expense_reimbursement_record e WHERE e.organization_id = target_org
    UNION ALL SELECT CASE f.movement_kind WHEN 'PRINCIPAL_REPAY' THEN 'FINANCING_REPAYMENT' ELSE 'FINANCING_RECEIPT' END,
        f.id, NULL, NULL, f.amount, f.currency, f.recorded_at
    FROM finance_financing_receipt_record f WHERE f.organization_id = target_org
), settlement_evidence AS (
    SELECT r.*, j.id AS journal_id, j.period_id, j.amount AS posted_amount,
        (j.id IS NOT NULL AND j.amount = r.amount AND j.currency = r.currency
         AND (r.source_kind IS NULL OR (j.source_kind = r.source_kind AND j.source_journal_id = r.source_journal_id))) AS correctly_posted
    FROM recorded_settlements r CROSS JOIN scope s
    LEFT JOIN settlements j ON j.source_type = r.kind AND j.source_id = r.id
    WHERE r.recorded_at < s.cutoff AND r.recorded_at <= observed_at
), obligations AS (
    SELECT 'AP' AS kind, j.id, j.currency, j.gross_amount,
        COALESCE((SELECT sum(CASE l.side WHEN 'CREDIT' THEN l.amount ELSE -l.amount END)
            FROM finance_ap_posted_journal_line l
            JOIN finance_gl_account a ON a.organization_id = l.organization_id AND a.id = l.gl_account_id
            WHERE l.organization_id = target_org AND l.journal_id = j.id AND a.account_kind = 'SUPPLIER_PAYABLE'), 0) AS control_amount,
        EXISTS (SELECT 1 FROM finance_ap_journal_reversal r JOIN periods rp ON rp.id = r.target_period_id
            WHERE r.organization_id = target_org AND r.original_journal_id = j.id AND r.posted_at <= observed_at) AS reversed
    FROM finance_ap_posted_journal j JOIN periods p ON p.id = j.fiscal_period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
    UNION ALL
    SELECT 'AR', j.id, j.currency, j.gross_amount,
        COALESCE((SELECT sum(CASE l.side WHEN 'DEBIT' THEN l.amount ELSE -l.amount END)
            FROM finance_ar_posted_journal_line l
            JOIN finance_gl_account a ON a.organization_id = l.organization_id AND a.id = l.gl_account_id
            WHERE l.organization_id = target_org AND l.journal_id = j.id AND a.account_kind = 'CUSTOMER_RECEIVABLE'), 0), false
    FROM finance_ar_posted_journal j JOIN periods p ON p.id = j.fiscal_period_id
    WHERE j.organization_id = target_org AND j.posted_at <= observed_at
    UNION ALL
    SELECT o.source_kind, o.id, o.currency, o.gross_amount, o.gross_amount, false
    FROM finance_gl_opening_obligation o JOIN finance_gl_opening_journal j
        ON j.organization_id = o.organization_id AND j.id = o.opening_journal_id
    JOIN periods p ON p.id = j.period_id
    WHERE o.organization_id = target_org AND j.posted_at <= observed_at
), obligation_evidence AS (
    SELECT o.*, COALESCE(b.allocated, 0) AS allocated
    FROM obligations o LEFT JOIN LATERAL (
        SELECT sum(CASE j.source_type WHEN 'BANK_VOID' THEN -j.amount ELSE j.amount END) AS allocated
        FROM settlements j WHERE j.source_kind = o.kind AND j.source_journal_id = o.id AND j.currency = o.currency
            AND j.source_type IN ('BANK_ALLOCATION','BANK_VOID','CASH_VOUCHER')
    ) b ON true
), facts AS (
    SELECT CASE o.kind WHEN 'AP' THEN 'PERIOD_END_AP' ELSE 'PERIOD_END_AR' END AS code,
        to_jsonb(o)::text AS value,
        o.control_amount <> o.gross_amount OR o.allocated < 0 OR o.allocated > o.gross_amount
            OR (o.reversed AND o.allocated <> 0) AS exception
    FROM obligation_evidence o
    UNION ALL
    SELECT CASE WHEN e.kind IN ('EMPLOYEE_FUNDING','EMPLOYEE_RETURN','IMPREST_EXPENSE','EXPENSE_REIMBURSEMENT')
                THEN 'PERIOD_END_EMPLOYEE' WHEN e.kind IN ('PAYROLL_RECOVERY','PAYROLL_OPENING_PAYMENT')
                THEN 'PERIOD_END_PAYROLL' ELSE 'PERIOD_END_TREASURY' END,
        (to_jsonb(e) - 'recorded_at')::text, NOT e.correctly_posted FROM settlement_evidence e
    UNION ALL
    SELECT CASE e.source_kind WHEN 'AP' THEN 'PERIOD_END_AP' ELSE 'PERIOD_END_AR' END,
        (to_jsonb(e) - 'recorded_at')::text, NOT e.correctly_posted OR NOT EXISTS (
            SELECT 1 FROM obligations o WHERE o.kind = e.source_kind AND o.id = e.source_journal_id AND o.currency = e.currency
        ) FROM settlement_evidence e WHERE e.source_kind IN ('AP','AR')
    UNION ALL
    SELECT 'PERIOD_END_PAYROLL', jsonb_build_array(e.id, e.action, e.amount, e.currency, j.id, j.period_id)::text,
        j.id IS NULL OR j.currency <> e.currency OR j.amount <> e.amount
    FROM finance_payroll_result_event e CROSS JOIN scope s
    LEFT JOIN payroll j ON j.source_event_id = e.id AND j.entry_type = CASE e.action
        WHEN 'SUCCESS' THEN 'PAYROLL_PAYMENT' WHEN 'RETURNED' THEN 'PAYROLL_RETURN' ELSE 'PAYROLL_VOID' END
    WHERE e.organization_id = target_org AND e.recorded_at < s.cutoff AND e.recorded_at <= observed_at
    UNION ALL
    SELECT 'PERIOD_END_PAYROLL', jsonb_build_array(r.id, v.id, v.source_fingerprint, j.id, j.period_id)::text,
        j.id IS NULL
    FROM payroll_run_release r JOIN payroll_run_version v
        ON v.organization_id = r.organization_id AND v.id = r.run_version_id
    CROSS JOIN scope s LEFT JOIN payroll j ON j.release_id = r.id AND j.entry_type = 'PAYROLL_ACCRUAL'
    WHERE r.organization_id = target_org AND r.released_at < s.cutoff AND r.released_at <= observed_at
        AND (v.gross > 0 OR v.deductions > 0 OR v.reimbursements > 0)
), codes AS (
    SELECT unnest(ARRAY['PERIOD_END_AP','PERIOD_END_AR','PERIOD_END_TREASURY','PERIOD_END_EMPLOYEE','PERIOD_END_PAYROLL']) AS code
)
SELECT codes.code, count(facts.value), count(*) FILTER (WHERE facts.exception),
    encode(sha256(convert_to(coalesce(string_agg(facts.value, E'\n' ORDER BY facts.value COLLATE "C"), ''), 'UTF8')), 'hex')
FROM scope CROSS JOIN codes LEFT JOIN facts ON facts.code = codes.code
GROUP BY codes.code ORDER BY codes.code
$$;

-- Existing historical events remain readable. New close commands persist the
-- digest of the checklist independently reviewed alongside their ledger.
ALTER TABLE finance_gl_period_close ADD COLUMN checklist_sha256 char(64)
    CHECK (checklist_sha256 ~ '^[a-f0-9]{64}$');
