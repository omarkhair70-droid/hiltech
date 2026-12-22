-- A correction reverses the entire exact prior depreciation once under the
-- existing asset lock, independent approval and current open-period rules.
ALTER TABLE finance_asset_accounting_posted ADD UNIQUE (organization_id,id);
ALTER TABLE finance_asset_accounting_proposal
    DROP CONSTRAINT finance_asset_accounting_proposal_action_check,
    ADD COLUMN original_depreciation_id uuid,
    ADD CHECK (action IN ('CAPITALIZE','DEPRECIATE','DERECOGNIZE','DEPR_REVERSAL')),
    ADD CHECK ((action='DEPR_REVERSAL')=(original_depreciation_id IS NOT NULL)),
    ADD FOREIGN KEY (organization_id,original_depreciation_id)
        REFERENCES finance_asset_accounting_posted(organization_id,id);
CREATE INDEX finance_asset_depreciation_origin ON finance_asset_accounting_proposal(organization_id,original_depreciation_id)
    WHERE original_depreciation_id IS NOT NULL;

CREATE OR REPLACE VIEW finance_asset_accounting_history AS
SELECT j.*,p.asset_id,p.period_id,p.action,p.effective_on,p.source_kind,p.source_journal_id,p.source_line_number,
    p.cost_account_id,p.contra_account_id,p.depreciation_account_id,p.retirement_account_id,p.residual_amount,
    p.depreciation_amount,p.document_reference,p.reason,p.original_depreciation_id
FROM finance_asset_accounting_posted j JOIN finance_asset_accounting_proposal p
    ON p.organization_id=j.organization_id AND p.id=j.proposal_id;

CREATE OR REPLACE VIEW finance_asset_accounting_basis AS
SELECT h.id,h.organization_id,h.operation_id,h.proposal_id,h.approval_request_id,h.posted_by,h.posted_at,h.correlation_id,
    h.gross_amount,h.accumulated_amount,h.currency,h.retirement_outcome_id,h.asset_id,h.period_id,h.action,h.effective_on,
    h.source_kind,h.source_journal_id,h.source_line_number,h.cost_account_id,h.contra_account_id,h.depreciation_account_id,
    h.retirement_account_id,h.residual_amount,h.depreciation_amount,h.document_reference,h.reason,
    coalesce(d.accumulated,0) AS accumulated,last_entry.effective_on AS latest_effective_on,(retired.id IS NOT NULL) AS derecognized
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
    AND retired.asset_id=h.asset_id AND retired.action='DERECOGNIZE'
WHERE h.action='CAPITALIZE';

CREATE OR REPLACE VIEW finance_asset_accounting_ready AS
SELECT p.id AS proposal_id,p.organization_id,p.period_id,p.effective_on,
    coalesce(c.amount,b.gross_amount) AS gross_amount,coalesce(b.accumulated,0) AS accumulated_amount,
    coalesce(c.currency,b.currency)::char(3) AS currency,outcome.id AS retirement_outcome_id,
    CASE p.action WHEN 'CAPITALIZE' THEN c.posted_at WHEN 'DERECOGNIZE'
        THEN greatest(b.posted_at,outcome.recorded_at)
        WHEN 'DEPR_REVERSAL' THEN original.posted_at ELSE b.posted_at END AS opened_at
FROM finance_asset_accounting_proposal p
JOIN asset a ON a.organization_id=p.organization_id AND a.id=p.asset_id
JOIN finance_gl_period f ON f.organization_id=p.organization_id AND f.id=p.period_id AND f.state='OPEN'
LEFT JOIN finance_asset_accounting_basis b ON b.organization_id=p.organization_id AND b.asset_id=p.asset_id
LEFT JOIN finance_asset_accounting_history original ON p.action='DEPR_REVERSAL'
    AND original.organization_id=p.organization_id AND original.asset_id=p.asset_id AND original.id=p.original_depreciation_id
    AND original.action='DEPRECIATE' AND original.currency=b.currency
LEFT JOIN finance_asset_cost_source c ON p.action='CAPITALIZE' AND c.organization_id=p.organization_id
    AND (c.source_kind,c.journal_id,c.line_number,c.gl_account_id)=(p.source_kind,p.source_journal_id,p.source_line_number,p.cost_account_id)
LEFT JOIN asset_retirement_outcome outcome ON p.action='DERECOGNIZE' AND outcome.organization_id=p.organization_id
    AND outcome.asset_id=p.asset_id AND outcome.result='RETIRED' AND outcome.finance_sale_journal_id IS NULL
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
        AND p.effective_on>=(c.posted_at AT TIME ZONE 'UTC')::date AND p.residual_amount<c.amount
        AND NOT EXISTS(SELECT 1 FROM finance_asset_accounting_history x WHERE x.organization_id=p.organization_id
            AND (x.source_kind,x.source_journal_id,x.source_line_number)=(p.source_kind,p.source_journal_id,p.source_line_number))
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
        AND p.effective_on=(outcome.recorded_at AT TIME ZONE 'UTC')::date END;

CREATE OR REPLACE VIEW finance_asset_accounting_line AS
SELECT h.organization_id,h.id AS journal_id,l.line_number,l.gl_account_id,l.side,l.amount
FROM finance_asset_accounting_history h
JOIN finance_asset_accounting_basis b ON b.organization_id=h.organization_id AND b.asset_id=h.asset_id
LEFT JOIN finance_asset_accounting_history original ON h.organization_id=original.organization_id
    AND h.asset_id=original.asset_id AND h.original_depreciation_id=original.id AND original.action='DEPRECIATE'
CROSS JOIN LATERAL (VALUES
 (1,b.depreciation_account_id,'DEBIT',CASE WHEN h.action='DEPRECIATE' THEN h.depreciation_amount END),
 (2,b.contra_account_id,'CREDIT',CASE WHEN h.action='DEPRECIATE' THEN h.depreciation_amount END),
 (1,b.contra_account_id,'DEBIT',CASE WHEN h.action='DEPR_REVERSAL' THEN original.depreciation_amount END),
 (2,b.depreciation_account_id,'CREDIT',CASE WHEN h.action='DEPR_REVERSAL' THEN original.depreciation_amount END),
 (1,b.contra_account_id,'DEBIT',CASE WHEN h.action='DERECOGNIZE' THEN h.accumulated_amount END),
 (2,b.retirement_account_id,'DEBIT',CASE WHEN h.action='DERECOGNIZE' THEN h.gross_amount-h.accumulated_amount END),
 (3,b.cost_account_id,'CREDIT',CASE WHEN h.action='DERECOGNIZE' THEN h.gross_amount END)
) l(line_number,gl_account_id,side,amount)
WHERE l.amount>0;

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
    h.retirement_account_id,h.residual_amount,h.original_depreciation_id)
 FROM finance_asset_accounting_history h
 WHERE h.organization_id=p.organization_id AND h.period_id=p.id AND h.action<>'CAPITALIZE'
 ) x
) e;
