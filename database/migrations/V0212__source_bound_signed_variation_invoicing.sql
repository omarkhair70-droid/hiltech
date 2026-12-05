-- Independently released client variations retain their own billing allowance.
-- The signed award remains immutable; only issued invoices consume capacity.
ALTER TABLE finance_ar_invoice_candidate ADD COLUMN variation_id uuid
    REFERENCES project_contract_variation_outcome(variation_id);
ALTER TABLE finance_ar_invoice_candidate ADD CHECK(variation_id IS NULL
    OR (progress_certificate_id IS NULL AND retention_release_id IS NULL));
CREATE INDEX finance_ar_invoice_candidate_variation ON finance_ar_invoice_candidate(organization_id,variation_id)
    WHERE variation_id IS NOT NULL;

CREATE VIEW finance_ar_billable_variation AS
SELECT v.organization_id,a.opportunity_id,v.project_id,v.contract_id,v.id AS variation_id,
       o.client_reference,v.currency,v.contract_value_change,
       coalesce(issued.amount,0) AS issued_amount,v.contract_value_change-coalesce(issued.amount,0) AS available_amount,
       o.recorded_at
FROM project_contract_variation v
JOIN project_contract_variation_outcome o ON o.organization_id=v.organization_id AND o.project_id=v.project_id AND o.variation_id=v.id
JOIN commercial_finance_award_source a ON a.organization_id=v.organization_id AND a.project_id=v.project_id
    AND a.contract_id=v.contract_id AND a.currency=v.currency
JOIN evidence e ON e.organization_id=v.organization_id AND e.id=o.client_evidence_id
LEFT JOIN LATERAL (
    SELECT sum(i.gross_amount) AS amount FROM finance_ar_invoice_candidate c
    JOIN finance_ar_issued_invoice i ON i.organization_id=c.organization_id AND i.candidate_id=c.id AND i.currency=c.currency
    WHERE c.organization_id=v.organization_id AND c.variation_id=v.id
) issued ON true
WHERE o.result='ISSUED' AND v.contract_value_change>0
    AND service_delivery_evidence_current(v.organization_id,v.project_id,e.id,e.sha256);

CREATE FUNCTION finance_variation_invoice_allowed(c finance_ar_invoice_candidate,occurred_at timestamptz) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT CASE WHEN c.variation_id IS NULL THEN NOT EXISTS (
    SELECT 1 FROM finance_ar_billable_variation v
    WHERE v.organization_id=c.organization_id AND v.opportunity_id=c.opportunity_id
        AND lower(v.client_reference)=lower(c.contractual_billable_reference)
 ) ELSE EXISTS (
    SELECT 1 FROM finance_ar_billable_variation v
    WHERE v.organization_id=c.organization_id AND v.opportunity_id=c.opportunity_id AND v.project_id=c.project_id
      AND v.contract_id=c.signed_contract_id AND v.variation_id=c.variation_id AND v.currency=c.currency
      AND lower(v.client_reference)=lower(c.contractual_billable_reference) AND v.available_amount>=c.requested_amount
      AND v.recorded_at<=occurred_at AND (v.recorded_at AT TIME ZONE 'UTC')::date<=c.invoice_issue_date
 ) END
$$;

CREATE FUNCTION guard_finance_ar_award_capacity() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c finance_ar_invoice_candidate;
        base numeric;
        adjustment numeric;
        issued numeric;
        issued_base numeric;
        event_at timestamptz;
BEGIN
    IF TG_TABLE_NAME='finance_ar_invoice_candidate' THEN
        c:=NEW;
        event_at:=NEW.created_at;
    ELSE
        SELECT * INTO STRICT c FROM finance_ar_invoice_candidate WHERE organization_id=NEW.organization_id AND id=NEW.candidate_id;
        event_at:=NEW.issued_at;
    END IF;
    PERFORM 1 FROM commercial_opportunity WHERE organization_id=c.organization_id AND id=c.opportunity_id FOR UPDATE;
    IF NOT finance_variation_invoice_allowed(c,event_at)
    THEN RAISE EXCEPTION 'The exact signed variation or its available amount changed' USING ERRCODE='23514'; END IF;

    IF TG_TABLE_NAME='finance_ar_issued_invoice' THEN
        SELECT a.total_price,coalesce(v.signed_contract_value_change,0)
        INTO base,adjustment FROM commercial_finance_award_source a
        LEFT JOIN commercial_project_issued_variation_value v ON v.organization_id=a.organization_id AND v.project_id=a.project_id
            AND v.contract_id=a.contract_id AND v.currency=a.currency
        WHERE a.organization_id=c.organization_id AND a.opportunity_id=c.opportunity_id AND a.project_id=c.project_id
            AND a.contract_id=c.signed_contract_id AND a.currency=c.currency;
        SELECT coalesce(sum(i.gross_amount),0),coalesce(sum(i.gross_amount) FILTER(WHERE previous.variation_id IS NULL),0)
        INTO issued,issued_base FROM finance_ar_invoice_candidate previous
        JOIN finance_ar_issued_invoice i ON i.organization_id=previous.organization_id AND i.candidate_id=previous.id
            AND i.currency=previous.currency
        WHERE previous.organization_id=c.organization_id AND previous.opportunity_id=c.opportunity_id
            AND previous.signed_contract_id=c.signed_contract_id AND previous.currency=c.currency;
        IF base IS NULL OR issued+c.requested_amount>base+adjustment
            OR (c.variation_id IS NULL AND issued_base+c.requested_amount>base)
        THEN RAISE EXCEPTION 'Issuance exceeds the current signed award or available base amount' USING ERRCODE='23514'; END IF;
    END IF;
    RETURN NEW;
END;
$$;
-- Lock before the other issuance guards acquire a shared opportunity lock.
CREATE TRIGGER finance_ar_candidate_award_capacity_guard BEFORE INSERT ON finance_ar_invoice_candidate
    FOR EACH ROW EXECUTE FUNCTION guard_finance_ar_award_capacity();
CREATE TRIGGER finance_ar_issued_invoice_award_capacity_guard BEFORE INSERT ON finance_ar_issued_invoice
    FOR EACH ROW EXECUTE FUNCTION guard_finance_ar_award_capacity();

CREATE OR REPLACE FUNCTION finance_renewal_invoice_allowed(c finance_ar_invoice_candidate,at_time timestamptz) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT NOT EXISTS (SELECT 1 FROM commercial_service_renewal r WHERE r.opportunity_id=c.opportunity_id)
    OR (c.retention_release_id IS NOT NULL AND finance_retention_invoice_allowed(c,at_time))
    OR (c.variation_id IS NOT NULL AND finance_variation_invoice_allowed(c,at_time)
        AND EXISTS (
            SELECT 1 FROM finance_renewal_billing_basis b JOIN finance_ar_billable_variation v
              ON v.organization_id=b.organization_id AND v.opportunity_id=b.opportunity_id AND v.contract_id=b.contract_id
            WHERE b.organization_id=c.organization_id AND b.opportunity_id=c.opportunity_id AND b.contract_id=c.signed_contract_id
                AND v.variation_id=c.variation_id AND (v.recorded_at AT TIME ZONE 'UTC')::date BETWEEN b.effective_date AND b.end_date
        ))
    OR EXISTS (
        SELECT 1 FROM finance_renewal_billing_activation a
        JOIN finance_renewal_billing_proposal p ON p.organization_id=a.organization_id AND p.id=a.proposal_id
        WHERE a.organization_id=c.organization_id AND p.opportunity_id=c.opportunity_id
          AND p.contract_id=c.signed_contract_id AND p.certificate_id=c.progress_certificate_id
          AND p.milestone_evidence_id=c.billing_milestone_evidence_id AND p.award_sha256=c.commercial_source_sha256
          AND p.milestone_on<=c.invoice_issue_date AND p.milestone_on<=(at_time AT TIME ZONE 'UTC')::date
          AND a.activated_at<=at_time AND finance_renewal_proposal_current(p)
    )
$$;

-- An unissued draft has no recognized obligation. Keep its history and close
-- its future issuance with the contract alongside the actual settlement.
CREATE OR REPLACE VIEW finance_contract_termination_invoice AS
SELECT d.organization_id,d.opportunity_id,d.project_id,d.signed_contract_id,d.id AS candidate_id,
    i.id AS invoice_id,i.invoice_number,i.gross_amount,i.currency,
    j.id AS journal_id,r.allocated_amount,r.outstanding_amount,r.reversed,
    coalesce(j.id IS NOT NULL AND r.journal_id IS NOT NULL AND NOT r.reversed
        AND r.gross_amount=i.gross_amount AND r.allocated_amount=i.gross_amount AND r.outstanding_amount=0,false) AS fully_settled
FROM finance_ar_invoice_candidate d
JOIN finance_ar_issued_invoice i ON i.organization_id=d.organization_id AND i.candidate_id=d.id AND i.currency=d.currency
LEFT JOIN finance_ar_posted_journal j ON j.organization_id=i.organization_id AND j.issued_invoice_id=i.id AND j.currency=i.currency
LEFT JOIN finance_ap_ar_source_balance r ON r.organization_id=j.organization_id AND r.journal_id=j.id
    AND r.source_kind='AR' AND r.currency=j.currency;

CREATE OR REPLACE FUNCTION finance_contract_retention_open_count(org uuid,contract uuid) RETURNS bigint LANGUAGE sql STABLE AS $$
    SELECT (SELECT count(*) FROM finance_project_retention_source s WHERE s.organization_id=org AND s.contract_id=contract
                AND s.held_amount>s.released_amount)
         + (SELECT count(*) FROM finance_project_retention_release r JOIN finance_project_retention_proposal p
               ON p.organization_id=r.organization_id AND p.id=r.proposal_id
            WHERE p.organization_id=org AND p.contract_id=contract AND NOT EXISTS (
                SELECT 1 FROM finance_ar_invoice_candidate c JOIN finance_ar_issued_invoice i
                   ON i.organization_id=c.organization_id AND i.candidate_id=c.id
                WHERE c.organization_id=org AND c.retention_release_id=p.id))
$$;
