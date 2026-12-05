-- Physical replacement intake follows the original supplier response, without
-- increasing received PO quantity or creating a new payable. Carrying-cost
-- recovery and accounting remain independently unresolved.
ALTER TABLE procurement_supplier_return_response ADD UNIQUE(id,organization_id);
CREATE TABLE procurement_supplier_replacement_receipt (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    response_id uuid NOT NULL,
    supplier_organization_id uuid NOT NULL REFERENCES organization(id),
    receiving_record_id uuid NOT NULL UNIQUE,
    quantity numeric(20,6) NOT NULL CHECK(quantity>0),
    condition_received varchar(16) NOT NULL CHECK(condition_received IN ('GOOD','FAIR')),
    delivery_document_reference varchar(180) NOT NULL CHECK(length(btrim(delivery_document_reference)) BETWEEN 3 AND 180),
    delivery_line_reference varchar(100) NOT NULL CHECK(length(btrim(delivery_line_reference)) BETWEEN 1 AND 100),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK(length(btrim(correlation_id))>0),
    CHECK(receiving_record_id=id),
    FOREIGN KEY(response_id,organization_id) REFERENCES procurement_supplier_return_response(id,organization_id),
    FOREIGN KEY(receiving_record_id,organization_id) REFERENCES receiving_record(id,organization_id) DEFERRABLE INITIALLY DEFERRED
);
CREATE UNIQUE INDEX supplier_replacement_delivery_line ON procurement_supplier_replacement_receipt(
    organization_id,supplier_organization_id,lower(btrim(delivery_document_reference)),lower(btrim(delivery_line_reference)));
CREATE INDEX supplier_replacement_by_response ON procurement_supplier_replacement_receipt(organization_id,response_id);

CREATE FUNCTION guard_supplier_replacement_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r procurement_supplier_return_response;
        d procurement_supplier_return_dispatch;
        c procurement_supplier_return_claim;
        src procurement_supplier_return_claim_capacity;
        i stock_item;
        already numeric;
BEGIN
    SELECT * INTO STRICT r FROM procurement_supplier_return_response WHERE id=NEW.response_id AND organization_id=NEW.organization_id FOR UPDATE;
    SELECT * INTO STRICT d FROM procurement_supplier_return_dispatch WHERE id=r.dispatch_id AND organization_id=r.organization_id;
    SELECT * INTO STRICT c FROM procurement_supplier_return_claim WHERE id=d.claim_id AND organization_id=d.organization_id;
    SELECT * INTO STRICT src FROM procurement_supplier_return_claim_capacity WHERE organization_id=c.organization_id
        AND receiving_record_id=c.receiving_record_id AND receiving_line_id=c.receiving_line_id;
    SELECT * INTO STRICT i FROM stock_item WHERE id=src.expected_stock_item_id AND organization_id=c.organization_id FOR NO KEY UPDATE;
    SELECT coalesce(sum(quantity),0) INTO already FROM procurement_supplier_replacement_receipt
        WHERE organization_id=r.organization_id AND response_id=r.id;
    IF r.response_kind<>'REPLACEMENT_PROMISED' OR NEW.supplier_organization_id<>r.supplier_organization_id
       OR NEW.recorded_at<r.recorded_at OR already+NEW.quantity>r.quantity
       OR NOT i.active OR i.serialized OR i.lot_tracked OR i.classification<>'STOCK_QUANTITY'
       OR NOT EXISTS(SELECT 1 FROM storage_location s JOIN warehouse w ON w.id=s.warehouse_id AND w.organization_id=s.organization_id
         WHERE s.id=src.destination_storage_location_id AND s.organization_id=c.organization_id AND w.active
           AND s.lifecycle_state='ACTIVE' AND (s.active_from IS NULL OR s.active_from<=NEW.recorded_at)
           AND (s.active_until IS NULL OR s.active_until>NEW.recorded_at))
    THEN RAISE EXCEPTION 'Replacement must match promised quantity, supplier and active original location' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_replacement_receipt_guard BEFORE INSERT ON procurement_supplier_replacement_receipt
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_replacement_receipt();
CREATE TRIGGER supplier_replacement_receipt_immutable BEFORE UPDATE OR DELETE ON procurement_supplier_replacement_receipt
    FOR EACH ROW EXECUTE FUNCTION reject_procurement_draft_mutation();
CREATE TRIGGER supplier_replacement_receipt_no_truncate BEFORE TRUNCATE ON procurement_supplier_replacement_receipt
    FOR EACH STATEMENT EXECUTE FUNCTION reject_procurement_draft_mutation();

-- Reserved reference namespace: generic Receiving cannot manufacture a
-- supplier replacement by typing a reference. The canonical receipt is created
-- synchronously by the replacement event and completes in the same transaction.
CREATE FUNCTION guard_supplier_replacement_receiving_record() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.source_type='RETURN' AND NEW.source_ref LIKE 'SUPPLIER_REPLACEMENT:%' AND NOT EXISTS (
        SELECT 1 FROM procurement_supplier_replacement_receipt x
        JOIN procurement_supplier_return_response r ON r.id=x.response_id AND r.organization_id=x.organization_id
        JOIN procurement_supplier_return_dispatch d ON d.id=r.dispatch_id AND d.organization_id=r.organization_id
        JOIN procurement_supplier_return_claim c ON c.id=d.claim_id AND c.organization_id=d.organization_id
        JOIN receiving_record original ON original.id=c.receiving_record_id AND original.organization_id=c.organization_id
        WHERE x.receiving_record_id=NEW.id AND x.organization_id=NEW.organization_id
          AND NEW.source_ref='SUPPLIER_REPLACEMENT:'||r.id::text
          AND NEW.destination_storage_location_id=original.destination_storage_location_id
          AND NEW.delivery_document_ref=x.delivery_document_reference AND NEW.created_by=x.recorded_by
          AND NEW.created_at=x.recorded_at AND NEW.state='DRAFT'
    ) THEN RAISE EXCEPTION 'Replacement receiving requires its source event' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_replacement_receiving_guard BEFORE INSERT ON receiving_record
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_replacement_receiving_record();

CREATE FUNCTION append_supplier_replacement_receiving() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE r procurement_supplier_return_response;
        d procurement_supplier_return_dispatch;
        c procurement_supplier_return_claim;
        src procurement_supplier_return_claim_capacity;
BEGIN
    SELECT * INTO STRICT r FROM procurement_supplier_return_response WHERE id=NEW.response_id AND organization_id=NEW.organization_id;
    SELECT * INTO STRICT d FROM procurement_supplier_return_dispatch WHERE id=r.dispatch_id AND organization_id=r.organization_id;
    SELECT * INTO STRICT c FROM procurement_supplier_return_claim WHERE id=d.claim_id AND organization_id=d.organization_id;
    SELECT * INTO STRICT src FROM procurement_supplier_return_claim_capacity WHERE organization_id=c.organization_id
      AND receiving_record_id=c.receiving_record_id AND receiving_line_id=c.receiving_line_id;
    INSERT INTO receiving_record(id,organization_id,destination_storage_location_id,source_type,source_ref,delivery_document_ref,
        state,created_by,created_at,updated_at,correlation_id)
    VALUES(NEW.id,NEW.organization_id,src.destination_storage_location_id,'RETURN','SUPPLIER_REPLACEMENT:'||r.id::text,
        NEW.delivery_document_reference,'DRAFT',NEW.recorded_by,NEW.recorded_at,NEW.recorded_at,NEW.correlation_id);
    INSERT INTO receiving_line(id,receiving_record_id,organization_id,candidate_class,expected_stock_item_id,
        expected_quantity,unit_code,source_line_ref,created_by,created_at)
    VALUES(NEW.id,NEW.id,NEW.organization_id,'STOCK_QUANTITY',src.expected_stock_item_id,NEW.quantity,c.unit_code,
        NEW.delivery_line_reference,NEW.recorded_by,NEW.recorded_at);
    UPDATE receiving_record SET state='IN_PROGRESS',version=version+1 WHERE id=NEW.id;
    UPDATE receiving_line SET received_quantity=NEW.quantity,condition_received=NEW.condition_received,
        received_by=NEW.recorded_by,received_at=NEW.recorded_at,version=version+1 WHERE id=NEW.id;
    INSERT INTO stock_movement(id,stock_item_id,organization_id,operation_id,quantity,unit_code,movement_type,
        to_storage_location_id,reason_code,occurred_at,recorded_at,recorded_by,correlation_id,receiving_line_id)
    VALUES(NEW.id,src.expected_stock_item_id,NEW.organization_id,NEW.operation_id,NEW.quantity,c.unit_code,'RECEIVE',
        src.destination_storage_location_id,'RECEIVE',NEW.recorded_at,NEW.recorded_at,NEW.recorded_by,NEW.correlation_id,NEW.id);
    UPDATE receiving_record SET state='RECEIVED',received_by=NEW.recorded_by,received_at=NEW.recorded_at,
        updated_at=NEW.recorded_at,version=version+1 WHERE id=NEW.id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_replacement_receipt_receiving AFTER INSERT ON procurement_supplier_replacement_receipt
    FOR EACH ROW EXECUTE FUNCTION append_supplier_replacement_receiving();

CREATE VIEW procurement_supplier_replacement_response_balance AS
SELECT r.organization_id,r.id AS response_id,r.dispatch_id,r.quantity AS promised_quantity,
    coalesce(sum(x.quantity),0) AS received_quantity,r.quantity-coalesce(sum(x.quantity),0) AS remaining_quantity
FROM procurement_supplier_return_response r
LEFT JOIN procurement_supplier_replacement_receipt x ON x.organization_id=r.organization_id AND x.response_id=r.id
WHERE r.response_kind='REPLACEMENT_PROMISED'
GROUP BY r.organization_id,r.id,r.dispatch_id,r.quantity;
