CREATE TABLE asset_retirement_request (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    asset_id uuid NOT NULL,
    asset_version bigint NOT NULL CHECK (asset_version>0),
    storage_location_id uuid NOT NULL,
    custody_movement_id uuid NOT NULL,
    observed_condition varchar(16) NOT NULL CHECK (observed_condition IN ('GOOD','FAIR','DAMAGED','UNFIT')),
    proposed_disposition varchar(18) NOT NULL CHECK (proposed_disposition IN ('SCRAP','SALE','TRANSFER_OUT','WRITE_OFF')),
    assessment text NOT NULL CHECK (length(btrim(assessment)) BETWEEN 1 AND 4000),
    created_by uuid NOT NULL REFERENCES user_identity(id),
    created_at timestamptz NOT NULL,
    review_version bigint NOT NULL CHECK (review_version>0),
    policy_version integer NOT NULL,
    reviewer_binding_id uuid NOT NULL,
    reviewer_binding_version bigint NOT NULL,
    UNIQUE(id,organization_id,asset_id),
    FOREIGN KEY(asset_id,organization_id) REFERENCES asset(id,organization_id),
    FOREIGN KEY(storage_location_id,organization_id) REFERENCES storage_location(id,organization_id),
    FOREIGN KEY(asset_id,custody_movement_id) REFERENCES asset_movement(asset_id,id)
);
CREATE INDEX asset_retirement_history ON asset_retirement_request(organization_id,asset_id,created_at DESC);

CREATE TABLE asset_retirement_outcome (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    asset_id uuid NOT NULL,
    result varchar(12) NOT NULL CHECK (result IN ('CANCELLED','RETIRED')),
    reference varchar(180) NOT NULL CHECK (length(btrim(reference))>0),
    notes varchar(2000) NOT NULL CHECK (length(btrim(notes))>0),
    finance_sale_journal_id uuid,
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL,
    FOREIGN KEY(request_id,organization_id,asset_id) REFERENCES asset_retirement_request(id,organization_id,asset_id),
    FOREIGN KEY(organization_id,finance_sale_journal_id) REFERENCES finance_ar_posted_journal(organization_id,id),
    UNIQUE(organization_id,finance_sale_journal_id),
    CHECK (result<>'CANCELLED' OR finance_sale_journal_id IS NULL)
);

CREATE FUNCTION asset_retirement_lock_request() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    a asset;
    c asset_custody_projection;
BEGIN
    SELECT * INTO STRICT a FROM asset WHERE id=NEW.asset_id AND organization_id=NEW.organization_id FOR NO KEY UPDATE;
    SELECT * INTO c FROM asset_custody_projection WHERE asset_id=a.id;
    IF NOT FOUND OR a.lifecycle_state<>'ACTIVE' OR a.version<>NEW.asset_version
        OR c.current_storage_location_id IS DISTINCT FROM NEW.storage_location_id
        OR c.source_movement_id IS DISTINCT FROM NEW.custody_movement_id
        OR c.current_custodian_target_id IS NOT NULL OR c.current_work_order_id IS NOT NULL
        OR EXISTS (SELECT 1 FROM asset_reservation r WHERE r.asset_id=a.id AND r.state='ACTIVE')
        OR NOT EXISTS (SELECT 1 FROM storage_location s WHERE s.id=NEW.storage_location_id AND s.organization_id=a.organization_id
            AND s.warehouse_id=a.warehouse_id AND s.lifecycle_state='ACTIVE'
            AND (s.active_from IS NULL OR s.active_from<=NEW.created_at)
            AND (s.active_until IS NULL OR s.active_until>NEW.created_at))
    THEN RAISE EXCEPTION 'Retirement requires the released asset in verified warehouse custody' USING ERRCODE='23514'; END IF;
    UPDATE asset SET lifecycle_state='RETIREMENT_REQUESTED',version=version+1 WHERE id=a.id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER asset_retirement_request_guard BEFORE INSERT ON asset_retirement_request
    FOR EACH ROW EXECUTE FUNCTION asset_retirement_lock_request();

CREATE FUNCTION asset_retirement_record_outcome() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    r asset_retirement_request;
    a asset;
    c asset_custody_projection;
BEGIN
    SELECT * INTO STRICT r FROM asset_retirement_request WHERE id=NEW.request_id
       AND organization_id=NEW.organization_id AND asset_id=NEW.asset_id;
    SELECT * INTO STRICT a FROM asset WHERE id=r.asset_id AND organization_id=r.organization_id FOR NO KEY UPDATE;
    SELECT * INTO STRICT c FROM asset_custody_projection WHERE asset_id=a.id;
    IF a.lifecycle_state<>'RETIREMENT_REQUESTED' OR a.version<>r.asset_version+1
       OR c.current_storage_location_id IS DISTINCT FROM r.storage_location_id
       OR c.source_movement_id IS DISTINCT FROM r.custody_movement_id
    THEN RAISE EXCEPTION 'Asset retirement custody or version changed' USING ERRCODE='23514'; END IF;
    IF NEW.result='CANCELLED' THEN
        UPDATE asset SET lifecycle_state='ACTIVE',version=version+1 WHERE id=a.id;
        RETURN NEW;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_request p JOIN approval_decision d ON d.approval_request_id=p.id
        WHERE p.organization_id=r.organization_id AND p.subject_type='ASSET_RETIREMENT_REQUEST'
            AND p.subject_id=r.id AND p.subject_version=r.review_version AND p.policy_key='ASSET_RETIREMENT_REVIEW'
            AND p.policy_version=r.policy_version AND p.requester_user_id=r.created_by AND p.state='APPROVED'
            AND d.decision='APPROVE' AND d.subject_version=r.review_version AND d.actor_user_id<>r.created_by
    ) THEN RAISE EXCEPTION 'Independent asset disposal approval required' USING ERRCODE='23514'; END IF;
    IF (r.proposed_disposition='SALE') IS DISTINCT FROM (NEW.finance_sale_journal_id IS NOT NULL)
    THEN RAISE EXCEPTION 'A sale needs a current posted customer sale reference' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER asset_retirement_outcome_guard BEFORE INSERT ON asset_retirement_outcome
    FOR EACH ROW EXECUTE FUNCTION asset_retirement_record_outcome();

ALTER TABLE asset_movement ADD COLUMN retirement_outcome_id uuid UNIQUE REFERENCES asset_retirement_outcome(id);
ALTER TABLE asset_movement ADD CHECK ((movement_type='RETIREMENT_DISPOSAL')=(retirement_outcome_id IS NOT NULL));

CREATE FUNCTION create_asset_disposal_movement() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    r asset_retirement_request;
BEGIN
    IF NEW.result='CANCELLED' THEN RETURN NEW; END IF;
    SELECT * INTO STRICT r FROM asset_retirement_request WHERE id=NEW.request_id;
    INSERT INTO asset_movement(id,asset_id,organization_id,movement_type,from_storage_location_id,
        occurred_at,recorded_at,recorded_by,source_operation_id,condition_at_transfer,reason_code,notes,
        prior_custody_movement_id,correlation_id,retirement_outcome_id)
    VALUES(NEW.id,NEW.asset_id,NEW.organization_id,'RETIREMENT_DISPOSAL',r.storage_location_id,
        NEW.recorded_at,NEW.recorded_at,NEW.recorded_by,NEW.id,r.observed_condition,r.proposed_disposition,NEW.notes,
        r.custody_movement_id,NEW.correlation_id,NEW.id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER asset_create_disposal_movement AFTER INSERT ON asset_retirement_outcome
    FOR EACH ROW EXECUTE FUNCTION create_asset_disposal_movement();

CREATE TRIGGER asset_retirement_request_immutable BEFORE UPDATE OR DELETE ON asset_retirement_request
    FOR EACH ROW EXECUTE FUNCTION reject_asset_movement_mutation();
CREATE TRIGGER asset_retirement_outcome_immutable BEFORE UPDATE OR DELETE ON asset_retirement_outcome
    FOR EACH ROW EXECUTE FUNCTION reject_asset_movement_mutation();

CREATE OR REPLACE FUNCTION validate_asset_custody_movement() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    passport asset%ROWTYPE;
    prior asset_custody_projection%ROWTYPE;
    destination storage_location%ROWTYPE;
BEGIN
    IF NEW.movement_type='RETIREMENT_DISPOSAL' THEN
        SELECT * INTO STRICT passport FROM asset WHERE id=NEW.asset_id FOR NO KEY UPDATE;
        SELECT * INTO STRICT prior FROM asset_custody_projection WHERE asset_id=NEW.asset_id;
        IF passport.lifecycle_state<>'RETIREMENT_REQUESTED' OR NEW.organization_id<>passport.organization_id
            OR NOT EXISTS (
                SELECT 1 FROM asset_retirement_outcome o JOIN asset_retirement_request r ON r.id=o.request_id
                WHERE o.id=NEW.retirement_outcome_id AND o.asset_id=NEW.asset_id AND o.organization_id=NEW.organization_id
                    AND o.result='RETIRED' AND r.asset_version+1=passport.version
                    AND (r.storage_location_id,r.custody_movement_id,r.observed_condition,r.proposed_disposition)
                        IS NOT DISTINCT FROM (NEW.from_storage_location_id,NEW.prior_custody_movement_id,NEW.condition_at_transfer,NEW.reason_code)
                    AND (o.recorded_at,o.recorded_by,o.notes,o.correlation_id)
                        IS NOT DISTINCT FROM (NEW.recorded_at,NEW.recorded_by,NEW.notes,NEW.correlation_id)
            ) OR prior.current_storage_location_id IS DISTINCT FROM NEW.from_storage_location_id
            OR prior.source_movement_id IS DISTINCT FROM NEW.prior_custody_movement_id OR NEW.occurred_at<>NEW.recorded_at
            OR num_nonnulls(NEW.from_custodian_target_id,NEW.from_custodian_target_type,NEW.to_storage_location_id,
                NEW.to_custodian_target_id,NEW.to_custodian_target_type,NEW.project_id,NEW.site_id,NEW.work_order_id,
                NEW.expected_return_at,NEW.correction_of_movement_id,NEW.source_import_row_id,NEW.fulfilled_reservation_id)>0
        THEN RAISE EXCEPTION 'Exact approved asset disposition required for custody release' USING ERRCODE='23514'; END IF;
        NEW.ledger_version:=passport.version+1;
        RETURN NEW;
    END IF;
    IF NEW.movement_type IN ('CHECKOUT','RETURN','TRANSFER') THEN
        RETURN validate_physical_asset_movement(NEW);
    END IF;
    IF NEW.fulfilled_reservation_id IS NOT NULL OR NEW.prior_custody_movement_id IS NOT NULL THEN
        RAISE EXCEPTION 'Unexpected physical custody reference' USING ERRCODE = '23514';
    END IF;
    SELECT * INTO STRICT passport FROM asset WHERE id = NEW.asset_id FOR NO KEY UPDATE;
    SELECT * INTO prior FROM asset_custody_projection WHERE asset_id = NEW.asset_id;
    IF passport.lifecycle_state <> 'ACTIVE' OR passport.organization_id <> NEW.organization_id
        OR NEW.movement_type NOT IN ('REGISTER_INITIAL_LOCATION', 'INITIALIZE_OPENING_CUSTODY', 'CONTROLLED_CORRECTION')
        OR NEW.occurred_at > NEW.recorded_at
        OR num_nonnulls(NEW.to_storage_location_id, NEW.to_custodian_target_id) <> 1
        OR ((NEW.to_custodian_target_id IS NULL) <> (NEW.to_custodian_target_type IS NULL))
        OR NEW.condition_at_transfer IS NULL OR NEW.expected_return_at IS NOT NULL THEN
        RAISE EXCEPTION 'Invalid Asset custody movement' USING ERRCODE = '23514';
    END IF;
    IF NEW.movement_type = 'CONTROLLED_CORRECTION' THEN
        IF prior.asset_id IS NULL OR NEW.correction_of_movement_id IS DISTINCT FROM prior.source_movement_id
            OR NEW.from_storage_location_id IS DISTINCT FROM prior.current_storage_location_id
            OR NEW.from_custodian_target_type IS DISTINCT FROM prior.current_custodian_target_type
            OR NEW.from_custodian_target_id IS DISTINCT FROM prior.current_custodian_target_id
            OR nullif(btrim(NEW.notes), '') IS NULL OR NEW.source_import_row_id IS NOT NULL THEN
            RAISE EXCEPTION 'Correction must reference the current movement and record a reason' USING ERRCODE = '23514';
        END IF;
    ELSIF prior.asset_id IS NOT NULL OR NEW.correction_of_movement_id IS NOT NULL
        OR num_nonnulls(NEW.from_storage_location_id, NEW.from_custodian_target_id, NEW.from_custodian_target_type) <> 0 THEN
        RAISE EXCEPTION 'Initial custody has already been established' USING ERRCODE = '23514';
    END IF;
    IF NEW.movement_type = 'REGISTER_INITIAL_LOCATION' AND NEW.to_storage_location_id IS NULL THEN
        RAISE EXCEPTION 'Registration requires a storage location' USING ERRCODE = '23514';
    END IF;
    IF NEW.to_storage_location_id IS NOT NULL THEN
        SELECT * INTO destination FROM storage_location WHERE id = NEW.to_storage_location_id FOR SHARE;
        IF destination.id IS NULL OR destination.organization_id <> passport.organization_id
            OR destination.lifecycle_state <> 'ACTIVE'
            OR destination.active_from > NEW.recorded_at OR destination.active_until <= NEW.recorded_at
            OR NEW.project_id IS DISTINCT FROM destination.project_id OR NEW.site_id IS DISTINCT FROM destination.site_id
            OR NEW.work_order_id IS NOT NULL THEN
            RAISE EXCEPTION 'Asset destination is unavailable' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.to_custodian_target_type <> 'EMPLOYEE' OR NOT EXISTS (
        SELECT 1 FROM employee WHERE id = NEW.to_custodian_target_id
            AND organization_id = passport.organization_id AND state = 'ACTIVE'
    ) OR (NEW.work_order_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM work_order WHERE id = NEW.work_order_id AND organization_id = passport.organization_id
            AND project_id = NEW.project_id AND site_id = NEW.site_id AND lifecycle_state NOT IN ('CLOSED', 'CANCELLED')
    )) OR (NEW.work_order_id IS NULL AND num_nonnulls(NEW.project_id, NEW.site_id) <> 0) THEN
        RAISE EXCEPTION 'Employee custody context is unavailable' USING ERRCODE = '23514';
    END IF;
    IF NEW.movement_type <> 'CONTROLLED_CORRECTION' AND passport.source_import_row_id IS NOT NULL THEN
        IF NOT EXISTS (
            SELECT 1 FROM asset_import_verification v
            JOIN inventory_import_row r ON r.id = v.source_row_id
            JOIN inventory_import_batch b ON b.id = r.batch_id
            WHERE v.source_row_id = passport.source_import_row_id AND v.source_row_id = NEW.source_import_row_id
              AND v.approver_id = NEW.recorded_by AND v.cutover_at = NEW.occurred_at
              AND v.opening_location_id IS NOT DISTINCT FROM NEW.to_storage_location_id
              AND v.opening_employee_id IS NOT DISTINCT FROM NEW.to_custodian_target_id
              AND r.review_state = 'APPROVED' AND r.approved_target_type = 'ASSET' AND r.approved_target_id = passport.id
              AND r.version = v.source_row_version + 1 AND b.source_sha256 = v.source_sha256 AND b.state <> 'CANCELLED'
              AND NEW.work_order_id IS NULL AND NEW.movement_type = 'INITIALIZE_OPENING_CUSTODY'
        ) THEN
            RAISE EXCEPTION 'Opening custody needs verified source evidence' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.source_import_row_id IS NOT NULL THEN
        RAISE EXCEPTION 'Unexpected source provenance' USING ERRCODE = '23514';
    END IF;
    NEW.ledger_version := passport.version + 1;
    RETURN NEW;
END;
$$;
CREATE OR REPLACE FUNCTION project_asset_custody_movement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE asset SET version = NEW.ledger_version, condition_state = NEW.condition_at_transfer,
        lifecycle_state = CASE WHEN NEW.movement_type='RETIREMENT_DISPOSAL' THEN 'RETIRED' ELSE lifecycle_state END,
        retired_at = CASE WHEN NEW.movement_type='RETIREMENT_DISPOSAL' THEN NEW.recorded_at ELSE retired_at END
    WHERE id = NEW.asset_id;
    INSERT INTO asset_custody_projection (asset_id, current_storage_location_id, current_custodian_target_type,
        current_custodian_target_id, current_project_id, current_site_id, current_work_order_id,
        custody_started_at, expected_return_at, source_movement_id, asset_version, updated_at)
    VALUES (NEW.asset_id, NEW.to_storage_location_id, NEW.to_custodian_target_type, NEW.to_custodian_target_id,
        NEW.project_id, NEW.site_id, NEW.work_order_id, NEW.occurred_at, NEW.expected_return_at, NEW.id, NEW.ledger_version, NEW.recorded_at)
    ON CONFLICT (asset_id) DO UPDATE SET
        current_storage_location_id = EXCLUDED.current_storage_location_id,
        current_custodian_target_type = EXCLUDED.current_custodian_target_type,
        current_custodian_target_id = EXCLUDED.current_custodian_target_id,
        current_project_id = EXCLUDED.current_project_id, current_site_id = EXCLUDED.current_site_id,
        current_work_order_id = EXCLUDED.current_work_order_id, custody_started_at = EXCLUDED.custody_started_at,
        expected_return_at = EXCLUDED.expected_return_at, source_movement_id = EXCLUDED.source_movement_id,
        asset_version = EXCLUDED.asset_version, updated_at = EXCLUDED.updated_at;
    IF NEW.movement_type = 'CHECKOUT' THEN
        UPDATE asset_reservation SET state = 'FULFILLED', version = version + 1,
            ended_at = NEW.recorded_at, ended_by = NEW.recorded_by, end_reason = 'Physical asset checkout'
        WHERE id = NEW.fulfilled_reservation_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Checkout reservation is unavailable' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

