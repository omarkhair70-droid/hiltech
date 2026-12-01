CREATE TABLE project_awarded_quantity_measurement (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    quote_line_id uuid NOT NULL REFERENCES commercial_quote_line(id) ON DELETE RESTRICT,
    work_order_id uuid NOT NULL REFERENCES work_order(id) ON DELETE RESTRICT,
    work_version bigint NOT NULL CHECK (work_version > 0),
    quantity_delta numeric(20,4) NOT NULL,
    correction_of uuid UNIQUE REFERENCES project_awarded_quantity_measurement(id) ON DELETE RESTRICT,
    reason varchar(500) NOT NULL CHECK (length(btrim(reason)) > 0),
    recorded_by uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
    recorded_at timestamptz NOT NULL,
    FOREIGN KEY (project_id,organization_id) REFERENCES project(id,organization_id) ON DELETE RESTRICT,
    CHECK ((correction_of IS NULL AND quantity_delta > 0) OR (correction_of IS NOT NULL AND quantity_delta < 0))
);
CREATE INDEX idx_project_awarded_measurement_line
    ON project_awarded_quantity_measurement(organization_id,project_id,quote_line_id);

CREATE FUNCTION validate_project_awarded_quantity_measurement() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    awarded numeric;
    previous numeric;
BEGIN
    PERFORM 1 FROM project WHERE id=NEW.project_id AND organization_id=NEW.organization_id FOR UPDATE;
    SELECT l.quantity INTO awarded
    FROM commercial_finance_award_source a JOIN commercial_quote_line l ON l.quote_version_id=a.quote_version_id
    WHERE a.organization_id=NEW.organization_id AND a.project_id=NEW.project_id AND l.id=NEW.quote_line_id;
    PERFORM 1 FROM work_order w WHERE w.id=NEW.work_order_id AND w.project_id=NEW.project_id
        AND w.organization_id=NEW.organization_id AND w.version=NEW.work_version
        AND w.lifecycle_state IN ('ACCEPTED','CLOSED') FOR SHARE;
    IF awarded IS NULL OR NOT FOUND THEN
        RAISE EXCEPTION 'Accepted work and the released quotation line must belong to the same project' USING ERRCODE='23514';
    END IF;
    IF NEW.correction_of IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM project_awarded_quantity_measurement m
        WHERE m.id=NEW.correction_of AND m.organization_id=NEW.organization_id AND m.project_id=NEW.project_id
            AND m.quote_line_id=NEW.quote_line_id AND m.work_order_id=NEW.work_order_id
            AND m.correction_of IS NULL AND m.quantity_delta=-NEW.quantity_delta
    ) THEN
        RAISE EXCEPTION 'A correction must reverse one original measurement in full' USING ERRCODE='23514';
    END IF;
    IF NEW.correction_of IS NULL AND EXISTS (
        SELECT 1 FROM project_awarded_quantity_measurement original
        WHERE original.organization_id=NEW.organization_id AND original.project_id=NEW.project_id
            AND original.quote_line_id=NEW.quote_line_id AND original.work_order_id=NEW.work_order_id
            AND original.correction_of IS NULL
            AND NOT EXISTS (SELECT 1 FROM project_awarded_quantity_measurement reversal WHERE reversal.correction_of=original.id)
    ) THEN
        RAISE EXCEPTION 'This work order already has a current measurement for the line' USING ERRCODE='23514';
    END IF;
    SELECT COALESCE(sum(m.quantity_delta),0) INTO previous FROM project_awarded_quantity_measurement m
    WHERE m.organization_id=NEW.organization_id AND m.project_id=NEW.project_id AND m.quote_line_id=NEW.quote_line_id;
    IF previous+NEW.quantity_delta < 0 OR previous+NEW.quantity_delta > awarded THEN
        RAISE EXCEPTION 'Recorded measurements exceed the awarded quantity' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER project_awarded_measurement_validate
    BEFORE INSERT ON project_awarded_quantity_measurement
    FOR EACH ROW EXECUTE FUNCTION validate_project_awarded_quantity_measurement();
CREATE TRIGGER project_awarded_measurement_immutable
    BEFORE UPDATE OR DELETE ON project_awarded_quantity_measurement
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
