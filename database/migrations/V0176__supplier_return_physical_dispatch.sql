-- HIL-039: dispatch a reviewed claim through the canonical stock ledger.
-- A signed delivery reference records a manual physical handoff; it is not a
-- supplier credit, replacement receipt, or accounting posting.
ALTER TABLE procurement_supplier_return_claim ADD UNIQUE(id,organization_id);
CREATE TABLE procurement_supplier_return_dispatch (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    claim_id uuid NOT NULL UNIQUE,
    operation_id uuid NOT NULL UNIQUE,
    signed_handoff_reference varchar(180) NOT NULL CHECK(length(btrim(signed_handoff_reference)) BETWEEN 8 AND 180),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK(length(btrim(correlation_id))>0),
    UNIQUE(id,organization_id),
    FOREIGN KEY(claim_id,organization_id) REFERENCES procurement_supplier_return_claim(id,organization_id)
);
CREATE UNIQUE INDEX supplier_return_dispatch_reference ON procurement_supplier_return_dispatch(organization_id,claim_id,signed_handoff_reference);
CREATE OR REPLACE VIEW procurement_supplier_return_claim_capacity AS
SELECT r.organization_id,r.id AS receiving_record_id,l.id AS receiving_line_id,
       p.id AS purchase_order_id,p.po_code,p.supplier_organization_id,
       l.version AS line_version,l.received_quantity,l.unit_code,l.expected_stock_item_id,
       r.destination_storage_location_id,s.item_code,s.name AS item_name,
       COALESCE(q.claimed_quantity,0) AS claimed_quantity,
       greatest(l.received_quantity-COALESCE(q.claimed_quantity,0),0) AS remaining_quantity
FROM receiving_record r
JOIN receiving_line l ON l.organization_id=r.organization_id AND l.receiving_record_id=r.id
JOIN procurement_po_receiving_link k ON k.organization_id=r.organization_id AND k.receiving_record_id=r.id
JOIN procurement_purchase_order p ON p.organization_id=k.organization_id AND p.id=k.purchase_order_id
JOIN stock_item s ON s.organization_id=l.organization_id AND s.id=l.expected_stock_item_id
JOIN stock_movement m ON m.organization_id=l.organization_id AND m.receiving_line_id=l.id
    AND m.stock_item_id=s.id AND m.movement_type='RECEIVE'
    AND m.to_storage_location_id=r.destination_storage_location_id AND m.quantity=l.received_quantity AND m.unit_code=l.unit_code
LEFT JOIN LATERAL (
    SELECT sum(c.quantity) AS claimed_quantity FROM procurement_supplier_return_claim c
    WHERE c.organization_id=l.organization_id AND c.receiving_line_id=l.id
      AND (EXISTS (SELECT 1 FROM procurement_supplier_return_dispatch d WHERE d.organization_id=c.organization_id AND d.claim_id=c.id) OR NOT EXISTS (
        SELECT 1 FROM approval_request a WHERE a.organization_id=c.organization_id
          AND a.subject_type='PROCUREMENT_SUPPLIER_RETURN' AND a.subject_id=c.id
          AND a.subject_version=c.subject_version AND a.policy_key='PROCUREMENT_SUPPLIER_RETURN_REVIEW'
          AND a.state IN ('REJECTED','CANCELLED','SUPERSEDED')
      ))
) q ON true
WHERE r.state IN ('RECEIVED','RECEIVED_WITH_DISCREPANCY') AND r.source_type='PO'
  AND l.received_at IS NOT NULL AND l.received_quantity>0 AND l.candidate_class='STOCK_QUANTITY'
  AND NOT s.serialized AND NOT s.lot_tracked AND p.stock_item_id=s.id;

ALTER TABLE stock_movement ADD COLUMN supplier_return_dispatch_id uuid UNIQUE;
ALTER TABLE stock_movement ADD FOREIGN KEY(supplier_return_dispatch_id,organization_id)
    REFERENCES procurement_supplier_return_dispatch(id,organization_id);
ALTER TABLE stock_movement ADD CHECK((movement_type='SUPPLIER_RETURN')=(supplier_return_dispatch_id IS NOT NULL));

CREATE FUNCTION guard_supplier_return_dispatch() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c procurement_supplier_return_claim;
BEGIN
    SELECT * INTO STRICT c FROM procurement_supplier_return_claim WHERE id=NEW.claim_id
        AND organization_id=NEW.organization_id FOR UPDATE;
    IF NEW.recorded_at<c.prepared_at OR NOT EXISTS (
        SELECT 1 FROM approval_request p JOIN approval_decision d ON d.approval_request_id=p.id
        JOIN approval_authority_binding b ON b.organization_id=c.organization_id AND b.id=c.reviewer_binding_id
        JOIN approval_policy_version v ON v.organization_id=p.organization_id AND v.policy_key=p.policy_key AND v.version_number=p.policy_version
        WHERE p.organization_id=c.organization_id AND p.subject_type='PROCUREMENT_SUPPLIER_RETURN'
          AND p.subject_id=c.id AND p.subject_version=c.subject_version AND p.policy_key='PROCUREMENT_SUPPLIER_RETURN_REVIEW'
          AND p.policy_version=c.policy_version AND p.requester_user_id=c.prepared_by AND p.state='APPROVED'
          AND p.completed_at<=NEW.recorded_at AND d.decision='APPROVE' AND d.subject_version=c.subject_version
          AND d.actor_user_id=b.principal_user_id AND d.actor_user_id<>c.prepared_by AND d.decided_at<=NEW.recorded_at
          AND b.version=c.reviewer_binding_version AND b.active AND b.authority_key='PROCUREMENT_SUPPLIER_RETURN_REVIEWER'
          AND b.principal_type='USER' AND b.effective_from<=NEW.recorded_at AND (b.effective_to IS NULL OR b.effective_to>NEW.recorded_at)
          AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE' AND v.authority_key=b.authority_key
          AND v.effective_from<=NEW.recorded_at AND (v.effective_to IS NULL OR v.effective_to>NEW.recorded_at)
    ) THEN RAISE EXCEPTION 'Exact independent supplier return approval required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_return_dispatch_guard BEFORE INSERT ON procurement_supplier_return_dispatch
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_return_dispatch();
CREATE TRIGGER supplier_return_dispatch_immutable BEFORE UPDATE OR DELETE ON procurement_supplier_return_dispatch
    FOR EACH ROW EXECUTE FUNCTION reject_procurement_draft_mutation();
CREATE TRIGGER supplier_return_dispatch_no_truncate BEFORE TRUNCATE ON procurement_supplier_return_dispatch
    FOR EACH STATEMENT EXECUTE FUNCTION reject_procurement_draft_mutation();

-- Keep the existing movement projector untouched for its own movement types.
DROP TRIGGER stock_movement_projects_balance ON stock_movement;
CREATE TRIGGER stock_movement_projects_balance AFTER INSERT ON stock_movement
FOR EACH ROW WHEN (NEW.movement_type NOT IN ('ADJUSTMENT','SUPPLIER_RETURN'))
EXECUTE FUNCTION project_stock_movement();

CREATE FUNCTION project_supplier_return_movement() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE d procurement_supplier_return_dispatch;
        c procurement_supplier_return_claim;
        src procurement_supplier_return_claim_capacity;
        i stock_item;
        loc storage_location;
        reserved numeric;
BEGIN
    SELECT * INTO STRICT d FROM procurement_supplier_return_dispatch WHERE id=NEW.supplier_return_dispatch_id AND organization_id=NEW.organization_id;
    SELECT * INTO STRICT c FROM procurement_supplier_return_claim WHERE id=d.claim_id AND organization_id=d.organization_id;
    SELECT * INTO STRICT src FROM procurement_supplier_return_claim_capacity WHERE organization_id=c.organization_id
        AND receiving_record_id=c.receiving_record_id AND receiving_line_id=c.receiving_line_id;
    SELECT * INTO STRICT i FROM stock_item WHERE id=NEW.stock_item_id AND organization_id=NEW.organization_id FOR NO KEY UPDATE;
    SELECT * INTO STRICT loc FROM storage_location WHERE id=NEW.from_storage_location_id AND organization_id=NEW.organization_id FOR SHARE;
    IF (NEW.id,NEW.operation_id,NEW.recorded_by,NEW.recorded_at,NEW.occurred_at,NEW.correlation_id)
        IS DISTINCT FROM (d.id,d.operation_id,d.recorded_by,d.recorded_at,d.recorded_at,d.correlation_id)
       OR NEW.stock_item_id<>src.expected_stock_item_id OR NEW.quantity<>c.quantity OR NEW.unit_code<>c.unit_code
       OR NEW.from_storage_location_id<>src.destination_storage_location_id OR NEW.reason_code<>'SUPPLIER_RETURN'
       OR num_nonnulls(NEW.to_storage_location_id,NEW.source_import_row_id,NEW.receiving_line_id,NEW.inventory_adjustment_request_id,
            NEW.project_id,NEW.site_id,NEW.work_order_id,NEW.recipient_target_type,NEW.recipient_target_id,
            NEW.purchase_receipt_id,NEW.work_requirement_instance_id,NEW.fulfilled_reservation_id)>0
       OR NOT i.active OR i.serialized OR i.lot_tracked OR i.unit_of_measure_code<>NEW.unit_code
       OR NOT EXISTS(SELECT 1 FROM stock_unit u WHERE u.organization_id=i.organization_id AND u.code=i.unit_of_measure_code AND u.active)
       OR loc.lifecycle_state<>'ACTIVE' OR (loc.active_from IS NOT NULL AND loc.active_from>NEW.recorded_at)
       OR (loc.active_until IS NOT NULL AND loc.active_until<=NEW.recorded_at)
       OR NOT EXISTS(SELECT 1 FROM warehouse w WHERE w.organization_id=loc.organization_id AND w.id=loc.warehouse_id AND w.active)
    THEN RAISE EXCEPTION 'Supplier return movement must match exact approved dispatch and active stock' USING ERRCODE='23514'; END IF;

    reserved:=current_reserved_stock(i.id,loc.id,NEW.recorded_at);
    UPDATE stock_balance SET on_hand_qty=on_hand_qty-NEW.quantity,reserved_qty=reserved,
        updated_at=greatest(updated_at,NEW.recorded_at),version=version+1
    WHERE stock_item_id=i.id AND storage_location_id=loc.id
      AND on_hand_qty-reserved-damaged_qty-quarantine_qty>=NEW.quantity;
    IF NOT FOUND THEN RAISE EXCEPTION 'Insufficient unreserved usable stock for supplier return' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER stock_movement_projects_supplier_return AFTER INSERT ON stock_movement
FOR EACH ROW WHEN (NEW.movement_type='SUPPLIER_RETURN')
EXECUTE FUNCTION project_supplier_return_movement();

CREATE FUNCTION append_supplier_return_movement() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c procurement_supplier_return_claim;
        src procurement_supplier_return_claim_capacity;
BEGIN
    SELECT * INTO STRICT c FROM procurement_supplier_return_claim WHERE id=NEW.claim_id AND organization_id=NEW.organization_id;
    SELECT * INTO STRICT src FROM procurement_supplier_return_claim_capacity WHERE organization_id=c.organization_id
        AND receiving_record_id=c.receiving_record_id AND receiving_line_id=c.receiving_line_id;
    INSERT INTO stock_movement(id,stock_item_id,organization_id,operation_id,quantity,unit_code,movement_type,
        from_storage_location_id,reason_code,occurred_at,recorded_at,recorded_by,correlation_id,supplier_return_dispatch_id)
    VALUES(NEW.id,src.expected_stock_item_id,NEW.organization_id,NEW.operation_id,c.quantity,c.unit_code,'SUPPLIER_RETURN',
        src.destination_storage_location_id,'SUPPLIER_RETURN',NEW.recorded_at,NEW.recorded_at,NEW.recorded_by,NEW.correlation_id,NEW.id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_return_dispatch_movement AFTER INSERT ON procurement_supplier_return_dispatch
FOR EACH ROW EXECUTE FUNCTION append_supplier_return_movement();
