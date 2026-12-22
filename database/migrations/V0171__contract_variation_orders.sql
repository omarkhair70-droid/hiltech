CREATE TABLE project_contract_variation (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    work_package_id uuid NOT NULL,
    contract_id uuid NOT NULL REFERENCES commercial_contract(id),
    contract_evidence_id uuid NOT NULL REFERENCES evidence(id),
    revises_id uuid,
    project_baseline integer NOT NULL,
    package_version bigint NOT NULL,
    reference varchar(96) NOT NULL CHECK (length(btrim(reference))>0),
    private_issue text NOT NULL CHECK (length(btrim(private_issue)) BETWEEN 1 AND 4000),
    technical_assessment text NOT NULL CHECK (length(btrim(technical_assessment)) BETWEEN 1 AND 4000),
    schedule_assessment text NOT NULL CHECK (length(btrim(schedule_assessment)) BETWEEN 1 AND 4000),
    cost_assessment text NOT NULL CHECK (length(btrim(cost_assessment)) BETWEEN 1 AND 4000),
    original_scope text,
    approved_scope text NOT NULL CHECK (length(btrim(approved_scope)) BETWEEN 1 AND 8000),
    original_end date,
    proposed_end date,
    currency varchar(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    contract_value_change numeric(20,4) NOT NULL,
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    review_version bigint NOT NULL CHECK (review_version>0),
    review_policy_version integer NOT NULL,
    binding_id uuid NOT NULL,
    binding_version bigint NOT NULL,
    UNIQUE(id,organization_id,project_id),
    FOREIGN KEY(project_id,organization_id) REFERENCES project(id,organization_id),
    FOREIGN KEY(work_package_id,organization_id,project_id) REFERENCES work_package(id,organization_id,project_id),
    FOREIGN KEY(revises_id,organization_id,project_id) REFERENCES project_contract_variation(id,organization_id,project_id)
);
CREATE INDEX project_variation_scope ON project_contract_variation(organization_id,project_id,prepared_at DESC);

CREATE TABLE project_contract_variation_outcome (
    variation_id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    result varchar(12) NOT NULL CHECK (result IN ('ISSUED','REFUSED')),
    client_evidence_id uuid NOT NULL UNIQUE REFERENCES evidence(id),
    client_reference varchar(180) NOT NULL CHECK (length(btrim(client_reference))>0),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    FOREIGN KEY(variation_id,organization_id,project_id) REFERENCES project_contract_variation(id,organization_id,project_id)
);
CREATE UNIQUE INDEX project_variation_contract_reference ON project_contract_variation(organization_id,project_id,reference)
    WHERE revises_id IS NULL;

CREATE UNIQUE INDEX project_variation_one_successor ON project_contract_variation(revises_id) WHERE revises_id IS NOT NULL;

CREATE FUNCTION guard_project_variation_outcome() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    v project_contract_variation;
    p project;
    w work_package;
BEGIN
    SELECT * INTO STRICT v FROM project_contract_variation WHERE id=NEW.variation_id
        AND organization_id=NEW.organization_id AND project_id=NEW.project_id;
    SELECT * INTO STRICT p FROM project WHERE id=v.project_id AND organization_id=v.organization_id FOR UPDATE;
    SELECT * INTO STRICT w FROM work_package WHERE id=v.work_package_id AND organization_id=v.organization_id
        AND project_id=v.project_id FOR UPDATE;
    IF NOT EXISTS (
        SELECT 1 FROM commercial_support_contract_source s JOIN commercial_contract c ON c.id=s.contract_id
        JOIN commercial_quote_version q ON q.id=c.quote_version_id AND q.organization_id=c.organization_id
        WHERE s.organization_id=v.organization_id AND s.project_id=v.project_id
            AND s.contract_id=v.contract_id AND s.signed_evidence_id=v.contract_evidence_id AND q.currency=v.currency
    ) THEN RAISE EXCEPTION 'Variation signed contract source has changed' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id
        WHERE a.organization_id=v.organization_id AND a.subject_type='PROJECT_CONTRACT_VARIATION'
            AND a.subject_id=v.id AND a.subject_version=v.review_version AND a.policy_key='PROJECT_CONTRACT_VARIATION_REVIEW'
            AND a.policy_version=v.review_policy_version AND a.requester_user_id=v.prepared_by
            AND a.state='APPROVED' AND d.decision='APPROVE' AND d.subject_version=v.review_version AND d.actor_user_id<>v.prepared_by
    ) THEN RAISE EXCEPTION 'Independent variation approval required before recording the client decision' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM evidence e JOIN evidence_upload_session u ON u.evidence_id=e.id
        JOIN service_delivery_document_slot s ON s.id=e.target_id AND s.organization_id=e.organization_id
        WHERE e.id=NEW.client_evidence_id AND s.organization_id=v.organization_id AND s.project_id=v.project_id AND s.purpose='CLIENT_RESPONSE'
            AND e.target_type='SERVICE_DELIVERY_DOCUMENT' AND e.evidence_type_code='SERVICE_DELIVERY_CLIENT_RESPONSE'
            AND e.client_visibility_mode='INTERNAL_ONLY' AND e.storage_state='READY' AND u.state='READY'
            AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
            AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes AND e.object_key_ref IS NOT NULL
    ) THEN RAISE EXCEPTION 'A verified private client decision for this project must be attached' USING ERRCODE='23514'; END IF;
    IF NEW.result='ISSUED' THEN
        IF p.baseline_version<>v.project_baseline OR w.baseline_version<>v.project_baseline OR w.version<>v.package_version
            OR w.description IS DISTINCT FROM v.original_scope OR w.planned_end IS DISTINCT FROM v.original_end
            OR p.lifecycle_state NOT IN ('PLANNING','READY','ACTIVE','ON_HOLD')
            OR w.state NOT IN ('PLANNED','ACTIVE')
        THEN RAISE EXCEPTION 'Project scope changed while the variation was reviewed' USING ERRCODE='23514'; END IF;

        UPDATE work_package SET description=v.approved_scope, planned_end=v.proposed_end, updated_at=NEW.recorded_at,
            version=version+1 WHERE id=w.id;
        UPDATE project SET updated_at=NEW.recorded_at, version=version+1 WHERE id=p.id;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER project_variation_outcome_guard BEFORE INSERT ON project_contract_variation_outcome
    FOR EACH ROW EXECUTE FUNCTION guard_project_variation_outcome();
CREATE TRIGGER project_variation_draft_immutable BEFORE UPDATE OR DELETE ON project_contract_variation
    FOR EACH ROW EXECUTE FUNCTION commercial_reject_snapshot_mutation();
CREATE TRIGGER project_variation_outcome_immutable BEFORE UPDATE OR DELETE ON project_contract_variation_outcome
    FOR EACH ROW EXECUTE FUNCTION commercial_reject_snapshot_mutation();

CREATE VIEW commercial_project_issued_variation_value AS
SELECT v.organization_id,v.project_id,v.contract_id,v.currency,
       count(*) AS issued_variation_count,sum(v.contract_value_change) AS signed_contract_value_change
FROM project_contract_variation v JOIN project_contract_variation_outcome o ON o.variation_id=v.id
WHERE o.result='ISSUED'
GROUP BY v.organization_id,v.project_id,v.contract_id,v.currency;
