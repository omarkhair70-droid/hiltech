-- A confirmed sale uses only the exact full invoice journal named by the
-- approved physical disposal. Reclassify net proceeds without touching tax,
-- the customer receivable, or any independent bank/cash allocations.
ALTER TABLE finance_asset_accounting_proposal
    DROP CONSTRAINT finance_asset_accounting_proposal_action_check,
    ADD COLUMN sale_journal_id uuid,
    ADD COLUMN sale_gain_account_id uuid,
    ADD CHECK (action IN('CAPITALIZE','DEPRECIATE','DERECOGNIZE','DEPR_REVERSAL','SALE_RETIREMENT')),
    ADD CHECK ((action='SALE_RETIREMENT')=(sale_journal_id IS NOT NULL)),
    ADD CHECK ((action='SALE_RETIREMENT')=(sale_gain_account_id IS NOT NULL)),
    ADD FOREIGN KEY(organization_id,sale_journal_id) REFERENCES finance_ar_posted_journal(organization_id,id),
    ADD FOREIGN KEY(organization_id,sale_gain_account_id) REFERENCES finance_gl_account(organization_id,id);

CREATE VIEW finance_asset_sale_proceeds AS
SELECT j.organization_id,j.id,i.invoice_number,j.currency,j.posted_at,j.gross_amount,
    verified.net_proceeds
FROM finance_ar_posted_journal j
JOIN finance_ar_issued_invoice i ON i.organization_id=j.organization_id AND i.id=j.issued_invoice_id
JOIN LATERAL (
    SELECT sum(x.amount) FILTER(WHERE x.side='CREDIT' AND k.account_kind='SALES_REVENUE') AS net_proceeds,
           sum(x.amount) FILTER(WHERE x.side='DEBIT' AND k.account_kind='CUSTOMER_RECEIVABLE') AS receivable,
           sum(x.amount) FILTER(WHERE x.side='CREDIT' AND k.account_kind='TAX_PAYABLE') AS tax,
           bool_and((x.side='DEBIT' AND k.account_kind='CUSTOMER_RECEIVABLE') OR
                    (x.side='CREDIT' AND k.account_kind IN('SALES_REVENUE','TAX_PAYABLE'))) AS sale_lines
    FROM finance_ar_posted_journal_line x
    JOIN finance_gl_account k ON k.organization_id=x.organization_id AND k.id=x.gl_account_id
    WHERE x.organization_id=j.organization_id AND x.journal_id=j.id
) verified ON verified.net_proceeds>0 AND verified.sale_lines
    AND verified.receivable=j.gross_amount AND verified.net_proceeds+coalesce(verified.tax,0)=j.gross_amount;

CREATE OR REPLACE VIEW finance_asset_accounting_history AS
SELECT j.*,p.asset_id,p.period_id,p.action,p.effective_on,p.source_kind,p.source_journal_id,p.source_line_number,
    p.cost_account_id,p.contra_account_id,p.depreciation_account_id,p.retirement_account_id,p.residual_amount,
    p.depreciation_amount,p.document_reference,p.reason,p.original_depreciation_id,
    p.opening_gross_amount,p.opening_contra_line_number,p.opening_accumulated_amount,p.sale_journal_id,p.sale_gain_account_id
FROM finance_asset_accounting_posted j JOIN finance_asset_accounting_proposal p
    ON p.organization_id=j.organization_id AND p.id=j.proposal_id;

CREATE OR REPLACE VIEW finance_asset_accounting_basis AS
SELECT h.id,h.organization_id,h.operation_id,h.proposal_id,h.approval_request_id,h.posted_by,h.posted_at,h.correlation_id,
    h.gross_amount,h.accumulated_amount,h.currency,h.retirement_outcome_id,h.asset_id,h.period_id,h.action,h.effective_on,
    h.source_kind,h.source_journal_id,h.source_line_number,h.cost_account_id,h.contra_account_id,h.depreciation_account_id,
    h.retirement_account_id,h.residual_amount,h.depreciation_amount,h.document_reference,h.reason,
    (h.accumulated_amount+coalesce(d.accumulated,0)) AS accumulated,last_entry.effective_on AS latest_effective_on,(retired.id IS NOT NULL) AS derecognized
FROM finance_asset_accounting_history h
LEFT JOIN LATERAL (
    SELECT sum(x.depreciation_amount) AS accumulated FROM finance_asset_accounting_history x
    WHERE x.organization_id=h.organization_id AND x.asset_id=h.asset_id AND x.action='DEPRECIATE'
      AND NOT EXISTS(SELECT 1 FROM finance_asset_accounting_history correction
          WHERE correction.organization_id=x.organization_id AND correction.original_depreciation_id=x.id)
) d ON true
LEFT JOIN LATERAL (
    SELECT x.effective_on FROM finance_asset_accounting_history x
    WHERE x.organization_id=h.organization_id AND x.asset_id=h.asset_id
    ORDER BY x.effective_on DESC,x.id LIMIT 1
) last_entry ON true
LEFT JOIN finance_asset_accounting_history retired ON retired.organization_id=h.organization_id
    AND retired.asset_id=h.asset_id AND retired.action IN('DERECOGNIZE','SALE_RETIREMENT')
WHERE h.action='CAPITALIZE';

CREATE OR REPLACE VIEW finance_asset_accounting_ready AS
SELECT p.id AS proposal_id,p.organization_id,p.period_id,p.effective_on,
    coalesce(p.opening_gross_amount,c.amount,b.gross_amount) AS gross_amount,
    coalesce(p.opening_accumulated_amount,b.accumulated,0) AS accumulated_amount,
    coalesce(c.currency,b.currency)::char(3) AS currency,outcome.id AS retirement_outcome_id,
    CASE p.action WHEN 'CAPITALIZE' THEN c.posted_at WHEN 'DERECOGNIZE'
        THEN greatest(b.posted_at,outcome.recorded_at)
        WHEN 'DEPR_REVERSAL' THEN original.posted_at
        WHEN 'SALE_RETIREMENT' THEN greatest(b.posted_at,outcome.recorded_at,sale.posted_at) ELSE b.posted_at END AS opened_at
FROM finance_asset_accounting_proposal p
JOIN asset a ON a.organization_id=p.organization_id AND a.id=p.asset_id
JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id AND f.state='OPEN'
LEFT JOIN finance_asset_accounting_basis b ON b.organization_id=p.organization_id AND b.asset_id=p.asset_id
LEFT JOIN finance_asset_accounting_history original ON p.action='DEPR_REVERSAL'
    AND original.organization_id=p.organization_id AND original.asset_id=p.asset_id AND original.id=p.original_depreciation_id
    AND original.action='DEPRECIATE' AND original.currency=b.currency
LEFT JOIN finance_asset_cost_source c ON p.action='CAPITALIZE' AND c.organization_id=p.organization_id
    AND (c.source_kind,c.journal_id,c.line_number,c.gl_account_id)=(p.source_kind,p.source_journal_id,p.source_line_number,p.cost_account_id)
LEFT JOIN finance_asset_opening_contra_source oc ON p.source_kind='OPENING' AND oc.organization_id=p.organization_id
    AND (oc.journal_id,oc.line_number,oc.gl_account_id)=(p.source_journal_id,p.opening_contra_line_number,p.contra_account_id)
    AND oc.currency=c.currency
LEFT JOIN finance_asset_opening_allocation gross_used ON p.source_kind='OPENING' AND gross_used.organization_id=c.organization_id
    AND gross_used.journal_id=c.journal_id AND gross_used.line_number=c.line_number AND gross_used.side='DEBIT'
LEFT JOIN finance_asset_opening_allocation contra_used ON p.source_kind='OPENING' AND contra_used.organization_id=oc.organization_id
    AND contra_used.journal_id=oc.journal_id AND contra_used.line_number=oc.line_number AND contra_used.side='CREDIT'
LEFT JOIN asset_retirement_outcome outcome ON p.action IN('DERECOGNIZE','SALE_RETIREMENT') AND outcome.organization_id=p.organization_id
    AND outcome.asset_id=p.asset_id AND outcome.result='RETIRED'
    AND outcome.finance_sale_journal_id IS NOT DISTINCT FROM p.sale_journal_id
LEFT JOIN finance_asset_sale_proceeds sale ON sale.organization_id=p.organization_id AND sale.id=outcome.finance_sale_journal_id
    AND sale.currency=b.currency AND sale.posted_at<=outcome.recorded_at
LEFT JOIN finance_gl_account gain ON gain.organization_id=p.organization_id AND gain.id=p.sale_gain_account_id
    AND gain.account_kind='OTHER_INCOME' AND gain.state='APPROVED' AND (gain.currency IS NULL OR gain.currency=b.currency)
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
        AND p.effective_on>=(c.posted_at AT TIME ZONE 'UTC')::date
        AND p.residual_amount<coalesce(p.opening_gross_amount,c.amount)
        AND CASE p.source_kind
          WHEN 'AP' THEN NOT EXISTS(SELECT 1 FROM finance_asset_accounting_history x WHERE x.organization_id=p.organization_id
              AND (x.source_kind,x.source_journal_id,x.source_line_number)=(p.source_kind,p.source_journal_id,p.source_line_number))
          WHEN 'OPENING' THEN coalesce(p.opening_gross_amount,c.amount)<=c.amount-coalesce(gross_used.amount,0)
            AND (p.opening_gross_amount IS NOT NULL OR NOT EXISTS(
              SELECT 1 FROM finance_asset_opening_contra_source o WHERE o.organization_id=p.organization_id AND o.journal_id=c.journal_id))
            AND (p.opening_contra_line_number IS NULL OR (
              oc.line_number IS NOT NULL AND p.opening_accumulated_amount<=oc.amount-coalesce(contra_used.amount,0)
              AND p.opening_accumulated_amount<=p.opening_gross_amount-p.residual_amount))
        END
    WHEN 'DEPRECIATE' THEN b.id IS NOT NULL AND NOT b.derecognized AND a.lifecycle_state IN('ACTIVE','RETIREMENT_REQUESTED')
        AND p.effective_on>=b.latest_effective_on AND p.depreciation_amount<=b.gross_amount-b.residual_amount-b.accumulated
        AND NOT EXISTS(SELECT 1 FROM finance_asset_accounting_history x WHERE x.organization_id=p.organization_id
            AND x.asset_id=p.asset_id AND x.period_id=p.period_id AND x.action='DEPRECIATE'
            AND NOT EXISTS (SELECT 1 FROM finance_asset_accounting_history correction
                WHERE correction.organization_id=x.organization_id AND correction.original_depreciation_id=x.id))
    WHEN 'DEPR_REVERSAL' THEN original.id IS NOT NULL AND NOT b.derecognized
        AND a.lifecycle_state IN('ACTIVE','RETIREMENT_REQUESTED') AND p.effective_on>=b.latest_effective_on
        AND original.depreciation_amount<=b.accumulated
        AND NOT EXISTS (SELECT 1 FROM finance_asset_accounting_history correction
            WHERE correction.organization_id=p.organization_id AND correction.original_depreciation_id=original.id)
    WHEN 'DERECOGNIZE' THEN b.id IS NOT NULL AND NOT b.derecognized AND a.lifecycle_state='RETIRED'
        AND disposal.proposed_disposition IN('SCRAP','WRITE_OFF') AND p.effective_on>=b.latest_effective_on
        AND p.effective_on=(outcome.recorded_at AT TIME ZONE 'UTC')::date
    WHEN 'SALE_RETIREMENT' THEN b.id IS NOT NULL AND NOT b.derecognized AND a.lifecycle_state='RETIRED'
        AND disposal.proposed_disposition='SALE' AND sale.id IS NOT NULL AND gain.id IS NOT NULL
        AND p.effective_on>=greatest(b.latest_effective_on,(outcome.recorded_at AT TIME ZONE 'UTC')::date) END;

CREATE OR REPLACE VIEW finance_asset_accounting_line AS
SELECT h.organization_id,h.id AS journal_id,l.line_number,l.gl_account_id,l.side,l.amount
FROM finance_asset_accounting_history h
JOIN finance_asset_accounting_basis b ON b.organization_id=h.organization_id AND b.asset_id=h.asset_id
LEFT JOIN finance_asset_accounting_history original ON h.organization_id=original.organization_id
    AND h.asset_id=original.asset_id AND h.original_depreciation_id=original.id AND original.action='DEPRECIATE'
LEFT JOIN finance_asset_sale_proceeds sale ON sale.organization_id=h.organization_id AND sale.id=h.sale_journal_id
CROSS JOIN LATERAL (VALUES
 (1,b.depreciation_account_id,'DEBIT',CASE WHEN h.action='DEPRECIATE' THEN h.depreciation_amount END),
 (2,b.contra_account_id,'CREDIT',CASE WHEN h.action='DEPRECIATE' THEN h.depreciation_amount END),
 (1,b.contra_account_id,'DEBIT',CASE WHEN h.action='DEPR_REVERSAL' THEN original.depreciation_amount END),
 (2,b.depreciation_account_id,'CREDIT',CASE WHEN h.action='DEPR_REVERSAL' THEN original.depreciation_amount END),
 (1,b.contra_account_id,'DEBIT',CASE WHEN h.action='DERECOGNIZE' THEN h.accumulated_amount END),
 (2,b.retirement_account_id,'DEBIT',CASE WHEN h.action='DERECOGNIZE' THEN h.gross_amount-h.accumulated_amount END),
 (3,b.cost_account_id,'CREDIT',CASE WHEN h.action='DERECOGNIZE' THEN h.gross_amount END),
 (1,b.contra_account_id,'DEBIT',CASE WHEN h.action='SALE_RETIREMENT' THEN h.accumulated_amount END),
 (33,b.cost_account_id,'CREDIT',CASE WHEN h.action='SALE_RETIREMENT' THEN h.gross_amount END),
 (34,b.retirement_account_id,'DEBIT',CASE WHEN h.action='SALE_RETIREMENT' THEN h.gross_amount-h.accumulated_amount-sale.net_proceeds END),
 (34,h.sale_gain_account_id,'CREDIT',CASE WHEN h.action='SALE_RETIREMENT' THEN sale.net_proceeds+h.accumulated_amount-h.gross_amount END)
) l(line_number,gl_account_id,side,amount)
WHERE l.amount>0
UNION ALL
SELECT h.organization_id,h.id,
    (1+row_number() OVER (PARTITION BY h.organization_id,h.id ORDER BY l.line_number))::integer,
    l.gl_account_id,'DEBIT',l.amount
FROM finance_asset_accounting_history h
JOIN finance_ar_posted_journal_line l ON l.organization_id=h.organization_id AND l.journal_id=h.sale_journal_id AND l.side='CREDIT'
JOIN finance_gl_account a ON a.organization_id=l.organization_id AND a.id=l.gl_account_id AND a.account_kind='SALES_REVENUE'
WHERE h.action='SALE_RETIREMENT';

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
    h.retirement_account_id,h.residual_amount,h.original_depreciation_id,h.sale_journal_id,h.sale_gain_account_id)
 FROM finance_asset_accounting_history h
 WHERE h.organization_id=p.organization_id AND h.period_id=p.id AND h.action<>'CAPITALIZE'
 ) x
) e;

CREATE OR REPLACE VIEW finance_project_posted_contribution_line AS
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
    UNION ALL
    SELECT e.organization_id,e.project_id,h.period_id,h.currency,
           'ASSET_SALE_RECLASSIFICATION',h.id,false
    FROM finance_project_source_event_current e
    JOIN finance_asset_accounting_history h ON h.organization_id=e.organization_id AND h.sale_journal_id=e.journal_id
    WHERE e.source_kind='AR_RECEIVABLE' AND h.action='SALE_RETIREMENT'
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
    UNION ALL
    SELECT s.line_number,s.gl_account_id,s.side,s.amount FROM finance_asset_accounting_line s
    WHERE j.journal_kind='ASSET_SALE_RECLASSIFICATION' AND s.organization_id=j.organization_id AND s.journal_id=j.journal_id
) l ON true
JOIN finance_gl_account a ON a.organization_id=j.organization_id AND a.id=l.gl_account_id
WHERE (j.journal_kind IN('AR_RECEIVABLE','ASSET_SALE_RECLASSIFICATION') AND a.account_kind='SALES_REVENUE')
   OR (j.journal_kind NOT IN('AR_RECEIVABLE','ASSET_SALE_RECLASSIFICATION') AND a.account_kind='EXPENSE');
