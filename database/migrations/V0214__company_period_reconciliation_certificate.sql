-- The request retains the exact supporting sources of the company review.
-- Company certification is an append-only event separate from period closing.
CREATE TABLE finance_period_certification_proposal (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    period_id uuid NOT NULL,
    ledger_sha256 char(64) NOT NULL CHECK(ledger_sha256 ~ '^[a-f0-9]{64}$'),
    reconciliation_sha256 char(64) NOT NULL CHECK(reconciliation_sha256 ~ '^[a-f0-9]{64}$'),
    asset_certification_proposal_id uuid NOT NULL REFERENCES finance_asset_certification_proposal(id),
    asset_approval_id uuid NOT NULL REFERENCES approval_request(id),
    company_review_reference varchar(180) NOT NULL CHECK(length(trim(company_review_reference))>=4 AND company_review_reference !~ '[[:cntrl:]]'),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE(organization_id,id),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id)
);
CREATE INDEX finance_period_certification_proposals_period
    ON finance_period_certification_proposal(organization_id,period_id,prepared_at DESC,id);

CREATE TABLE finance_period_certification_record (
    proposal_id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    approval_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    FOREIGN KEY(organization_id,proposal_id) REFERENCES finance_period_certification_proposal(organization_id,id)
);

CREATE FUNCTION guard_finance_period_certification() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_period_certification_proposal;
BEGIN
    SELECT * INTO STRICT p FROM finance_period_certification_proposal WHERE id=NEW.proposal_id AND organization_id=NEW.organization_id;
    PERFORM 1 FROM finance_gl_period WHERE organization_id=p.organization_id AND id=p.period_id FOR UPDATE;
    IF NEW.recorded_at<p.prepared_at OR NOT EXISTS (
        SELECT 1 FROM finance_gl_period_integrity live
        WHERE live.organization_id=p.organization_id AND live.period_id=p.period_id AND live.state='OPEN'
          AND live.date_end<(NEW.recorded_at AT TIME ZONE 'UTC')::date
          AND live.structurally_balanced AND live.snapshot_sha256=p.ledger_sha256
          AND (live.last_posted_at IS NULL OR live.last_posted_at<=NEW.recorded_at)
          AND NOT EXISTS (SELECT FROM finance_gl_period_close f WHERE f.organization_id=live.organization_id AND f.period_id=live.period_id)
    ) OR NOT EXISTS (
        SELECT 1 FROM finance_asset_certification_proposal asset
        JOIN approval_request a ON a.id=p.asset_approval_id AND a.organization_id=asset.organization_id
        JOIN approval_decision d ON d.approval_request_id=a.id
        WHERE asset.organization_id=p.organization_id AND asset.period_id=p.period_id AND asset.id=p.asset_certification_proposal_id
          AND a.subject_type='FINANCE_ASSET_CERTIFICATION' AND a.subject_id=asset.id AND a.subject_version=1
          AND a.policy_key='FINANCE_ASSET_CERTIFICATION_REVIEW' AND a.policy_version=asset.policy_version
          AND a.requester_user_id=asset.prepared_by AND a.state='APPROVED' AND a.completed_at<=p.prepared_at
          AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id<>asset.prepared_by
    ) OR NOT EXISTS (
        SELECT 1 FROM approval_request a
        JOIN approval_decision d ON d.approval_request_id=a.id
        JOIN approval_authority_binding b ON b.id=p.reviewer_binding_id AND b.organization_id=p.organization_id
        JOIN approval_policy_version v ON v.organization_id=p.organization_id AND v.policy_key=a.policy_key
          AND v.version_number=a.policy_version
        WHERE a.id=NEW.approval_id AND a.organization_id=p.organization_id
          AND a.subject_type='FINANCE_COMPANY_PERIOD_CERTIFICATION' AND a.subject_id=p.id AND a.subject_version=1
          AND a.policy_key='FINANCE_COMPANY_PERIOD_CERTIFICATION_REVIEW' AND a.policy_version=p.policy_version
          AND a.requester_user_id=p.prepared_by AND a.state='APPROVED' AND a.completed_at<=NEW.recorded_at
          AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id=b.principal_user_id
          AND d.actor_user_id<>p.prepared_by AND d.actor_user_id<>NEW.recorded_by AND d.decided_at<=NEW.recorded_at
          AND b.authority_key='FINANCE_COMPANY_PERIOD_CERTIFICATION_REVIEWER' AND b.principal_type='USER'
          AND b.active AND b.version=p.reviewer_binding_version
          AND b.effective_from<=NEW.recorded_at AND (b.effective_to IS NULL OR b.effective_to>NEW.recorded_at)
          AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE' AND v.authority_key=b.authority_key
          AND v.effective_from<=NEW.recorded_at AND (v.effective_to IS NULL OR v.effective_to>NEW.recorded_at)
    ) OR EXISTS (
        SELECT FROM finance_period_certification_record r JOIN finance_period_certification_proposal previous
           ON previous.organization_id=r.organization_id AND previous.id=r.proposal_id
        WHERE previous.organization_id=p.organization_id AND previous.period_id=p.period_id
          AND previous.reconciliation_sha256=p.reconciliation_sha256 AND previous.policy_version=p.policy_version
          AND previous.reviewer_binding_id=p.reviewer_binding_id AND previous.reviewer_binding_version=p.reviewer_binding_version
    ) THEN RAISE EXCEPTION 'Current period ledger and independent reconciliation approval required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_period_certification_guard BEFORE INSERT ON finance_period_certification_record
    FOR EACH ROW EXECUTE FUNCTION guard_finance_period_certification();
CREATE TRIGGER finance_period_certification_proposal_immutable BEFORE UPDATE OR DELETE ON finance_period_certification_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_period_certification_proposal_keep BEFORE TRUNCATE ON finance_period_certification_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_period_certification_record_immutable BEFORE UPDATE OR DELETE ON finance_period_certification_record
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_period_certification_record_keep BEFORE TRUNCATE ON finance_period_certification_record
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
