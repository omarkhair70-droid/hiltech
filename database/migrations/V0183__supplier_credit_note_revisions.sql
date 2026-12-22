ALTER TABLE finance_supplier_credit_note_intake
    ADD COLUMN revises_id uuid UNIQUE,
    ADD COLUMN revision_reason varchar(500),
    ADD FOREIGN KEY(revises_id,organization_id) REFERENCES finance_supplier_credit_note_intake(id,organization_id),
    ADD CHECK(revises_id IS DISTINCT FROM id),
    ADD CHECK ((revises_id IS NULL)=(revision_reason IS NULL)),
    ADD CHECK (revision_reason IS NULL OR length(btrim(revision_reason))>0);

DROP INDEX supplier_credit_document_line;
CREATE INDEX supplier_credit_document_line_history ON finance_supplier_credit_note_intake(
    organization_id,supplier_organization_id,lower(btrim(credit_note_reference)),lower(btrim(credit_note_line_reference)));

CREATE VIEW finance_supplier_credit_note_current AS
SELECT n.* FROM finance_supplier_credit_note_intake n
WHERE NOT EXISTS (
    SELECT 1 FROM finance_supplier_credit_note_intake x WHERE x.organization_id=n.organization_id AND x.revises_id=n.id
);

CREATE VIEW finance_supplier_credit_note_revisable AS
SELECT n.organization_id,n.id,n.recorded_by,n.response_id,n.payable_journal_id
FROM finance_supplier_credit_note_current n
LEFT JOIN finance_supplier_credit_note_review r ON r.organization_id=n.organization_id AND r.credit_note_id=n.id
LEFT JOIN approval_request a ON a.organization_id=r.organization_id AND a.subject_id=r.id
    AND a.subject_type='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW' AND a.policy_key='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW'
    AND a.subject_version=r.subject_version AND a.policy_version=r.policy_version
WHERE NOT EXISTS(SELECT 1 FROM finance_supplier_credit_posted p WHERE p.organization_id=n.organization_id AND p.note_id=n.id)
    AND (r.id IS NULL OR a.state IN ('REJECTED','CANCELLED','SUPERSEDED','CHANGE_REQUESTED') OR
        (r.evidence_id IS NULL AND a.state IN ('PENDING','APPROVED')));

CREATE OR REPLACE FUNCTION guard_supplier_credit_note_intake() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE src finance_supplier_credit_note_source;
        prior finance_supplier_credit_note_intake;
        prior_gross numeric;
        response_at timestamptz;
        used_quantity numeric;
BEGIN
    -- Serialize the document key even when two different purchase invoices
    -- refer to the same supplier note line. The original payable lock also
    -- protects quantity caps and the decision to allow a successor.
    PERFORM pg_advisory_xact_lock(hashtextextended(concat_ws('|','FINANCE_SUPPLIER_CREDIT_LINE',NEW.organization_id,
        NEW.supplier_organization_id,lower(btrim(NEW.credit_note_reference)),lower(btrim(NEW.credit_note_line_reference))),0));
    PERFORM 1 FROM finance_ap_posted_journal WHERE organization_id=NEW.organization_id AND id=NEW.payable_journal_id FOR UPDATE;
    SELECT recorded_at INTO STRICT response_at FROM procurement_supplier_return_response
        WHERE organization_id=NEW.organization_id AND id=NEW.response_id FOR UPDATE;
    SELECT * INTO STRICT src FROM finance_supplier_credit_note_source WHERE organization_id=NEW.organization_id
        AND response_id=NEW.response_id AND payable_journal_id=NEW.payable_journal_id;
    IF NEW.revises_id IS NOT NULL THEN
        SELECT * INTO prior FROM finance_supplier_credit_note_intake WHERE organization_id=NEW.organization_id AND id=NEW.revises_id
            AND response_id=NEW.response_id AND payable_journal_id=NEW.payable_journal_id
            AND recorded_by=NEW.recorded_by AND recorded_at<=NEW.recorded_at FOR UPDATE;
        IF NOT FOUND OR NOT EXISTS (SELECT 1 FROM finance_supplier_credit_note_revisable v
            WHERE v.organization_id=NEW.organization_id AND v.id=NEW.revises_id)
        THEN RAISE EXCEPTION 'Only the current author may correct an unposted eligible credit note' USING ERRCODE='23514'; END IF;
    END IF;
    IF EXISTS(SELECT 1 FROM finance_supplier_credit_note_current x WHERE x.organization_id=NEW.organization_id
        AND x.supplier_organization_id=NEW.supplier_organization_id AND x.id IS DISTINCT FROM NEW.revises_id
        AND lower(btrim(x.credit_note_reference))=lower(btrim(NEW.credit_note_reference))
        AND lower(btrim(x.credit_note_line_reference))=lower(btrim(NEW.credit_note_line_reference)))
    THEN RAISE EXCEPTION 'Supplier credit line already exists on a current document' USING ERRCODE='23505'; END IF;
    SELECT coalesce(sum(n.gross_amount),0),coalesce(sum(n.quantity) FILTER(WHERE n.response_id=NEW.response_id),0)
        INTO prior_gross,used_quantity
    FROM finance_supplier_credit_note_current n
    WHERE n.organization_id=NEW.organization_id AND n.payable_journal_id=NEW.payable_journal_id
      AND n.id IS DISTINCT FROM NEW.revises_id;
    IF NEW.supplier_organization_id<>src.supplier_organization_id OR NEW.currency<>src.currency
        OR NEW.recorded_at<response_at OR used_quantity+NEW.quantity>src.promised_quantity
        OR prior_gross+NEW.net_amount+NEW.tax_amount>src.invoice_gross
    THEN RAISE EXCEPTION 'Supplier credit exceeds original posted invoice or promised quantity' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_supplier_credit_note_proof() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal j JOIN finance_supplier_credit_note_intake n
        ON j.organization_id=n.organization_id AND j.id=n.payable_journal_id
        WHERE n.organization_id=NEW.organization_id AND n.id=NEW.credit_note_id FOR UPDATE OF j;
    IF NOT EXISTS(SELECT 1 FROM finance_supplier_credit_note_ready_proof p
        WHERE p.note_id=NEW.credit_note_id AND p.organization_id=NEW.organization_id
          AND p.evidence_id=NEW.evidence_id AND p.sha256=NEW.evidence_sha256 AND p.finalized_at<=NEW.prepared_at)
    THEN RAISE EXCEPTION 'An exact verified private credit note PDF is required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE VIEW finance_supplier_credit_note_source AS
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
LEFT JOIN LATERAL (SELECT sum(n.quantity) AS quantity FROM finance_supplier_credit_note_current n
    WHERE n.organization_id=r.organization_id AND n.response_id=r.id) q ON true
WHERE r.response_kind='CREDIT_PROMISED' AND j.currency=i.currency
  AND NOT EXISTS(SELECT 1 FROM finance_ap_journal_reversal v WHERE v.organization_id=j.organization_id AND v.original_journal_id=j.id)
  AND NOT EXISTS(SELECT 1 FROM finance_payable_candidate other JOIN finance_ap_posted_journal oj
      ON oj.organization_id=other.organization_id AND oj.payable_candidate_id=other.id
      WHERE other.organization_id=p.organization_id AND other.purchase_order_id=p.id AND oj.id<>j.id)
  AND EXISTS(SELECT 1 FROM stock_movement m JOIN finance_stock_ap_acquisition_basis a
      ON a.organization_id=m.organization_id AND a.movement_id=m.id AND a.journal_id=j.id
      WHERE m.organization_id=c.organization_id AND m.receiving_line_id=c.receiving_line_id);

CREATE OR REPLACE VIEW finance_supplier_credit_note_ready_proof AS
SELECT n.id AS note_id,n.organization_id,e.id AS evidence_id,e.sha256,e.size_bytes,e.object_key_ref,e.finalized_at
FROM finance_supplier_credit_note_current n
JOIN finance_ap_posted_journal j ON j.organization_id=n.organization_id AND j.id=n.payable_journal_id
JOIN evidence e ON e.organization_id=n.organization_id AND e.target_id=n.id AND e.captured_by_user_id=n.recorded_by
JOIN evidence_upload_session u ON u.evidence_id=e.id
JOIN finance_ar_document_source_binding bind ON bind.evidence_id=e.id AND bind.source_sha256=j.ledger_fingerprint_sha256
WHERE e.target_type='FINANCE_SUPPLIER_CREDIT_NOTE_PDF' AND e.evidence_type_code=e.target_type
    AND e.evidence_requirement_key=e.target_type AND e.content_type='application/pdf' AND e.security_scan_class='SIGNED_DOCUMENT'
    AND e.classification_code='HIGHLY_RESTRICTED' AND e.client_visibility_mode='INTERNAL_ONLY'
    AND e.storage_state='READY' AND u.state='READY' AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
    AND e.object_key_ref IS NOT NULL AND e.size_bytes BETWEEN 1 AND 16777216
    AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
    AND e.supersedes_evidence_id IS NULL;
