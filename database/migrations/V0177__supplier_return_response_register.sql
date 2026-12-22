-- HIL-039. External supplier responses are attestations, not stock or GL postings.
-- A supplier can split the dispatched quantity between replacement, credit and refusal.
CREATE TABLE procurement_supplier_return_response (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    dispatch_id uuid NOT NULL,
    supplier_organization_id uuid NOT NULL REFERENCES organization(id),
    response_kind varchar(24) NOT NULL CHECK(response_kind IN ('REPLACEMENT_PROMISED','CREDIT_PROMISED','REFUSED')),
    quantity numeric(20,6) NOT NULL CHECK(quantity>0),
    document_reference varchar(180) NOT NULL CHECK(length(btrim(document_reference)) BETWEEN 3 AND 180),
    document_line_reference varchar(100) NOT NULL CHECK(length(btrim(document_line_reference)) BETWEEN 1 AND 100),
    notes varchar(2000) NOT NULL CHECK(length(btrim(notes)) BETWEEN 1 AND 2000),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK(length(btrim(correlation_id))>0),
    FOREIGN KEY(dispatch_id,organization_id) REFERENCES procurement_supplier_return_dispatch(id,organization_id)
);
CREATE UNIQUE INDEX supplier_return_response_document_line
    ON procurement_supplier_return_response(organization_id,supplier_organization_id,
        lower(btrim(document_reference)),lower(btrim(document_line_reference)));
CREATE INDEX supplier_return_response_dispatch ON procurement_supplier_return_response(organization_id,dispatch_id);
CREATE FUNCTION guard_supplier_return_response() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE d procurement_supplier_return_dispatch;
        c procurement_supplier_return_claim;
        supplier uuid;
        already numeric;
BEGIN
    SELECT * INTO STRICT d FROM procurement_supplier_return_dispatch WHERE id=NEW.dispatch_id AND organization_id=NEW.organization_id FOR UPDATE;
    SELECT * INTO STRICT c FROM procurement_supplier_return_claim WHERE id=d.claim_id AND organization_id=d.organization_id;
    SELECT p.supplier_organization_id INTO STRICT supplier FROM procurement_purchase_order p
        WHERE p.id=c.purchase_order_id AND p.organization_id=c.organization_id;
    SELECT coalesce(sum(r.quantity),0) INTO already FROM procurement_supplier_return_response r
        WHERE r.organization_id=d.organization_id AND r.dispatch_id=d.id;
    IF NEW.supplier_organization_id<>supplier OR NEW.recorded_at<d.recorded_at OR already+NEW.quantity>c.quantity
       OR NOT EXISTS(SELECT 1 FROM stock_movement m WHERE m.organization_id=d.organization_id
           AND m.supplier_return_dispatch_id=d.id AND m.movement_type='SUPPLIER_RETURN' AND m.quantity=c.quantity)
    THEN RAISE EXCEPTION 'Supplier response requires exact dispatched quantity and supplier' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_return_response_guard BEFORE INSERT ON procurement_supplier_return_response
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_return_response();
CREATE TRIGGER supplier_return_response_immutable BEFORE UPDATE OR DELETE ON procurement_supplier_return_response
    FOR EACH ROW EXECUTE FUNCTION reject_procurement_draft_mutation();
CREATE TRIGGER supplier_return_response_no_truncate BEFORE TRUNCATE ON procurement_supplier_return_response
    FOR EACH STATEMENT EXECUTE FUNCTION reject_procurement_draft_mutation();

CREATE VIEW procurement_supplier_return_response_summary AS
SELECT d.organization_id,d.id AS dispatch_id,c.id AS claim_id,c.quantity AS dispatched_quantity,
       coalesce(sum(r.quantity) FILTER(WHERE r.response_kind='REPLACEMENT_PROMISED'),0) AS replacement_quantity,
       coalesce(sum(r.quantity) FILTER(WHERE r.response_kind='CREDIT_PROMISED'),0) AS credit_quantity,
       coalesce(sum(r.quantity) FILTER(WHERE r.response_kind='REFUSED'),0) AS refused_quantity,
       c.quantity-coalesce(sum(r.quantity),0) AS unanswered_quantity
FROM procurement_supplier_return_dispatch d
JOIN procurement_supplier_return_claim c ON c.organization_id=d.organization_id AND c.id=d.claim_id
LEFT JOIN procurement_supplier_return_response r ON r.organization_id=d.organization_id AND r.dispatch_id=d.id
GROUP BY d.organization_id,d.id,c.id,c.quantity;
