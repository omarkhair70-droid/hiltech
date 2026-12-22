-- Exercise V0193 trigger functions against transaction-local rows of the same types.
BEGIN;

CREATE TEMP TABLE project (LIKE public.project);
CREATE TEMP TABLE evidence (LIKE public.evidence);
CREATE TEMP TABLE evidence_upload_session (LIKE public.evidence_upload_session);
CREATE TEMP TABLE service_delivery_document_slot (LIKE public.service_delivery_document_slot);
CREATE TEMP TABLE service_preventive_schedule (LIKE public.service_preventive_schedule);
CREATE TEMP TABLE service_preventive_occurrence (LIKE public.service_preventive_occurrence);
CREATE TEMP TABLE service_preventive_visit_assignment (LIKE public.service_preventive_visit_assignment);
CREATE TEMP TABLE service_maintenance_visit_plan (LIKE public.service_maintenance_visit_plan);
CREATE TEMP TABLE service_preventive_cancellation (LIKE public.service_preventive_cancellation);
CREATE TEMP TABLE service_preventive_cancellation_event (LIKE public.service_preventive_cancellation_event);
CREATE TEMP TABLE service_preventive_cancellation_view (LIKE public.service_preventive_cancellation_view);
CREATE TEMP TABLE approval_request (LIKE public.approval_request);
CREATE TEMP TABLE approval_decision (LIKE public.approval_decision);

-- Retain the migrated column types while isolating the fixture from earlier domain triggers.
DO $$
DECLARE relation regclass;
        required_column name;
BEGIN
    FOREACH relation IN ARRAY ARRAY[
        'project'::regclass,'evidence'::regclass,'evidence_upload_session'::regclass,
        'service_delivery_document_slot'::regclass,'service_preventive_schedule'::regclass,
        'service_preventive_occurrence'::regclass,'service_preventive_visit_assignment'::regclass,
        'service_maintenance_visit_plan'::regclass,'service_preventive_cancellation'::regclass,
        'approval_request'::regclass,'approval_decision'::regclass]
    LOOP
        FOR required_column IN SELECT attname FROM pg_attribute
            WHERE attrelid=relation AND attnotnull AND attnum>0
        LOOP
            EXECUTE format('ALTER TABLE %s ALTER COLUMN %I DROP NOT NULL',relation,required_column);
        END LOOP;
    END LOOP;
END;
$$;

CREATE TEMP VIEW service_preventive_schedule_cutoff AS
SELECT e.schedule_id,c.effective_date,c.id AS cancellation_id
FROM service_preventive_cancellation_event e
JOIN service_preventive_cancellation c ON c.id=e.cancellation_id AND c.schedule_id=e.schedule_id;
CREATE TRIGGER cancellation_guard BEFORE INSERT ON service_preventive_cancellation_event
    FOR EACH ROW EXECUTE FUNCTION public.guard_preventive_cancellation_event();
CREATE TRIGGER cutoff_guard BEFORE INSERT ON service_preventive_occurrence
    FOR EACH ROW EXECUTE FUNCTION public.guard_preventive_schedule_cutoff();
CREATE TRIGGER cutoff_guard BEFORE INSERT ON service_preventive_visit_assignment
    FOR EACH ROW EXECUTE FUNCTION public.guard_preventive_schedule_cutoff();
CREATE TRIGGER immutable BEFORE UPDATE OR DELETE ON service_preventive_cancellation_event
    FOR EACH ROW EXECUTE FUNCTION public.protect_service_maintenance_history();

DO $$
DECLARE
    org uuid := gen_random_uuid();
    other_org uuid := gen_random_uuid();
    project_key uuid := gen_random_uuid();
    schedule_key uuid := gen_random_uuid();
    change_key uuid := gen_random_uuid();
    requester uuid := gen_random_uuid();
    reviewer uuid := gen_random_uuid();
    approval uuid := gen_random_uuid();
    proof uuid := gen_random_uuid();
    slot uuid := gen_random_uuid();
    visit uuid := gen_random_uuid();
    prepared timestamptz := '2026-12-03 09:00:00Z';
    stop_on date := '2026-12-15';
    hash text := repeat('a',64);
BEGIN
    INSERT INTO project(id,organization_id) VALUES (project_key,org);
    INSERT INTO service_preventive_schedule(id,organization_id,project_id,first_due,last_due,time_zone)
    VALUES (schedule_key,org,project_key,'2026-12-01','2026-12-29','Africa/Cairo');
    INSERT INTO service_preventive_occurrence(schedule_id,due_local_date)
    VALUES (schedule_key,'2026-12-01'),(schedule_key,stop_on);
    INSERT INTO service_delivery_document_slot(id,organization_id,project_id,purpose)
    VALUES (slot,org,project_key,'CLIENT_RESPONSE');
    INSERT INTO evidence(id,organization_id,target_type,target_id,sha256,storage_state,classification_code,client_visibility_mode,
        size_bytes,object_key_ref,finalized_at)
    VALUES (proof,org,'SERVICE_DELIVERY_DOCUMENT',slot,hash,'READY','HIGHLY_RESTRICTED','INTERNAL_ONLY',500,'fixture',prepared);
    INSERT INTO evidence_upload_session(evidence_id,state,expected_sha256,expected_size_bytes,finalized_at)
    VALUES (proof,'READY',hash,500,prepared);
    INSERT INTO service_preventive_cancellation(id,schedule_id,effective_date,evidence_id,evidence_sha256,prepared_by,prepared_at,
        review_version,policy_version)
    VALUES (change_key,schedule_key,stop_on,proof,hash,requester,prepared,4,2);
    INSERT INTO approval_request(id,organization_id,subject_type,subject_id,subject_version,policy_key,policy_version,
        requester_user_id,state)
    VALUES (approval,org,'SERVICE_PREVENTIVE_CANCELLATION',change_key,4,'SERVICE_PREVENTIVE_SCHEDULE_REVIEW',2,requester,'APPROVED');
    INSERT INTO approval_decision(approval_request_id,actor_user_id,decision,subject_version,decided_at)
    VALUES (approval,requester,'APPROVE',4,prepared+interval '2 hours');

    BEGIN
        INSERT INTO service_preventive_cancellation_event VALUES (schedule_key,change_key,approval,requester,prepared+interval '1 day');
        RAISE EXCEPTION 'Self-approval accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE approval_decision SET actor_user_id=reviewer;
    BEGIN
        INSERT INTO service_preventive_cancellation_event VALUES (schedule_key,change_key,approval,requester,prepared+interval '1 day');
        RAISE EXCEPTION 'Approval without a protected page accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    INSERT INTO service_preventive_cancellation_view VALUES (approval,change_key,reviewer,prepared+interval '1 hour');

    UPDATE service_delivery_document_slot SET organization_id=other_org;
    BEGIN
        INSERT INTO service_preventive_cancellation_event VALUES (schedule_key,change_key,approval,requester,prepared+interval '1 day');
        RAISE EXCEPTION 'Cross-organization evidence accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE service_delivery_document_slot SET organization_id=org;
    INSERT INTO evidence(id,supersedes_evidence_id,storage_state) VALUES (gen_random_uuid(),proof,'READY');
    BEGIN
        INSERT INTO service_preventive_cancellation_event VALUES (schedule_key,change_key,approval,requester,prepared+interval '1 day');
        RAISE EXCEPTION 'Superseded evidence accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    DELETE FROM evidence WHERE supersedes_evidence_id=proof;
    INSERT INTO service_preventive_cancellation_event VALUES (schedule_key,change_key,approval,requester,prepared+interval '1 day');
    IF (SELECT count(*) FROM service_preventive_occurrence WHERE schedule_id=schedule_key)<>2 THEN
        RAISE EXCEPTION 'Historical occurrences were changed';
    END IF;
    BEGIN
        UPDATE service_preventive_cancellation_event SET recorded_by=reviewer;
        RAISE EXCEPTION 'A recorded cancellation was editable';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    INSERT INTO service_preventive_occurrence(schedule_id,due_local_date) VALUES (schedule_key,stop_on-7);
    BEGIN
        INSERT INTO service_preventive_occurrence(schedule_id,due_local_date) VALUES (schedule_key,stop_on+7);
        RAISE EXCEPTION 'New occurrence past cutoff accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;

    -- 22:01 UTC on the preceding day is 00:01 on the contractual cancellation date in Cairo.
    INSERT INTO service_maintenance_visit_plan(id,planned_for) VALUES (visit,'2026-12-14 22:01:00Z');
    BEGIN
        INSERT INTO service_preventive_visit_assignment(schedule_id,due_local_date,visit_id) VALUES (schedule_key,stop_on-7,visit);
        RAISE EXCEPTION 'Field visit crossing the contractual date boundary accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    UPDATE service_maintenance_visit_plan SET planned_for='2026-12-14 21:59:00Z' WHERE id=visit;
    INSERT INTO service_preventive_visit_assignment(schedule_id,due_local_date,visit_id) VALUES (schedule_key,stop_on-7,visit);
END;
$$;
ROLLBACK;
