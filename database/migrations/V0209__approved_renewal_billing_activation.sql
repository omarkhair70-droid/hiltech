-- A signed renewal identifies the service term. A separate approved packet
-- authorizes one exact released milestone for Finance's existing AR workflow.
CREATE VIEW finance_renewal_billing_basis AS
SELECT a.organization_id,a.opportunity_id,a.project_id,a.contract_id,a.currency,
       c.contract_code,c.effective_date,c.end_date,c.signed_evidence_id,
       signed.sha256 AS signed_sha256,r.source_contract_id,p.end_date AS predecessor_end,
       p.signed_evidence_id AS predecessor_evidence_id,prior.sha256 AS predecessor_sha256
FROM commercial_finance_award_source a
JOIN commercial_contract c ON c.organization_id=a.organization_id AND c.id=a.contract_id
JOIN commercial_service_renewal r ON r.opportunity_id=a.opportunity_id
JOIN commercial_service_renewal_source p ON p.organization_id=a.organization_id AND p.contract_id=r.source_contract_id
    AND p.client_organization_id=a.client_organization_id
JOIN evidence signed ON signed.id=c.signed_evidence_id
JOIN evidence prior ON prior.id=p.signed_evidence_id
WHERE c.state='SIGNED' AND length(btrim(c.maintenance_terms))>0
    AND c.effective_date>p.end_date AND c.end_date>=c.effective_date
    AND service_delivery_evidence_current(a.organization_id,a.project_id,signed.id,signed.sha256);

CREATE TABLE finance_renewal_billing_proposal (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    opportunity_id uuid NOT NULL,
    contract_id uuid NOT NULL,
    certificate_id uuid NOT NULL REFERENCES project_progress_certificate_release(certificate_id),
    milestone_on date NOT NULL,
    milestone_evidence_id uuid NOT NULL REFERENCES evidence(id),
    milestone_sha256 char(64) NOT NULL CHECK(milestone_sha256 ~ '^[a-f0-9]{64}$'),
    award_sha256 char(64) NOT NULL CHECK(award_sha256 ~ '^[a-f0-9]{64}$'),
    term_sha256 char(64) NOT NULL CHECK(term_sha256 ~ '^[a-f0-9]{64}$'),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    FOREIGN KEY(contract_id,organization_id,opportunity_id) REFERENCES commercial_contract(id,organization_id,opportunity_id),
    UNIQUE(id,organization_id),
    UNIQUE(id,organization_id,certificate_id)
);
CREATE INDEX finance_renewal_billing_proposal_award ON finance_renewal_billing_proposal(organization_id,opportunity_id,prepared_at DESC);

CREATE TABLE finance_renewal_billing_activation (
    proposal_id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    certificate_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    operation_id uuid NOT NULL UNIQUE,
    activated_by uuid NOT NULL REFERENCES user_identity(id),
    activated_at timestamptz NOT NULL,
    FOREIGN KEY(proposal_id,organization_id,certificate_id)
        REFERENCES finance_renewal_billing_proposal(id,organization_id,certificate_id)
);

CREATE FUNCTION finance_renewal_term_sha256(b finance_renewal_billing_basis) RETURNS text
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT encode(sha256(convert_to(concat_ws('|',b.organization_id,b.opportunity_id,b.project_id,b.contract_id,
        b.effective_date,b.end_date,b.signed_evidence_id,b.signed_sha256,b.source_contract_id,b.predecessor_end,
        b.predecessor_evidence_id,b.predecessor_sha256),'UTF8')),'hex')
$$;

CREATE FUNCTION finance_renewal_proposal_current(p finance_renewal_billing_proposal) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT EXISTS (
    SELECT 1 FROM finance_renewal_billing_basis b
    JOIN project_progress_certificate c ON c.organization_id=b.organization_id AND c.project_id=b.project_id
        AND c.opportunity_id=b.opportunity_id AND c.id=p.certificate_id AND c.currency=b.currency
    JOIN project_progress_certificate_release r ON r.organization_id=c.organization_id AND r.project_id=c.project_id
        AND r.certificate_id=c.id
    JOIN commercial_finance_award_source a ON a.organization_id=b.organization_id AND a.opportunity_id=b.opportunity_id
        AND a.quote_version_id=c.quote_id AND a.contract_id=b.contract_id
    JOIN evidence e ON e.organization_id=b.organization_id AND e.target_id=b.opportunity_id AND e.id=p.milestone_evidence_id
    JOIN evidence_upload_session u ON u.evidence_id=e.id
    JOIN finance_ar_document_source_binding bind ON bind.evidence_id=e.id
    WHERE b.organization_id=p.organization_id AND b.opportunity_id=p.opportunity_id AND b.contract_id=p.contract_id
      AND finance_renewal_term_sha256(b)=p.term_sha256 AND p.milestone_on BETWEEN b.effective_date AND b.end_date
      AND e.target_type='FINANCE_CLIENT_BILLING_MILESTONE' AND e.storage_state='READY' AND u.state='READY'
      AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL AND e.object_key_ref IS NOT NULL
      AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes AND e.sha256=p.milestone_sha256
      AND bind.source_sha256=p.award_sha256
 )
$$;

CREATE FUNCTION guard_finance_renewal_activation() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_renewal_billing_proposal;
BEGIN
    SELECT * INTO STRICT p FROM finance_renewal_billing_proposal WHERE id=NEW.proposal_id
        AND organization_id=NEW.organization_id;
    PERFORM 1 FROM commercial_opportunity WHERE organization_id=p.organization_id AND id=p.opportunity_id FOR UPDATE;
    IF NOT finance_renewal_proposal_current(p) OR NEW.activated_at<p.prepared_at OR NOT EXISTS (
        SELECT 1 FROM approval_request a
        JOIN approval_decision d ON d.approval_request_id=a.id
        JOIN approval_authority_binding b ON b.id=p.reviewer_binding_id AND b.organization_id=p.organization_id
        JOIN approval_policy_version v ON v.organization_id=p.organization_id
            AND v.policy_key=a.policy_key AND v.version_number=a.policy_version
        WHERE a.id=NEW.approval_request_id AND a.organization_id=p.organization_id
          AND a.subject_type='FINANCE_RENEWAL_BILLING' AND a.subject_id=p.id AND a.subject_version=1
          AND a.policy_key='FINANCE_RENEWAL_BILLING_REVIEW' AND a.policy_version=p.policy_version
          AND a.requester_user_id=p.prepared_by AND a.state='APPROVED' AND a.completed_at<=NEW.activated_at
          AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id=b.principal_user_id
          AND d.actor_user_id<>p.prepared_by AND d.actor_user_id<>NEW.activated_by AND d.decided_at<=NEW.activated_at
          AND b.authority_key='FINANCE_RENEWAL_BILLING_REVIEWER' AND b.principal_type='USER'
          AND b.active AND b.version=p.reviewer_binding_version
          AND b.effective_from<=NEW.activated_at AND (b.effective_to IS NULL OR b.effective_to>NEW.activated_at)
          AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE' AND v.authority_key=b.authority_key
          AND v.effective_from<=NEW.activated_at AND (v.effective_to IS NULL OR v.effective_to>NEW.activated_at)
    ) THEN RAISE EXCEPTION 'Current independent approval for the exact signed renewal milestone is required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER finance_renewal_billing_activation_guard BEFORE INSERT ON finance_renewal_billing_activation
    FOR EACH ROW EXECUTE FUNCTION guard_finance_renewal_activation();
CREATE TRIGGER finance_renewal_billing_activation_immutable BEFORE UPDATE OR DELETE ON finance_renewal_billing_activation
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_renewal_billing_activation_no_truncate BEFORE TRUNCATE ON finance_renewal_billing_activation
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_renewal_billing_proposal_immutable BEFORE UPDATE OR DELETE ON finance_renewal_billing_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_renewal_billing_proposal_no_truncate BEFORE TRUNCATE ON finance_renewal_billing_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE FUNCTION finance_renewal_invoice_allowed(c finance_ar_invoice_candidate, at_time timestamptz) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT NOT EXISTS (SELECT 1 FROM commercial_service_renewal r WHERE r.opportunity_id=c.opportunity_id)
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

CREATE FUNCTION guard_new_renewal_candidate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT finance_renewal_invoice_allowed(NEW,NEW.created_at) THEN
        RAISE EXCEPTION 'The exact renewal milestone must be activated before drafting' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_ar_candidate_renewal_guard BEFORE INSERT ON finance_ar_invoice_candidate
    FOR EACH ROW EXECUTE FUNCTION guard_new_renewal_candidate();

CREATE FUNCTION guard_issued_renewal_invoice() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c finance_ar_invoice_candidate;
BEGIN
    SELECT * INTO STRICT c FROM finance_ar_invoice_candidate WHERE organization_id=NEW.organization_id AND id=NEW.candidate_id;
    PERFORM 1 FROM commercial_opportunity WHERE organization_id=c.organization_id AND id=c.opportunity_id FOR SHARE;
    IF NOT finance_renewal_invoice_allowed(c,NEW.issued_at) THEN
        RAISE EXCEPTION 'The exact renewal milestone must be current at invoice issuance' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_ar_issued_invoice_renewal_guard BEFORE INSERT ON finance_ar_issued_invoice
    FOR EACH ROW EXECUTE FUNCTION guard_issued_renewal_invoice();
