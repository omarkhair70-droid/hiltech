-- Certified quantities stay on their original certificate. Describe billing
-- progression through the unique draft, issued invoice and posted AR source.
-- A deduction is recorded separately from retention and has no assumed release.
CREATE VIEW finance_project_billing_certificate AS
SELECT c.organization_id,c.project_id,c.opportunity_id,c.id AS certificate_id,
       c.certificate_reference,c.currency,r.published_at,c.gross_value,c.due_percentage,c.deduction,
       c.tax_amount,c.billable_amount,i.id AS candidate_id,invoice.id AS invoice_id,invoice.invoice_number,
       invoice.gross_amount AS issued_amount,j.id AS journal_id,ar.allocated_amount,ar.outstanding_amount,
       CASE
           WHEN j.id IS NOT NULL AND (ar.journal_id IS NULL OR ar.reversed
                OR ar.outstanding_amount<0 OR ar.gross_amount IS DISTINCT FROM invoice.gross_amount) THEN 'REVIEW_REQUIRED'
           WHEN j.id IS NOT NULL THEN 'RECEIVABLE_POSTED'
           WHEN invoice.id IS NOT NULL THEN 'INVOICE_ISSUED'
           WHEN i.id IS NOT NULL THEN 'CANDIDATE_DRAFT'
           ELSE 'CERTIFICATE_RELEASED'
       END AS billing_state
FROM project_progress_certificate_release r
JOIN project_progress_certificate c ON c.organization_id=r.organization_id AND c.project_id=r.project_id AND c.id=r.certificate_id
LEFT JOIN finance_ar_invoice_candidate i ON i.organization_id=c.organization_id AND i.project_id=c.project_id
    AND i.opportunity_id=c.opportunity_id AND i.progress_certificate_id=c.id AND i.currency=c.currency
LEFT JOIN finance_ar_issued_invoice invoice ON invoice.organization_id=i.organization_id AND invoice.candidate_id=i.id
    AND invoice.currency=i.currency
LEFT JOIN finance_ar_posted_journal j ON j.organization_id=invoice.organization_id AND j.issued_invoice_id=invoice.id
    AND j.currency=invoice.currency
LEFT JOIN finance_ap_ar_source_balance ar ON ar.organization_id=j.organization_id AND ar.source_kind='AR'
    AND ar.journal_id=j.id AND ar.currency=j.currency;

-- A signed award, an issued variation, a draft and an actual invoice are
-- independently sourced. Declined variations and duplicate certificate lines
-- cannot increase any of these amounts.
CREATE VIEW finance_project_billing_contract AS
SELECT a.organization_id,a.project_id,a.opportunity_id,a.contract_id,a.currency,c.contract_code,c.state AS contract_state,
       c.effective_date,c.end_date,prior.contract_code AS prior_contract_code,prior.end_date AS prior_end_date,
       CASE
           WHEN renewal.opportunity_id IS NULL THEN 'NOT_RENEWAL'
           WHEN c.effective_date IS NULL OR prior.end_date IS NULL THEN 'DATES_MISSING'
           WHEN c.effective_date <= prior.end_date THEN 'OVERLAP'
           WHEN c.effective_date = prior.end_date+1 THEN 'CONTIGUOUS'
           ELSE 'GAP'
       END AS renewal_dates,
       a.total_price AS awarded_amount,coalesce(variation.signed_contract_value_change,0) AS signed_variations,
       certified.amount AS certified_amount,issued.invoice_count,issued.issued_amount,issued.posted_amount,
       issued.allocated_amount,issued.outstanding_amount,issued.invoice_exceptions
FROM commercial_finance_award_source a
JOIN commercial_contract c ON c.organization_id=a.organization_id AND c.opportunity_id=a.opportunity_id AND c.id=a.contract_id
LEFT JOIN commercial_service_renewal renewal ON renewal.opportunity_id=a.opportunity_id
LEFT JOIN commercial_contract prior ON prior.organization_id=a.organization_id AND prior.id=renewal.source_contract_id
LEFT JOIN commercial_project_issued_variation_value variation ON variation.organization_id=a.organization_id
    AND variation.project_id=a.project_id AND variation.contract_id=a.contract_id AND variation.currency=a.currency
CROSS JOIN LATERAL (
    SELECT coalesce(sum(b.billable_amount),0) AS amount FROM finance_project_billing_certificate b
    WHERE b.organization_id=a.organization_id AND b.project_id=a.project_id AND b.opportunity_id=a.opportunity_id AND b.currency=a.currency
) certified
CROSS JOIN LATERAL (
    SELECT count(*) AS invoice_count,coalesce(sum(invoice.gross_amount),0) AS issued_amount,
           coalesce(sum(j.gross_amount),0) AS posted_amount,
           sum(ar.allocated_amount) FILTER(WHERE NOT ar.reversed AND ar.outstanding_amount>=0
                AND ar.gross_amount=j.gross_amount AND j.gross_amount=invoice.gross_amount) AS allocated_amount,
           sum(ar.outstanding_amount) FILTER(WHERE NOT ar.reversed AND ar.outstanding_amount>=0
                AND ar.gross_amount=j.gross_amount AND j.gross_amount=invoice.gross_amount) AS outstanding_amount,
           count(*) FILTER(WHERE j.id IS NOT NULL AND (ar.journal_id IS NULL OR ar.reversed
               OR ar.outstanding_amount<0 OR ar.gross_amount IS DISTINCT FROM j.gross_amount
               OR j.gross_amount IS DISTINCT FROM invoice.gross_amount)) AS invoice_exceptions
    FROM finance_ar_invoice_candidate i
    JOIN finance_ar_issued_invoice invoice ON invoice.organization_id=i.organization_id AND invoice.candidate_id=i.id
        AND invoice.currency=i.currency
    LEFT JOIN finance_ar_posted_journal j ON j.organization_id=invoice.organization_id AND j.issued_invoice_id=invoice.id
        AND j.currency=invoice.currency
    LEFT JOIN finance_ap_ar_source_balance ar ON ar.organization_id=j.organization_id AND ar.source_kind='AR'
        AND ar.journal_id=j.id AND ar.currency=j.currency
    WHERE i.organization_id=a.organization_id AND i.project_id=a.project_id AND i.opportunity_id=a.opportunity_id
        AND i.signed_contract_id=a.contract_id AND i.currency=a.currency
) issued;
