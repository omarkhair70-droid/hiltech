-- HIL-039: claim preparation against a completed accepted PO receipt.
-- No stock movement or financial credit is asserted by claim approval.
CREATE TABLE procurement_supplier_return_claim (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    receiving_record_id uuid NOT NULL,
    receiving_line_id uuid NOT NULL,
    purchase_order_id uuid NOT NULL,
    receipt_line_version bigint NOT NULL CHECK(receipt_line_version>0),
    quantity numeric(20,6) NOT NULL CHECK(quantity>0),
    unit_code varchar(32) NOT NULL,
    reason varchar(2000) NOT NULL CHECK(length(btrim(reason)) BETWEEN 12 AND 2000),
    requested_resolution varchar(16) NOT NULL CHECK(requested_resolution IN ('REPLACEMENT','CREDIT','UNDECIDED')),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    subject_version bigint NOT NULL CHECK(subject_version>0),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL,
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    FOREIGN KEY(receiving_line_id,receiving_record_id,organization_id) REFERENCES receiving_line(id,receiving_record_id,organization_id),
    FOREIGN KEY(purchase_order_id,organization_id) REFERENCES procurement_purchase_order(id,organization_id),
    FOREIGN KEY(reviewer_binding_id,organization_id) REFERENCES approval_authority_binding(id,organization_id)
);
CREATE INDEX supplier_return_claim_receipt_line ON procurement_supplier_return_claim(organization_id,receiving_line_id);
CREATE VIEW procurement_supplier_return_claim_capacity AS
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
      AND NOT EXISTS (
        SELECT 1 FROM approval_request a WHERE a.organization_id=c.organization_id
          AND a.subject_type='PROCUREMENT_SUPPLIER_RETURN' AND a.subject_id=c.id
          AND a.subject_version=c.subject_version AND a.policy_key='PROCUREMENT_SUPPLIER_RETURN_REVIEW'
          AND a.state IN ('REJECTED','CANCELLED','SUPERSEDED')
      )
) q ON true
WHERE r.state IN ('RECEIVED','RECEIVED_WITH_DISCREPANCY') AND r.source_type='PO'
  AND l.received_at IS NOT NULL AND l.received_quantity>0 AND l.candidate_class='STOCK_QUANTITY'
  AND NOT s.serialized AND NOT s.lot_tracked AND p.stock_item_id=s.id;
CREATE FUNCTION guard_supplier_return_claim() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c procurement_supplier_return_claim_capacity;
BEGIN
    PERFORM 1 FROM receiving_line WHERE id=NEW.receiving_line_id AND organization_id=NEW.organization_id FOR UPDATE;
    SELECT * INTO c FROM procurement_supplier_return_claim_capacity
     WHERE organization_id=NEW.organization_id AND receiving_record_id=NEW.receiving_record_id AND receiving_line_id=NEW.receiving_line_id;
    IF NOT FOUND OR c.purchase_order_id<>NEW.purchase_order_id OR c.line_version<>NEW.receipt_line_version
       OR c.unit_code<>NEW.unit_code OR NEW.quantity>c.remaining_quantity
    THEN RAISE EXCEPTION 'Exact accepted receipt and unclaimed quantity required' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_policy_version p JOIN approval_authority_binding b ON b.organization_id=p.organization_id AND b.authority_key=p.authority_key
        WHERE p.organization_id=NEW.organization_id AND p.policy_key='PROCUREMENT_SUPPLIER_RETURN_REVIEW'
          AND p.version_number=NEW.policy_version AND p.lifecycle_state='ACTIVE' AND p.approval_required AND p.step_mode='SINGLE'
          AND p.authority_key='PROCUREMENT_SUPPLIER_RETURN_REVIEWER' AND p.effective_from<=NEW.prepared_at
          AND (p.effective_to IS NULL OR p.effective_to>NEW.prepared_at)
          AND b.id=NEW.reviewer_binding_id AND b.version=NEW.reviewer_binding_version AND b.active AND b.principal_type='USER'
          AND b.principal_user_id<>NEW.prepared_by AND b.effective_from<=NEW.prepared_at
          AND (b.effective_to IS NULL OR b.effective_to>NEW.prepared_at)
    ) THEN RAISE EXCEPTION 'Independent return reviewer must be configured' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_return_claim_guard BEFORE INSERT ON procurement_supplier_return_claim
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_return_claim();
CREATE TRIGGER supplier_return_claim_immutable BEFORE UPDATE OR DELETE ON procurement_supplier_return_claim
    FOR EACH ROW EXECUTE FUNCTION reject_procurement_draft_mutation();
