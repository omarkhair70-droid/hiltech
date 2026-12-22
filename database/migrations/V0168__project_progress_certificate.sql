CREATE TABLE project_progress_certificate (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    opportunity_id uuid NOT NULL REFERENCES commercial_opportunity(id),
    quote_id uuid NOT NULL REFERENCES commercial_quote_version(id),
    currency char(3) NOT NULL,
    certificate_reference varchar(140) NOT NULL CHECK (length(btrim(certificate_reference)) >= 8),
    valuation_reference varchar(180) NOT NULL CHECK (length(btrim(valuation_reference)) > 0),
    due_percentage numeric(7,4) NOT NULL CHECK (due_percentage > 0 AND due_percentage <= 100),
    deduction numeric(20,4) NOT NULL CHECK (deduction >= 0),
    tax_amount numeric(20,4) NOT NULL CHECK (tax_amount >= 0),
    gross_value numeric(20,4) NOT NULL CHECK (gross_value > 0),
    billable_amount numeric(20,4) NOT NULL CHECK (billable_amount > 0),
    measurement_stamp char(64) NOT NULL CHECK (measurement_stamp ~ '^[a-f0-9]{64}$'),
    review_version bigint NOT NULL CHECK (review_version > 0),
    policy_version integer NOT NULL,
    reviewer_binding_id uuid NOT NULL,
    reviewer_binding_version bigint NOT NULL,
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    FOREIGN KEY (project_id,organization_id) REFERENCES project(id,organization_id),
    UNIQUE (organization_id,id),
    CHECK (deduction <= round(gross_value * due_percentage / 100,4)),
    CHECK (billable_amount = round(gross_value * due_percentage / 100,4) - deduction + tax_amount)
);
CREATE INDEX project_progress_certificate_project_idx ON project_progress_certificate(organization_id,project_id,prepared_at DESC);

CREATE TABLE project_progress_certificate_line (
    certificate_id uuid NOT NULL REFERENCES project_progress_certificate(id),
    quote_line_id uuid NOT NULL REFERENCES commercial_quote_line(id),
    previous_quantity numeric(20,4) NOT NULL CHECK (previous_quantity >= 0),
    current_quantity numeric(20,4) NOT NULL CHECK (current_quantity > 0),
    PRIMARY KEY (certificate_id,quote_line_id)
);

CREATE TABLE project_progress_certificate_release (
    certificate_id uuid PRIMARY KEY REFERENCES project_progress_certificate(id),
    organization_id uuid NOT NULL,
    project_id uuid NOT NULL,
    normalized_reference varchar(140) NOT NULL,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    published_by uuid NOT NULL REFERENCES user_identity(id),
    published_at timestamptz NOT NULL,
    FOREIGN KEY (organization_id,certificate_id) REFERENCES project_progress_certificate(organization_id,id),
    FOREIGN KEY (project_id,organization_id) REFERENCES project(id,organization_id),
    UNIQUE (organization_id,project_id,normalized_reference)
);

CREATE VIEW project_progress_certificate_basis AS
SELECT a.organization_id,a.project_id,a.opportunity_id,a.quote_version_id,a.currency,a.total_price,
    a.contract_id,a.client_po_id,a.quote_record_version,l.id AS quote_line_id,l.line_code,l.description,l.unit,l.unit_price,
    COALESCE(cert.quantity,0) AS certified_quantity,COALESCE(measure.quantity,0) AS measured_quantity,
    COALESCE(measure.source_keys,'') AS source_keys
FROM commercial_finance_award_source a
JOIN commercial_quote_line l ON l.quote_version_id=a.quote_version_id
LEFT JOIN LATERAL (
    SELECT sum(m.quantity_delta) AS quantity,string_agg(m.id::text || ':' || m.quantity_delta::text,',' ORDER BY m.id) AS source_keys
    FROM project_awarded_quantity_measurement m
    WHERE m.organization_id=a.organization_id AND m.project_id=a.project_id AND m.quote_line_id=l.id
) measure ON true
LEFT JOIN LATERAL (
    SELECT sum(cl.current_quantity) AS quantity FROM project_progress_certificate_release r
    JOIN project_progress_certificate_line cl ON cl.certificate_id=r.certificate_id
    WHERE r.organization_id=a.organization_id AND r.project_id=a.project_id AND cl.quote_line_id=l.id
) cert ON true;

CREATE FUNCTION guard_certified_measurement_correction() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    basis record;
BEGIN
    IF NEW.correction_of IS NOT NULL THEN
        PERFORM 1 FROM project WHERE id=NEW.project_id AND organization_id=NEW.organization_id FOR UPDATE;
        SELECT measured_quantity,certified_quantity INTO basis
        FROM project_progress_certificate_basis
        WHERE organization_id=NEW.organization_id AND project_id=NEW.project_id AND quote_line_id=NEW.quote_line_id;
        IF FOUND AND basis.measured_quantity + NEW.quantity_delta < basis.certified_quantity THEN
            RAISE EXCEPTION 'Correction cannot subtract certified work' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER project_certified_measurement_guard BEFORE INSERT ON project_awarded_quantity_measurement
    FOR EACH ROW EXECUTE FUNCTION guard_certified_measurement_correction();

CREATE FUNCTION guard_project_progress_release() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    c project_progress_certificate;
    prior numeric;
    measured_gross numeric;
BEGIN
    PERFORM 1 FROM project WHERE id=NEW.project_id AND organization_id=NEW.organization_id FOR UPDATE;
    SELECT * INTO c FROM project_progress_certificate WHERE id=NEW.certificate_id
        AND organization_id=NEW.organization_id AND project_id=NEW.project_id;
    IF NOT FOUND OR NEW.normalized_reference<>lower(c.certificate_reference) OR NOT EXISTS (
        SELECT 1 FROM approval_request a WHERE a.id=NEW.approval_request_id AND a.organization_id=c.organization_id
          AND a.subject_type='PROJECT_PROGRESS_CERTIFICATE' AND a.subject_id=c.id AND a.subject_version=c.review_version
          AND a.policy_key='PROJECT_PROGRESS_CERTIFICATE_REVIEW' AND a.policy_version=c.policy_version
          AND a.requester_user_id=c.prepared_by AND a.state='APPROVED' AND a.completed_at<=NEW.published_at
          AND EXISTS (SELECT 1 FROM approval_decision d WHERE d.approval_request_id=a.id AND d.decision='APPROVE'
                      AND d.subject_version=c.review_version AND d.actor_user_id<>c.prepared_by)
    ) THEN RAISE EXCEPTION 'An independent decision on the exact certificate is required' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (SELECT 1 FROM project_progress_certificate_line WHERE certificate_id=c.id) OR EXISTS (
        SELECT 1 FROM project_progress_certificate_line l LEFT JOIN project_progress_certificate_basis b
          ON b.organization_id=c.organization_id AND b.project_id=c.project_id AND b.quote_version_id=c.quote_id
          AND b.quote_line_id=l.quote_line_id
        WHERE l.certificate_id=c.id AND (b.quote_line_id IS NULL OR l.previous_quantity<>b.certified_quantity
          OR l.current_quantity>b.measured_quantity-b.certified_quantity)
    ) THEN RAISE EXCEPTION 'Certificate overlaps previous or unavailable work' USING ERRCODE='23514'; END IF;
    SELECT round(sum(cl.current_quantity * q.unit_price),4) INTO measured_gross
    FROM project_progress_certificate_line cl JOIN commercial_quote_line q ON q.id=cl.quote_line_id
    WHERE cl.certificate_id=c.id;
    IF measured_gross IS DISTINCT FROM c.gross_value OR EXISTS (
        SELECT 1 FROM finance_ar_invoice_candidate i WHERE i.organization_id=c.organization_id
            AND i.opportunity_id=c.opportunity_id AND lower(i.contractual_billable_reference)=NEW.normalized_reference
    ) THEN RAISE EXCEPTION 'Certificate valuation or prior billing reference is inconsistent' USING ERRCODE='23514'; END IF;
    SELECT COALESCE(sum(p.billable_amount),0) INTO prior FROM project_progress_certificate_release r
    JOIN project_progress_certificate p ON p.id=r.certificate_id
    WHERE r.organization_id=c.organization_id AND r.project_id=c.project_id;
    IF NOT EXISTS (SELECT 1 FROM commercial_finance_award_source a WHERE a.organization_id=c.organization_id
        AND a.project_id=c.project_id AND a.quote_version_id=c.quote_id AND a.opportunity_id=c.opportunity_id
        AND a.currency=c.currency AND prior+c.billable_amount<=a.total_price)
    THEN RAISE EXCEPTION 'The certified amount exceeds the award or the award changed' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER project_progress_release_guard BEFORE INSERT ON project_progress_certificate_release
    FOR EACH ROW EXECUTE FUNCTION guard_project_progress_release();

CREATE TRIGGER project_progress_certificate_immutable BEFORE UPDATE OR DELETE ON project_progress_certificate
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER project_progress_certificate_line_immutable BEFORE UPDATE OR DELETE ON project_progress_certificate_line
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER project_progress_release_immutable BEFORE UPDATE OR DELETE ON project_progress_certificate_release
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

ALTER TABLE finance_ar_invoice_candidate ADD COLUMN progress_certificate_id uuid
    UNIQUE REFERENCES project_progress_certificate_release(certificate_id);

CREATE FUNCTION guard_ar_progress_certificate_link() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM project WHERE id=NEW.project_id AND organization_id=NEW.organization_id FOR UPDATE;
    IF NEW.progress_certificate_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM project_progress_certificate_release r
        JOIN project_progress_certificate c ON c.id=r.certificate_id AND c.organization_id=r.organization_id
        JOIN commercial_finance_award_source a ON a.organization_id=c.organization_id AND a.project_id=c.project_id
            AND a.opportunity_id=c.opportunity_id AND a.quote_version_id=c.quote_id
        WHERE r.organization_id=NEW.organization_id AND c.id=NEW.progress_certificate_id AND c.project_id=NEW.project_id
            AND c.opportunity_id=NEW.opportunity_id AND c.currency=NEW.currency AND c.billable_amount=NEW.requested_amount
            AND r.normalized_reference=lower(NEW.contractual_billable_reference)
    ) THEN RAISE EXCEPTION 'Exact certified claim required' USING ERRCODE='23514'; END IF;
    IF NEW.progress_certificate_id IS NULL AND EXISTS (
        SELECT 1 FROM project_progress_certificate_release r JOIN project_progress_certificate c ON c.id=r.certificate_id
        WHERE r.organization_id=NEW.organization_id AND c.opportunity_id=NEW.opportunity_id
            AND r.normalized_reference=lower(NEW.contractual_billable_reference)
    ) THEN RAISE EXCEPTION 'Use the recorded certificate for this billing reference' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_ar_candidate_progress_certificate_guard BEFORE INSERT ON finance_ar_invoice_candidate
    FOR EACH ROW EXECUTE FUNCTION guard_ar_progress_certificate_link();

CREATE FUNCTION guard_submitted_certificate_lines() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM approval_request a WHERE a.subject_type='PROJECT_PROGRESS_CERTIFICATE'
        AND a.subject_id=NEW.certificate_id)
    THEN RAISE EXCEPTION 'Approved review basis cannot acquire new lines' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER project_progress_line_insert_guard BEFORE INSERT ON project_progress_certificate_line
    FOR EACH ROW EXECUTE FUNCTION guard_submitted_certificate_lines();
