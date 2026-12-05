-- Read posted revenue and direct expense by the fiscal period of each GL line.
-- Original AP expenses remain in their period when reversed in a later period.
-- A stock acquisition or other capital debit becomes a project expense only
-- through a separately posted, project-linked expense event.
CREATE VIEW finance_project_posted_contribution_line AS
WITH project_journals AS (
    SELECT e.organization_id,e.project_id,e.period_id,e.currency,
           e.source_kind AS journal_kind,e.journal_id,
           e.source_status='GL_STOCK_COST_POSTED_SOURCE_CHANGED' AS needs_review
    FROM finance_project_source_event_current e WHERE e.journal_id IS NOT NULL
    UNION ALL
    SELECT e.organization_id,e.project_id,r.target_period_id,r.currency,
           'AP_REVERSAL',r.id,false
    FROM finance_project_source_event_current e
    JOIN finance_ap_journal_reversal r ON r.organization_id=e.organization_id AND r.id=e.reversal_journal_id
    WHERE e.source_kind='AP_PAYABLE'
)
SELECT j.organization_id,j.project_id,j.period_id,j.currency,j.journal_kind,j.journal_id,
       l.line_number,a.id AS account_id,a.account_kind,j.needs_review,
       CASE WHEN a.account_kind='SALES_REVENUE' THEN
           CASE WHEN l.side='CREDIT' THEN l.amount ELSE -l.amount END ELSE 0 END AS revenue,
       CASE WHEN a.account_kind='EXPENSE' THEN
           CASE WHEN l.side='DEBIT' THEN l.amount ELSE -l.amount END ELSE 0 END AS direct_cost
FROM project_journals j
JOIN LATERAL (
    SELECT a.line_number,a.gl_account_id,a.side,a.amount FROM finance_ar_posted_journal_line a
    WHERE j.journal_kind='AR_RECEIVABLE' AND a.organization_id=j.organization_id AND a.journal_id=j.journal_id
    UNION ALL
    SELECT a.line_number,a.gl_account_id,a.side,a.amount FROM finance_ap_posted_journal_line a
    WHERE j.journal_kind='AP_PAYABLE' AND a.organization_id=j.organization_id AND a.journal_id=j.journal_id
    UNION ALL
    SELECT r.line_number,r.gl_account_id,r.side,r.amount FROM finance_ap_journal_reversal_line r
    WHERE j.journal_kind='AP_REVERSAL' AND r.organization_id=j.organization_id AND r.reversal_id=j.journal_id
    UNION ALL
    SELECT s.line_number,s.gl_account_id,s.side,s.amount FROM finance_settlement_gl_journal_line s
    WHERE j.journal_kind IN ('STOCK_CONSUMPTION','EMPLOYEE_PERSONAL_EXPENSE_REIMBURSEMENT')
      AND s.organization_id=j.organization_id AND s.journal_id=j.journal_id
) l ON true
JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
WHERE (j.journal_kind='AR_RECEIVABLE' AND a.account_kind='SALES_REVENUE')
   OR (j.journal_kind<>'AR_RECEIVABLE' AND a.account_kind='EXPENSE');
