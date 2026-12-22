CREATE TABLE service_contract_sla_policy (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    contract_id uuid NOT NULL REFERENCES commercial_contract(id),
    agreement_evidence_id uuid NOT NULL REFERENCES evidence(id),
    terms_reference varchar(180) NOT NULL CHECK (length(btrim(terms_reference)) > 0),
    effective_from date NOT NULL,
    time_zone varchar(96) NOT NULL,
    weekday_mask integer NOT NULL CHECK (weekday_mask BETWEEN 1 AND 127),
    opening_minute integer NOT NULL CHECK (opening_minute BETWEEN 0 AND 1439),
    closing_minute integer NOT NULL CHECK (closing_minute BETWEEN 1 AND 1440 AND closing_minute > opening_minute),
    calendar_exclusions date[] NOT NULL DEFAULT '{}',
    response_minutes integer NOT NULL CHECK (response_minutes BETWEEN 1 AND 259200),
    resolution_minutes integer NOT NULL CHECK (resolution_minutes BETWEEN response_minutes AND 259200),
    pause_reasons varchar(48)[] NOT NULL DEFAULT '{}',
    escalation_owner uuid NOT NULL REFERENCES user_identity(id),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    review_version bigint NOT NULL CHECK (review_version > 0),
    policy_version integer NOT NULL CHECK(policy_version > 0),
    reviewer_binding_id uuid NOT NULL,
    reviewer_binding_version bigint NOT NULL,
    FOREIGN KEY (project_id,organization_id) REFERENCES project(id,organization_id),
    UNIQUE (id,organization_id,project_id),
    CHECK (cardinality(calendar_exclusions) <= 366),
    CHECK (pause_reasons <@ ARRAY['CLIENT_ACCESS','AWAITING_CLIENT_DECISION','EXTERNAL_DEPENDENCY']::varchar[])
);
CREATE INDEX service_sla_policy_scope_idx ON service_contract_sla_policy(organization_id,project_id,contract_id,effective_from DESC);

CREATE TABLE service_contract_sla_event (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    ticket_id uuid NOT NULL REFERENCES service_support_ticket(id),
    policy_id uuid NOT NULL,
    event_number integer NOT NULL CHECK (event_number > 0),
    event_type varchar(36) NOT NULL CHECK (event_type IN (
        'RESPONSE_CONFIRMED','RESOLUTION_CONFIRMED','SERVICE_REOPENED','PAUSE_AUTHORIZED','PAUSE_ENDED',
        'RESPONSE_ESCALATED','RESOLUTION_ESCALATED','ESCALATION_ACKNOWLEDGED')),
    reason varchar(500) NOT NULL CHECK (length(btrim(reason))>0),
    evidence_id uuid REFERENCES evidence(id),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    occurred_at timestamptz NOT NULL CHECK (occurred_at <= recorded_at),
    UNIQUE (ticket_id,event_number),
    FOREIGN KEY (policy_id,organization_id,project_id) REFERENCES service_contract_sla_policy(id,organization_id,project_id),
    CHECK ((event_type IN ('RESPONSE_CONFIRMED','RESOLUTION_CONFIRMED')) = (evidence_id IS NOT NULL))
);
CREATE INDEX service_sla_event_owner_idx ON service_contract_sla_event(organization_id,policy_id,event_type);
CREATE UNIQUE INDEX service_sla_unique_response ON service_contract_sla_event(ticket_id) WHERE event_type='RESPONSE_CONFIRMED';

CREATE FUNCTION guard_service_sla_event() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    p service_contract_sla_policy;
    latest service_contract_sla_event;
BEGIN
    PERFORM 1 FROM service_support_ticket t
    WHERE t.id=NEW.ticket_id AND t.organization_id=NEW.organization_id AND t.project_id=NEW.project_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Wrong SLA ticket scope' USING ERRCODE='23514'; END IF;

    SELECT * INTO p FROM service_contract_sla_policy WHERE id=NEW.policy_id AND organization_id=NEW.organization_id
        AND project_id=NEW.project_id;
    IF NOT FOUND OR NOT EXISTS (
        SELECT 1 FROM approval_request a WHERE a.organization_id=p.organization_id AND a.subject_type='SERVICE_CONTRACT_SLA'
            AND a.subject_id=p.id AND a.subject_version=p.review_version AND a.policy_key='SERVICE_CONTRACT_SLA_REVIEW'
            AND a.state='APPROVED' AND a.policy_version=p.policy_version AND a.requester_user_id=p.prepared_by
            AND EXISTS (SELECT 1 FROM approval_decision d WHERE d.approval_request_id=a.id AND d.decision='APPROVE'
                AND d.subject_version=p.review_version AND d.actor_user_id<>p.prepared_by)
    ) THEN RAISE EXCEPTION 'Approved SLA terms required' USING ERRCODE='23514'; END IF;

    SELECT * INTO latest FROM service_contract_sla_event WHERE ticket_id=NEW.ticket_id ORDER BY event_number DESC LIMIT 1;
    IF NEW.event_number<>COALESCE(latest.event_number,0)+1 OR
       (latest.id IS NOT NULL AND (NEW.policy_id<>latest.policy_id OR NEW.recorded_at<latest.recorded_at))
    THEN RAISE EXCEPTION 'SLA event version or policy is stale' USING ERRCODE='23514'; END IF;

    IF NEW.event_type='PAUSE_AUTHORIZED' AND (NEW.recorded_by<>p.escalation_owner OR NOT (NEW.reason=ANY(p.pause_reasons))) THEN
        RAISE EXCEPTION 'The SLA owner must authorize a contractually permitted pause' USING ERRCODE='23514';
    END IF;
    IF NEW.event_type='ESCALATION_ACKNOWLEDGED' AND NEW.recorded_by<>p.escalation_owner THEN
        RAISE EXCEPTION 'The accountable SLA owner must acknowledge escalation' USING ERRCODE='23514';
    END IF;
    IF NEW.event_type='RESOLUTION_CONFIRMED' AND EXISTS (
        SELECT 1 FROM service_contract_sla_event e WHERE e.ticket_id=NEW.ticket_id
            AND e.event_type IN ('RESPONSE_CONFIRMED','SERVICE_REOPENED') AND e.occurred_at>NEW.occurred_at
    ) THEN RAISE EXCEPTION 'Resolution evidence predates the response or reopening' USING ERRCODE='23514'; END IF;
    IF NEW.evidence_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM evidence e JOIN service_delivery_document_slot s ON s.id=e.target_id
        JOIN evidence_upload_session u ON u.evidence_id=e.id
        WHERE e.id=NEW.evidence_id AND e.organization_id=NEW.organization_id AND s.organization_id=NEW.organization_id
            AND s.project_id=NEW.project_id AND s.purpose='CLIENT_RESPONSE' AND e.target_type='SERVICE_DELIVERY_DOCUMENT'
            AND e.evidence_type_code='SERVICE_DELIVERY_CLIENT_RESPONSE' AND e.client_visibility_mode='INTERNAL_ONLY'
            AND e.storage_state='READY' AND u.state='READY' AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
            AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes AND e.object_key_ref IS NOT NULL
    ) THEN RAISE EXCEPTION 'A verified client response artifact for this project is required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER service_sla_event_guard BEFORE INSERT ON service_contract_sla_event FOR EACH ROW EXECUTE FUNCTION guard_service_sla_event();
CREATE TRIGGER service_sla_policy_immutable BEFORE UPDATE OR DELETE ON service_contract_sla_policy
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER service_sla_event_immutable BEFORE UPDATE OR DELETE ON service_contract_sla_event
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
