-- A retention release invoices an explicitly documented portion of a prior
-- certificate deduction. The original quantity, invoice and collections stay
-- in their existing records. One release can back at most one supplemental draft.
CREATE TABLE finance_project_retention_proposal (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    opportunity_id uuid NOT NULL,
    contract_id uuid NOT NULL,
    certificate_id uuid NOT NULL REFERENCES project_progress_certificate_release(certificate_id),
    evidence_id uuid NOT NULL REFERENCES evidence(id),
    evidence_sha256 char(64) NOT NULL CHECK(evidence_sha256 ~ '^[a-f0-9]{64}$'),
    award_sha256 char(64) NOT NULL CHECK(award_sha256 ~ '^[a-f0-9]{64}$'),
    held_amount numeric(20,4) NOT NULL CHECK(held_amount>0),
    amount numeric(20,4) NOT NULL CHECK(amount>0 AND amount<=held_amount),
    release_on date NOT NULL,
    release_reference varchar(140) NOT NULL CHECK(length(btrim(release_reference))>=8),
    original_journal_id uuid NOT NULL REFERENCES finance_ar_posted_journal(id),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    FOREIGN KEY(contract_id,organization_id,opportunity_id) REFERENCES commercial_contract(id,organization_id,opportunity_id),
    UNIQUE(id,organization_id,certificate_id)
);
CREATE INDEX finance_project_retention_proposal_certificate ON finance_project_retention_proposal(organization_id,certificate_id);
CREATE TABLE finance_project_retention_release (
    proposal_id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    certificate_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    released_at timestamptz NOT NULL,
    released_by uuid NOT NULL REFERENCES user_identity(id),
    FOREIGN KEY(proposal_id,organization_id,certificate_id) REFERENCES finance_project_retention_proposal(id,organization_id,certificate_id),
    UNIQUE(proposal_id,organization_id)
);
CREATE INDEX finance_project_retention_release_certificate ON finance_project_retention_release(organization_id,certificate_id);
ALTER TABLE finance_ar_invoice_candidate ADD COLUMN retention_release_id uuid UNIQUE;
ALTER TABLE finance_ar_invoice_candidate
    ADD FOREIGN KEY(retention_release_id,organization_id) REFERENCES finance_project_retention_release(proposal_id,organization_id),
    ADD CHECK(retention_release_id IS NULL OR progress_certificate_id IS NULL);

CREATE VIEW finance_project_retention_source AS
SELECT c.organization_id,c.opportunity_id,c.project_id,i.signed_contract_id AS contract_id,c.id AS certificate_id,
       c.certificate_reference,c.deduction,c.currency,j.id AS journal_id,
       b.allocated_amount,b.outstanding_amount,
       held.amount AS held_amount,coalesce(held.released,0) AS released_amount
FROM project_progress_certificate c
JOIN project_progress_certificate_release cr ON cr.organization_id=c.organization_id AND cr.project_id=c.project_id AND cr.certificate_id=c.id
JOIN finance_ar_invoice_candidate i ON i.organization_id=c.organization_id AND i.project_id=c.project_id
    AND i.opportunity_id=c.opportunity_id AND i.progress_certificate_id=c.id AND i.currency=c.currency
JOIN finance_ar_issued_invoice d ON d.organization_id=i.organization_id AND d.candidate_id=i.id AND d.currency=i.currency
JOIN finance_ar_posted_journal j ON j.organization_id=d.organization_id AND j.issued_invoice_id=d.id AND j.currency=d.currency
JOIN finance_ap_ar_source_balance b ON b.organization_id=j.organization_id AND b.journal_id=j.id AND b.source_kind='AR'
    AND b.currency=j.currency AND NOT b.reversed AND b.gross_amount=d.gross_amount AND b.outstanding_amount>=0
    AND b.allocated_amount>=0 AND b.allocated_amount+b.outstanding_amount=b.gross_amount
LEFT JOIN LATERAL (
    SELECT min(p.held_amount) AS amount,sum(p.amount) AS released
    FROM finance_project_retention_release r JOIN finance_project_retention_proposal p
       ON p.organization_id=r.organization_id AND p.id=r.proposal_id AND p.certificate_id=r.certificate_id
    WHERE r.organization_id=c.organization_id AND r.certificate_id=c.id
) held ON true
WHERE c.deduction>0;

CREATE FUNCTION finance_retention_proposal_current(p finance_project_retention_proposal) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT EXISTS (
    SELECT 1 FROM finance_project_retention_source s
    JOIN finance_contract_termination_scope a ON a.organization_id=s.organization_id
       AND a.opportunity_id=s.opportunity_id AND a.contract_id=s.contract_id AND a.project_id=s.project_id
    JOIN evidence e ON e.id=p.evidence_id AND e.organization_id=s.organization_id
        AND e.target_type='FINANCE_CLIENT_BILLING_MILESTONE' AND e.target_id=s.opportunity_id
    JOIN evidence_upload_session u ON u.evidence_id=e.id
    JOIN finance_ar_document_source_binding b ON b.evidence_id=e.id
    WHERE s.organization_id=p.organization_id AND s.opportunity_id=p.opportunity_id AND s.contract_id=p.contract_id
      AND s.certificate_id=p.certificate_id AND s.journal_id=p.original_journal_id
      AND p.held_amount<=s.deduction AND (s.held_amount IS NULL OR s.held_amount=p.held_amount)
      AND s.released_amount+p.amount<=p.held_amount
      AND finance_contract_billing_open(s.organization_id,s.contract_id)
      AND e.evidence_type_code='FINANCE_CLIENT_BILLING_MILESTONE' AND e.classification_code='HIGHLY_RESTRICTED'
      AND e.client_visibility_mode='INTERNAL_ONLY' AND e.security_scan_class='SIGNED_DOCUMENT'
      AND e.storage_state='READY' AND u.state='READY' AND e.content_type='application/pdf'
      AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL AND e.object_key_ref IS NOT NULL
      AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes AND e.sha256=p.evidence_sha256
      AND b.source_sha256=p.award_sha256
      AND NOT EXISTS (
        SELECT 1 FROM finance_ar_invoice_candidate c WHERE c.organization_id=p.organization_id AND c.opportunity_id=p.opportunity_id
          AND c.retention_release_id IS NULL AND (c.billing_milestone_evidence_id=p.evidence_id OR
              lower(c.contractual_billable_reference)=lower(p.release_reference))
      )
      AND NOT EXISTS (
        SELECT 1 FROM finance_project_retention_release r JOIN finance_project_retention_proposal x
          ON x.organization_id=r.organization_id AND x.id=r.proposal_id WHERE x.organization_id=p.organization_id
          AND x.opportunity_id=p.opportunity_id AND (lower(x.release_reference)=lower(p.release_reference) OR x.evidence_id=p.evidence_id)
      )
 )
$$;

CREATE FUNCTION guard_finance_project_retention_release() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_project_retention_proposal;
BEGIN
    SELECT * INTO STRICT p FROM finance_project_retention_proposal WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
    PERFORM 1 FROM commercial_opportunity WHERE organization_id=p.organization_id AND id=p.opportunity_id FOR UPDATE;
    PERFORM 1 FROM finance_ar_posted_journal WHERE organization_id=p.organization_id AND id=p.original_journal_id FOR UPDATE;
    IF NOT finance_retention_proposal_current(p) OR p.release_on>(NEW.released_at AT TIME ZONE 'UTC')::date
        OR NEW.released_at<p.prepared_at OR NOT EXISTS (
        SELECT 1 FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id
        JOIN approval_authority_binding b ON b.id=p.reviewer_binding_id AND b.organization_id=p.organization_id
        JOIN approval_policy_version v ON v.organization_id=p.organization_id
            AND v.policy_key=a.policy_key AND v.version_number=a.policy_version
        WHERE a.id=NEW.approval_request_id AND a.organization_id=p.organization_id
          AND a.subject_type='FINANCE_PROJECT_RETENTION' AND a.subject_id=p.id AND a.subject_version=1
          AND a.policy_key='FINANCE_PROJECT_RETENTION_REVIEW' AND a.policy_version=p.policy_version
          AND a.requester_user_id=p.prepared_by AND a.state='APPROVED' AND a.completed_at<=NEW.released_at
          AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id=b.principal_user_id
          AND d.actor_user_id<>p.prepared_by AND d.actor_user_id<>NEW.released_by AND d.decided_at<=NEW.released_at
          AND b.authority_key='FINANCE_PROJECT_RETENTION_REVIEWER' AND b.principal_type='USER'
          AND b.active AND b.version=p.reviewer_binding_version
          AND b.effective_from<=NEW.released_at AND (b.effective_to IS NULL OR b.effective_to>NEW.released_at)
          AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE' AND v.authority_key=b.authority_key
          AND v.effective_from<=NEW.released_at AND (v.effective_to IS NULL OR v.effective_to>NEW.released_at)
    ) THEN RAISE EXCEPTION 'Exact independent retention approval and remaining amount required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_project_retention_release_guard BEFORE INSERT ON finance_project_retention_release
    FOR EACH ROW EXECUTE FUNCTION guard_finance_project_retention_release();
CREATE TRIGGER finance_project_retention_release_immutable BEFORE UPDATE OR DELETE ON finance_project_retention_release
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_project_retention_release_no_truncate BEFORE TRUNCATE ON finance_project_retention_release
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_project_retention_proposal_immutable BEFORE UPDATE OR DELETE ON finance_project_retention_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_project_retention_proposal_no_truncate BEFORE TRUNCATE ON finance_project_retention_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE VIEW finance_retention_billing_release AS
SELECT p.*,r.released_at,s.project_id,s.currency
FROM finance_project_retention_release r
JOIN finance_project_retention_proposal p ON p.id=r.proposal_id AND p.organization_id=r.organization_id
JOIN finance_project_retention_source s ON s.organization_id=p.organization_id AND s.opportunity_id=p.opportunity_id
    AND s.contract_id=p.contract_id AND s.certificate_id=p.certificate_id AND s.journal_id=p.original_journal_id
JOIN evidence e ON e.id=p.evidence_id AND e.organization_id=p.organization_id AND e.sha256=p.evidence_sha256
JOIN evidence_upload_session u ON u.evidence_id=e.id AND u.expected_sha256=e.sha256 AND u.expected_size_bytes=e.size_bytes
WHERE e.storage_state='READY' AND u.state='READY';

CREATE FUNCTION finance_retention_invoice_allowed(c finance_ar_invoice_candidate,at_time timestamptz) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT CASE WHEN c.retention_release_id IS NULL THEN NOT EXISTS (
    SELECT 1 FROM finance_project_retention_proposal p
    WHERE p.organization_id=c.organization_id AND p.opportunity_id=c.opportunity_id
       AND (lower(p.release_reference)=lower(c.contractual_billable_reference) OR p.evidence_id=c.billing_milestone_evidence_id)
 ) ELSE EXISTS (
    SELECT 1 FROM finance_retention_billing_release p WHERE p.id=c.retention_release_id AND p.organization_id=c.organization_id
       AND p.opportunity_id=c.opportunity_id AND p.project_id=c.project_id AND p.contract_id=c.signed_contract_id
       AND p.currency=c.currency AND p.amount=c.requested_amount AND p.evidence_id=c.billing_milestone_evidence_id
       AND p.award_sha256=c.commercial_source_sha256 AND lower(p.release_reference)=lower(c.contractual_billable_reference)
       AND p.release_on<=c.invoice_issue_date AND p.released_at<=at_time
 ) END
$$;
CREATE FUNCTION guard_retention_invoice() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c finance_ar_invoice_candidate;
BEGIN
    IF TG_TABLE_NAME='finance_ar_invoice_candidate' THEN
        c:=NEW;
        IF finance_retention_invoice_allowed(c,NEW.created_at) THEN RETURN NEW; END IF;
    ELSE
        SELECT * INTO STRICT c FROM finance_ar_invoice_candidate WHERE organization_id=NEW.organization_id AND id=NEW.candidate_id;
        IF finance_retention_invoice_allowed(c,NEW.issued_at) THEN RETURN NEW; END IF;
    END IF;
    RAISE EXCEPTION 'Use the exact independently released retention entitlement' USING ERRCODE='23514';
END;
$$;
CREATE TRIGGER finance_ar_candidate_retention_guard BEFORE INSERT ON finance_ar_invoice_candidate
    FOR EACH ROW EXECUTE FUNCTION guard_retention_invoice();
CREATE TRIGGER finance_ar_issued_invoice_retention_guard BEFORE INSERT ON finance_ar_issued_invoice
    FOR EACH ROW EXECUTE FUNCTION guard_retention_invoice();

CREATE FUNCTION finance_contract_retention_open_count(org uuid,contract uuid) RETURNS bigint LANGUAGE sql STABLE AS $$
    SELECT (SELECT count(*) FROM finance_project_retention_source s WHERE s.organization_id=org AND s.contract_id=contract
                AND s.held_amount>s.released_amount)
         + (SELECT count(*) FROM finance_project_retention_release r JOIN finance_project_retention_proposal p
               ON p.organization_id=r.organization_id AND p.id=r.proposal_id
            WHERE p.organization_id=org AND p.contract_id=contract AND NOT EXISTS (
                SELECT 1 FROM finance_ar_invoice_candidate i WHERE i.organization_id=org AND i.retention_release_id=p.id))
$$;
CREATE FUNCTION guard_termination_unsettled_retention() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
   IF finance_contract_retention_open_count(NEW.organization_id,NEW.contract_id)>0 THEN
       RAISE EXCEPTION 'The contract has held or unbilled retention' USING ERRCODE='23514';
   END IF;
   RETURN NEW;
END;
$$;
CREATE TRIGGER finance_contract_termination_retention_guard BEFORE INSERT ON finance_contract_termination
    FOR EACH ROW EXECUTE FUNCTION guard_termination_unsettled_retention();

-- The original progress invoice already passed the renewal milestone gate.
-- A supplemental draft uses the separately approved retention release.
CREATE OR REPLACE FUNCTION finance_renewal_invoice_allowed(c finance_ar_invoice_candidate,at_time timestamptz) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT NOT EXISTS (SELECT 1 FROM commercial_service_renewal r WHERE r.opportunity_id=c.opportunity_id)
    OR (c.retention_release_id IS NOT NULL AND finance_retention_invoice_allowed(c,at_time))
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
