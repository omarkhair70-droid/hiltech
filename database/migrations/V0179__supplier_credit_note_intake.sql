-- Documented supplier credit intake. No payable reduction, cash refund,
-- inventory valuation, or GL posting follows merely from this attestation.
CREATE TABLE finance_supplier_credit_note_intake (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    response_id uuid NOT NULL,
    payable_journal_id uuid NOT NULL,
    supplier_organization_id uuid NOT NULL REFERENCES organization(id),
    currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
    quantity numeric(20,6) NOT NULL CHECK(quantity>0),
    net_amount numeric(24,6) NOT NULL CHECK(net_amount>0),
    tax_amount numeric(24,6) NOT NULL CHECK(tax_amount>=0),
    gross_amount numeric(24,6) GENERATED ALWAYS AS (net_amount+tax_amount) STORED,
    credit_note_reference varchar(180) NOT NULL CHECK(length(btrim(credit_note_reference)) BETWEEN 3 AND 180),
    credit_note_line_reference varchar(100) NOT NULL CHECK(length(btrim(credit_note_line_reference)) BETWEEN 1 AND 100),
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    recorded_at timestamptz NOT NULL,
    correlation_id varchar(128) NOT NULL CHECK(length(btrim(correlation_id))>0),
    FOREIGN KEY(response_id,organization_id) REFERENCES procurement_supplier_return_response(id,organization_id),
    FOREIGN KEY(organization_id,payable_journal_id) REFERENCES finance_ap_posted_journal(organization_id,id)
);
CREATE UNIQUE INDEX supplier_credit_document_line ON finance_supplier_credit_note_intake(
    organization_id,supplier_organization_id,lower(btrim(credit_note_reference)),lower(btrim(credit_note_line_reference)));
CREATE INDEX supplier_credit_note_response ON finance_supplier_credit_note_intake(organization_id,response_id);
CREATE INDEX supplier_credit_note_payable ON finance_supplier_credit_note_intake(organization_id,payable_journal_id);

-- A unique posted original invoice is required. Never pick arbitrarily between
-- multiple purchase invoice journals or match to a different supplier.
CREATE VIEW finance_supplier_credit_note_source AS
SELECT r.organization_id,r.id AS response_id,c.id AS claim_id,r.supplier_organization_id,
    p.id AS purchase_order_id,p.po_code,i.invoice_number,j.id AS payable_journal_id,j.currency,
    j.gross_amount AS invoice_gross,r.quantity AS promised_quantity,c.unit_code,
    coalesce(q.quantity,0) AS documented_quantity,r.quantity-coalesce(q.quantity,0) AS remaining_quantity
FROM procurement_supplier_return_response r
JOIN procurement_supplier_return_dispatch d ON d.organization_id=r.organization_id AND d.id=r.dispatch_id
JOIN procurement_supplier_return_claim c ON c.organization_id=d.organization_id AND c.id=d.claim_id
JOIN procurement_purchase_order p ON p.organization_id=c.organization_id AND p.id=c.purchase_order_id
JOIN finance_payable_candidate fc ON fc.organization_id=p.organization_id AND fc.purchase_order_id=p.id
    AND fc.supplier_organization_id=r.supplier_organization_id
JOIN finance_ap_posted_journal j ON j.organization_id=fc.organization_id AND j.payable_candidate_id=fc.id
JOIN procurement_supplier_invoice_intake i ON i.organization_id=fc.organization_id AND i.id=fc.supplier_invoice_id
    AND i.purchase_order_id=p.id AND i.supplier_organization_id=r.supplier_organization_id
LEFT JOIN LATERAL (SELECT sum(n.quantity) AS quantity FROM finance_supplier_credit_note_intake n
    WHERE n.organization_id=r.organization_id AND n.response_id=r.id) q ON true
WHERE r.response_kind='CREDIT_PROMISED' AND j.currency=i.currency
  AND NOT EXISTS(SELECT 1 FROM finance_ap_journal_reversal v WHERE v.organization_id=j.organization_id AND v.original_journal_id=j.id)
  AND NOT EXISTS(SELECT 1 FROM finance_payable_candidate other JOIN finance_ap_posted_journal oj
      ON oj.organization_id=other.organization_id AND oj.payable_candidate_id=other.id
      WHERE other.organization_id=p.organization_id AND other.purchase_order_id=p.id AND oj.id<>j.id)
  AND EXISTS(SELECT 1 FROM stock_movement m JOIN finance_stock_ap_acquisition_basis a
      ON a.organization_id=m.organization_id AND a.movement_id=m.id AND a.journal_id=j.id
      WHERE m.organization_id=c.organization_id AND m.receiving_line_id=c.receiving_line_id);

CREATE FUNCTION guard_supplier_credit_note_intake() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE src finance_supplier_credit_note_source;
        prior_gross numeric;
        response_at timestamptz;
BEGIN
    -- Serialize all credits against this payable before checking the shared cap.
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.payable_journal_id FOR UPDATE;
    SELECT recorded_at INTO STRICT response_at FROM procurement_supplier_return_response
      WHERE organization_id=NEW.organization_id AND id=NEW.response_id FOR UPDATE;
    SELECT * INTO STRICT src FROM finance_supplier_credit_note_source WHERE organization_id=NEW.organization_id
      AND response_id=NEW.response_id AND payable_journal_id=NEW.payable_journal_id;
    SELECT coalesce(sum(gross_amount),0) INTO prior_gross FROM finance_supplier_credit_note_intake
      WHERE organization_id=NEW.organization_id AND payable_journal_id=NEW.payable_journal_id;
    IF NEW.supplier_organization_id<>src.supplier_organization_id OR NEW.currency<>src.currency
        OR NEW.recorded_at<response_at OR NEW.quantity>src.remaining_quantity
        OR prior_gross+NEW.net_amount+NEW.tax_amount>src.invoice_gross
    THEN RAISE EXCEPTION 'Supplier credit note exceeds exact original posted invoice or promised quantity' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_note_intake_guard BEFORE INSERT ON finance_supplier_credit_note_intake
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_credit_note_intake();
CREATE TRIGGER supplier_credit_note_intake_immutable BEFORE UPDATE OR DELETE ON finance_supplier_credit_note_intake
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_credit_note_intake_no_truncate BEFORE TRUNCATE ON finance_supplier_credit_note_intake
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
