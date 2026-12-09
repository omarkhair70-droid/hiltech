-- Preserve the first source-view contract while exposing exact posted project
-- cost and retained accounting references through the current Finance report.
CREATE VIEW finance_project_source_event_current AS
SELECT e.organization_id, e.project_id, e.source_kind, e.source_event_id,
       e.currency, e.original_amount, e.event_at,
       e.gl_recognized OR reimbursement.id IS NOT NULL AS gl_recognized,
       e.confirmed_bank_allocation, e.reversed,
       CASE WHEN reimbursement.id IS NOT NULL THEN 'GL_REIMBURSEMENT_POSTED'
            ELSE e.source_status END AS source_status,
       coalesce(ap.id, ar.id, reimbursement.id) AS journal_id,
       coalesce(ap.fiscal_period_id, ar.fiscal_period_id, reimbursement.period_id) AS period_id,
       coalesce(ap.payable_candidate_id, ar.issued_invoice_id, expense.expense_draft_id) AS source_record_id,
       reversal.id AS reversal_journal_id
FROM finance_project_source_event e
LEFT JOIN finance_ap_posted_journal ap
  ON e.source_kind = 'AP_PAYABLE'
 AND ap.organization_id = e.organization_id AND ap.id = e.source_event_id
LEFT JOIN finance_ap_journal_reversal reversal
  ON reversal.organization_id = ap.organization_id AND reversal.original_journal_id = ap.id
LEFT JOIN finance_ar_posted_journal ar
  ON e.source_kind = 'AR_RECEIVABLE'
 AND ar.organization_id = e.organization_id AND ar.id = e.source_event_id
LEFT JOIN finance_expense_reimbursement_record expense
  ON e.source_kind = 'EMPLOYEE_PERSONAL_EXPENSE_REIMBURSEMENT'
 AND expense.organization_id = e.organization_id AND expense.id = e.source_event_id
LEFT JOIN finance_settlement_gl_journal reimbursement
  ON reimbursement.organization_id = expense.organization_id AND reimbursement.source_id = expense.id
 AND reimbursement.source_type = 'EXPENSE_REIMBURSEMENT' AND reimbursement.source_kind = 'ER'
UNION ALL
SELECT c.organization_id, c.project_id, 'STOCK_CONSUMPTION'::varchar(48), c.journal_id,
       c.currency, c.amount, c.posted_at, true, false, false,
       CASE WHEN c.source_changed THEN 'GL_STOCK_COST_POSTED_SOURCE_CHANGED'
            ELSE 'GL_STOCK_COST_POSTED' END,
       c.journal_id, c.period_id, c.movement_id, NULL::uuid
FROM finance_stock_project_consumption c
JOIN project p ON p.organization_id = c.organization_id AND p.id = c.project_id;
