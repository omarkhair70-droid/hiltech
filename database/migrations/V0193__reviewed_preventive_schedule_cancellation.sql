CREATE TABLE service_preventive_cancellation (
    id uuid PRIMARY KEY,
    schedule_id uuid NOT NULL REFERENCES service_preventive_schedule(id),
    effective_date date NOT NULL,
    evidence_id uuid NOT NULL REFERENCES evidence(id),
    evidence_sha256 char(64) NOT NULL CHECK (evidence_sha256 ~ '^[0-9a-f]{64}$'),
    reason varchar(500) NOT NULL CHECK (length(btrim(reason)) > 0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    review_version bigint NOT NULL CHECK (review_version > 0),
    policy_version integer NOT NULL CHECK (policy_version > 0),
    binding_id uuid NOT NULL,
    binding_version bigint NOT NULL CHECK (binding_version > 0),
    UNIQUE (id,schedule_id)
);
CREATE INDEX service_preventive_cancellation_schedule ON service_preventive_cancellation(schedule_id,prepared_at DESC);

CREATE TABLE service_preventive_cancellation_event (
    schedule_id uuid PRIMARY KEY REFERENCES service_preventive_schedule(id),
    cancellation_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    FOREIGN KEY (cancellation_id,schedule_id) REFERENCES service_preventive_cancellation(id,schedule_id)
);

CREATE TABLE service_preventive_cancellation_view (
    approval_request_id uuid NOT NULL REFERENCES approval_request(id),
    cancellation_id uuid NOT NULL REFERENCES service_preventive_cancellation(id),
    reviewer_id uuid NOT NULL REFERENCES user_identity(id),
    opened_at timestamptz NOT NULL,
    PRIMARY KEY (approval_request_id,cancellation_id,reviewer_id)
);

CREATE VIEW service_preventive_schedule_cutoff AS
SELECT e.schedule_id,c.effective_date,c.id AS cancellation_id
FROM service_preventive_cancellation_event e
JOIN service_preventive_cancellation c ON c.id=e.cancellation_id AND c.schedule_id=e.schedule_id;

CREATE FUNCTION service_preventive_cancellation_evidence(org uuid, project_id uuid, proof_id uuid, proof_hash text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT service_delivery_evidence_current(org,project_id,proof_id,proof_hash) AND EXISTS (
        SELECT 1 FROM evidence e JOIN service_delivery_document_slot d ON d.id=e.target_id
        WHERE e.id=proof_id AND e.organization_id=org AND d.organization_id=org
            AND e.target_type='SERVICE_DELIVERY_DOCUMENT' AND d.project_id=service_preventive_cancellation_evidence.project_id
            AND d.purpose IN ('AGREEMENT','CLIENT_RESPONSE')
            AND NOT EXISTS(SELECT 1 FROM evidence replacement
                WHERE replacement.supersedes_evidence_id=e.id AND replacement.storage_state='READY')
    );
$$;

CREATE FUNCTION guard_preventive_cancellation_event() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE s service_preventive_schedule;
        c service_preventive_cancellation;
BEGIN
    SELECT * INTO STRICT s FROM service_preventive_schedule WHERE id=NEW.schedule_id;
    PERFORM 1 FROM project WHERE id=s.project_id AND organization_id=s.organization_id FOR UPDATE;
    SELECT * INTO STRICT c FROM service_preventive_cancellation WHERE id=NEW.cancellation_id AND schedule_id=s.id;
    IF c.effective_date NOT BETWEEN s.first_due AND s.last_due
        OR c.effective_date < (c.prepared_at AT TIME ZONE s.time_zone)::date
        OR NEW.recorded_at<c.prepared_at
        OR NOT EXISTS(SELECT 1 FROM service_preventive_occurrence WHERE schedule_id=s.id)
        OR NOT service_preventive_cancellation_evidence(s.organization_id,s.project_id,c.evidence_id,c.evidence_sha256)
        OR NOT EXISTS (
            SELECT 1 FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id
            WHERE a.id=NEW.approval_request_id AND a.organization_id=s.organization_id
                AND a.subject_type='SERVICE_PREVENTIVE_CANCELLATION' AND a.subject_id=c.id
                AND a.subject_version=c.review_version AND a.policy_key='SERVICE_PREVENTIVE_SCHEDULE_REVIEW'
                AND a.policy_version=c.policy_version AND a.requester_user_id=c.prepared_by
                AND a.state='APPROVED' AND d.decision='APPROVE' AND d.subject_version=c.review_version
                AND d.actor_user_id<>c.prepared_by
                AND EXISTS (
                    SELECT 1 FROM service_preventive_cancellation_view v
                    WHERE v.approval_request_id=a.id AND v.cancellation_id=c.id
                        AND v.reviewer_id=d.actor_user_id AND v.opened_at BETWEEN c.prepared_at AND d.decided_at
                )
        )
    THEN RAISE EXCEPTION 'Exact approved preventive cancellation and current evidence required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER service_preventive_cancellation_event_guard BEFORE INSERT ON service_preventive_cancellation_event
    FOR EACH ROW EXECUTE FUNCTION guard_preventive_cancellation_event();

CREATE FUNCTION guard_preventive_schedule_cutoff() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE s service_preventive_schedule;
        cutoff date;
BEGIN
    SELECT * INTO STRICT s FROM service_preventive_schedule WHERE id=NEW.schedule_id;
    PERFORM 1 FROM project WHERE id=s.project_id AND organization_id=s.organization_id FOR UPDATE;
    SELECT effective_date INTO cutoff FROM service_preventive_schedule_cutoff WHERE schedule_id=s.id;
    IF cutoff IS NULL THEN RETURN NEW; END IF;
    IF NEW.due_local_date>=cutoff THEN
        RAISE EXCEPTION 'Preventive schedule has ended for this date' USING ERRCODE='23514';
    END IF;
    IF TG_TABLE_NAME='service_preventive_visit_assignment' THEN
        IF EXISTS (
            SELECT 1 FROM service_maintenance_visit_plan v
            WHERE v.id=NEW.visit_id AND (v.planned_for AT TIME ZONE s.time_zone)::date>=cutoff
        ) THEN
            RAISE EXCEPTION 'Field visit is scheduled after preventive cancellation' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER service_preventive_00_cutoff BEFORE INSERT ON service_preventive_occurrence
    FOR EACH ROW EXECUTE FUNCTION guard_preventive_schedule_cutoff();
CREATE TRIGGER service_preventive_00_cutoff BEFORE INSERT ON service_preventive_visit_assignment
    FOR EACH ROW EXECUTE FUNCTION guard_preventive_schedule_cutoff();
CREATE TRIGGER service_preventive_cancellation_immutable BEFORE UPDATE OR DELETE ON service_preventive_cancellation
    FOR EACH ROW EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER service_preventive_cancellation_event_immutable BEFORE UPDATE OR DELETE ON service_preventive_cancellation_event
    FOR EACH ROW EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER service_preventive_cancellation_no_truncate BEFORE TRUNCATE ON service_preventive_cancellation
    FOR EACH STATEMENT EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER service_preventive_cancellation_event_no_truncate BEFORE TRUNCATE ON service_preventive_cancellation_event
    FOR EACH STATEMENT EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER service_preventive_cancellation_view_immutable BEFORE UPDATE OR DELETE ON service_preventive_cancellation_view
    FOR EACH ROW EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER service_preventive_cancellation_view_no_truncate BEFORE TRUNCATE ON service_preventive_cancellation_view
    FOR EACH STATEMENT EXECUTE FUNCTION protect_service_maintenance_history();
