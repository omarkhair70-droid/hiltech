CREATE TABLE commercial_service_renewal (
    opportunity_id uuid PRIMARY KEY REFERENCES commercial_opportunity(id),
    source_contract_id uuid NOT NULL REFERENCES commercial_contract(id),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL
);
CREATE INDEX commercial_service_renewal_contract ON commercial_service_renewal(source_contract_id,prepared_at DESC);

CREATE VIEW commercial_service_renewal_source AS
SELECT s.organization_id,s.project_id,s.opportunity_id,s.contract_id,c.contract_code,c.end_date,
    s.signed_evidence_id,o.client_organization_id
FROM commercial_support_contract_source s
JOIN commercial_contract c ON c.id=s.contract_id AND c.organization_id=s.organization_id AND c.opportunity_id=s.opportunity_id
JOIN commercial_opportunity o ON o.id=s.opportunity_id AND o.organization_id=s.organization_id
JOIN organization customer ON customer.id=o.client_organization_id AND customer.organization_type='CLIENT' AND customer.status='ACTIVE'
JOIN project p ON p.id=s.project_id AND p.organization_id=s.organization_id AND p.client_organization_id=o.client_organization_id
WHERE length(btrim(c.maintenance_terms))>0 AND
    service_delivery_evidence_current(s.organization_id,s.project_id,s.signed_evidence_id,
        (SELECT e.sha256 FROM evidence e WHERE e.id=s.signed_evidence_id));

CREATE FUNCTION guard_commercial_service_renewal() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE source record;
        renewal commercial_opportunity;
BEGIN
    PERFORM 1 FROM commercial_contract WHERE id=NEW.source_contract_id FOR UPDATE;
    SELECT * INTO source FROM commercial_service_renewal_source WHERE contract_id=NEW.source_contract_id;
    SELECT * INTO renewal FROM commercial_opportunity WHERE id=NEW.opportunity_id;
    IF source.contract_id IS NULL OR renewal.id IS NULL
        OR (renewal.organization_id,renewal.client_organization_id)
            IS DISTINCT FROM (source.organization_id,source.client_organization_id)
        OR renewal.id=source.opportunity_id OR renewal.state<>'OPEN' OR renewal.created_by<>NEW.prepared_by
        OR EXISTS (
            SELECT 1 FROM commercial_service_renewal r JOIN commercial_opportunity o ON o.id=r.opportunity_id
            WHERE r.source_contract_id=source.contract_id AND o.state NOT IN ('LOST','WITHDRAWN')
        )
    THEN RAISE EXCEPTION 'Renewal must reference the current signed service contract and its company and customer' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER commercial_service_renewal_guard BEFORE INSERT ON commercial_service_renewal
    FOR EACH ROW EXECUTE FUNCTION guard_commercial_service_renewal();
CREATE TRIGGER commercial_service_renewal_immutable BEFORE UPDATE OR DELETE ON commercial_service_renewal
    FOR EACH ROW EXECUTE FUNCTION protect_service_maintenance_history();
CREATE TRIGGER commercial_service_renewal_no_truncate BEFORE TRUNCATE ON commercial_service_renewal
    FOR EACH STATEMENT EXECUTE FUNCTION protect_service_maintenance_history();
