-- Carry approved supplier dispatch-loss postings into the live inventory GL reconciliation.
CREATE OR REPLACE VIEW finance_stock_current_gl_balance AS
 WITH inventory_lines AS (
  SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_ap_posted_journal j
   JOIN finance_ap_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_ar_posted_journal j
   JOIN finance_ar_posted_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_ap_journal_reversal j
   JOIN finance_ap_journal_reversal_line l ON l.organization_id=j.organization_id AND l.reversal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_settlement_gl_journal j
   JOIN finance_settlement_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_gl_opening_journal j
   JOIN finance_gl_opening_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_payroll_gl_journal j
   JOIN finance_payroll_gl_journal_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_supplier_credit_posted j
   JOIN finance_supplier_credit_posted_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
  UNION ALL SELECT j.organization_id,l.gl_account_id,j.currency,l.side,l.amount FROM finance_supplier_dispatch_loss_posted j
   JOIN finance_supplier_claim_line l ON l.organization_id=j.organization_id AND l.journal_id=j.id
     AND l.gl_account_id=j.inventory_account_id
 )
 SELECT l.organization_id,l.gl_account_id AS inventory_account_id,l.currency,
    sum(CASE WHEN l.side='DEBIT' THEN l.amount ELSE -l.amount END) AS ledger_amount
 FROM inventory_lines l JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id
   AND a.account_kind='INVENTORY_ASSET'
 GROUP BY l.organization_id,l.gl_account_id,l.currency;
