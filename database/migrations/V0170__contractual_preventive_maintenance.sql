CREATE TABLE service_preventive_schedule (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    site_id uuid NOT NULL,
    contract_id uuid NOT NULL REFERENCES commercial_contract(id),
    agreement_evidence_id uuid NOT NULL REFERENCES evidence(id),
    terms_reference varchar(180) NOT NULL CHECK (length(btrim(terms_reference))>0),
    time_zone varchar(96) NOT NULL,
    first_due date NOT NULL,
    last_due date NOT NULL CHECK (last_due>=first_due),
    due_minute integer NOT NULL CHECK (due_minute BETWEEN 0 AND 1439),
    cadence varchar(10) NOT NULL CHECK (cadence IN ('WEEK','MONTH')),
    cadence_count integer NOT NULL CHECK (cadence_count BETWEEN 1 AND 12),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    review_version bigint NOT NULL CHECK (review_version>0),
    approval_policy_version integer NOT NULL,
    approval_binding_id uuid NOT NULL,
    approval_binding_version bigint NOT NULL,
    FOREIGN KEY(project_id,organization_id) REFERENCES project(id,organization_id),
    FOREIGN KEY(project_id,site_id) REFERENCES project_site(project_id,site_id),
    UNIQUE(id,organization_id,project_id,site_id)
);
CREATE INDEX service_preventive_schedule_scope ON service_preventive_schedule(organization_id,project_id,site_id,first_due);

CREATE TABLE service_preventive_occurrence (
    schedule_id uuid NOT NULL,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    site_id uuid NOT NULL,
    due_local_date date NOT NULL,
    due_at timestamptz NOT NULL,
    activated_by uuid NOT NULL REFERENCES user_identity(id),
    activated_at timestamptz NOT NULL,
    PRIMARY KEY(schedule_id,due_local_date),
    FOREIGN KEY(schedule_id,organization_id,project_id,site_id)
        REFERENCES service_preventive_schedule(id,organization_id,project_id,site_id)
);

CREATE TABLE service_preventive_visit_assignment (
    schedule_id uuid NOT NULL,
    due_local_date date NOT NULL,
    visit_id uuid NOT NULL UNIQUE REFERENCES service_maintenance_visit_plan(id),
    work_order_id uuid NOT NULL UNIQUE REFERENCES work_order(id),
    attached_by uuid NOT NULL REFERENCES user_identity(id),
    attached_at timestamptz NOT NULL,
    reschedule_reason varchar(500),
    PRIMARY KEY(schedule_id,due_local_date),
    FOREIGN KEY(schedule_id,due_local_date) REFERENCES service_preventive_occurrence(schedule_id,due_local_date)
);

CREATE FUNCTION guard_preventive_occurrence() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    p service_preventive_schedule;
    t record;
    month_offset integer;
    nominal date;
BEGIN
    SELECT * INTO STRICT p FROM service_preventive_schedule WHERE id=NEW.schedule_id
        AND organization_id=NEW.organization_id AND project_id=NEW.project_id AND site_id=NEW.site_id;
    PERFORM 1 FROM project WHERE id=p.project_id AND organization_id=p.organization_id FOR UPDATE;
    SELECT * INTO t FROM commercial_support_contract_source c WHERE c.organization_id=p.organization_id
        AND c.project_id=p.project_id AND c.contract_id=p.contract_id AND c.signed_evidence_id=p.agreement_evidence_id;
    IF NOT FOUND OR NOT EXISTS (
        SELECT 1 FROM evidence e JOIN evidence_upload_session u ON u.evidence_id=e.id
        WHERE e.id=p.agreement_evidence_id AND e.organization_id=p.organization_id AND e.storage_state='READY'
            AND u.state='READY' AND e.object_key_ref IS NOT NULL AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
            AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
    ) OR NEW.due_local_date NOT BETWEEN p.first_due AND p.last_due OR
       (t.effective_date IS NOT NULL AND NEW.due_local_date<t.effective_date) OR
       (t.end_date IS NOT NULL AND NEW.due_local_date>t.end_date)
    THEN RAISE EXCEPTION 'Preventive due date has no matching signed terms' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request a JOIN approval_decision d ON d.approval_request_id=a.id
        WHERE a.organization_id=p.organization_id AND a.subject_type='SERVICE_PREVENTIVE_SCHEDULE'
            AND a.subject_id=p.id AND a.subject_version=p.review_version AND a.policy_key='SERVICE_PREVENTIVE_SCHEDULE_REVIEW'
            AND a.policy_version=p.approval_policy_version AND a.requester_user_id=p.prepared_by
            AND a.state='APPROVED' AND d.decision='APPROVE' AND d.subject_version=p.review_version AND d.actor_user_id<>p.prepared_by
    ) THEN RAISE EXCEPTION 'Independent preventive schedule approval required' USING ERRCODE='23514'; END IF;
    IF p.cadence='WEEK' THEN
        nominal:=CASE WHEN (NEW.due_local_date-p.first_due)%(7*p.cadence_count)=0 THEN NEW.due_local_date ELSE NULL END;
    ELSE
        month_offset:=((EXTRACT(YEAR FROM NEW.due_local_date)-EXTRACT(YEAR FROM p.first_due))*12
            + EXTRACT(MONTH FROM NEW.due_local_date)-EXTRACT(MONTH FROM p.first_due))::integer;
        IF month_offset%p.cadence_count=0 THEN
            nominal:=(p.first_due+make_interval(months=>month_offset))::date;
        END IF;
    END IF;
    IF nominal IS DISTINCT FROM NEW.due_local_date THEN
        RAISE EXCEPTION 'Preventive occurrence must follow the approved cadence' USING ERRCODE='23514';
    END IF;
    IF NEW.due_at IS DISTINCT FROM ((NEW.due_local_date::timestamp+make_interval(mins=>p.due_minute)) AT TIME ZONE p.time_zone) THEN
        RAISE EXCEPTION 'Preventive occurrence must follow the approved local time' USING ERRCODE='23514';
    END IF;
    IF EXISTS (
        SELECT 1 FROM service_preventive_occurrence o JOIN service_preventive_schedule s ON s.id=o.schedule_id
        WHERE o.organization_id=NEW.organization_id AND o.project_id=NEW.project_id AND o.site_id=NEW.site_id
            AND s.contract_id=p.contract_id AND s.id<>p.id AND s.terms_reference=p.terms_reference
            AND o.due_local_date=NEW.due_local_date
    ) THEN RAISE EXCEPTION 'Another activated schedule already contains this contractual visit' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER service_preventive_occurrence_guard BEFORE INSERT ON service_preventive_occurrence
    FOR EACH ROW EXECUTE FUNCTION guard_preventive_occurrence();

CREATE FUNCTION guard_preventive_visit_assignment() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    o service_preventive_occurrence;
    v service_maintenance_visit_plan;
BEGIN
    SELECT * INTO STRICT o FROM service_preventive_occurrence WHERE schedule_id=NEW.schedule_id
        AND due_local_date=NEW.due_local_date FOR UPDATE;
    SELECT * INTO STRICT v FROM service_maintenance_visit_plan WHERE id=NEW.visit_id;
    IF (v.organization_id,v.project_id,v.site_id,v.work_order_id,v.created_by_user_id)
        IS DISTINCT FROM (o.organization_id,o.project_id,o.site_id,NEW.work_order_id,NEW.attached_by)
    THEN RAISE EXCEPTION 'Preventive visit must match the actual project, site, work and preparer' USING ERRCODE='23514'; END IF;
    IF (v.planned_for<>o.due_at) IS DISTINCT FROM (length(btrim(COALESCE(NEW.reschedule_reason,'')))>0) THEN
        RAISE EXCEPTION 'A changed field date requires its reason without changing the contractual deadline' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER service_preventive_assignment_guard BEFORE INSERT ON service_preventive_visit_assignment
    FOR EACH ROW EXECUTE FUNCTION guard_preventive_visit_assignment();
CREATE TRIGGER service_preventive_schedule_immutable BEFORE UPDATE OR DELETE ON service_preventive_schedule
    FOR EACH ROW EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER service_preventive_occurrence_immutable BEFORE UPDATE OR DELETE ON service_preventive_occurrence
    FOR EACH ROW EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER service_preventive_assignment_immutable BEFORE UPDATE OR DELETE ON service_preventive_visit_assignment
    FOR EACH ROW EXECUTE FUNCTION protect_service_maintenance_history();
