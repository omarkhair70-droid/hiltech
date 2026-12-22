ALTER TABLE finance_supplier_credit_note_review
    ADD COLUMN evidence_id uuid REFERENCES evidence(id),
    ADD COLUMN evidence_sha256 char(64),
    ADD CHECK ((evidence_id IS NULL)=(evidence_sha256 IS NULL)),
    ADD CHECK (evidence_sha256 ~ '^[a-f0-9]{64}$');

CREATE VIEW finance_supplier_credit_note_ready_proof AS
SELECT n.id AS note_id,n.organization_id,e.id AS evidence_id,e.sha256,e.size_bytes,e.object_key_ref,e.finalized_at
FROM finance_supplier_credit_note_intake n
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

CREATE FUNCTION guard_supplier_credit_note_proof() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS(SELECT 1 FROM finance_supplier_credit_note_ready_proof p
        WHERE p.note_id=NEW.credit_note_id AND p.organization_id=NEW.organization_id
          AND p.evidence_id=NEW.evidence_id AND p.sha256=NEW.evidence_sha256 AND p.finalized_at<=NEW.prepared_at)
    THEN RAISE EXCEPTION 'An exact verified private credit note PDF is required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_note_review_proof_guard BEFORE INSERT ON finance_supplier_credit_note_review
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_credit_note_proof();

CREATE TABLE finance_supplier_credit_review_page (
    approval_request_id uuid NOT NULL REFERENCES approval_request(id),
    reviewer_id uuid NOT NULL REFERENCES user_identity(id),
    review_id uuid NOT NULL REFERENCES finance_supplier_credit_note_review(id),
    evidence_id uuid NOT NULL REFERENCES evidence(id),
    sha256 char(64) NOT NULL CHECK(sha256 ~ '^[a-f0-9]{64}$'),
    page_index integer NOT NULL CHECK(page_index>=0),
    page_count integer NOT NULL CHECK(page_count BETWEEN 1 AND 500 AND page_index<page_count),
    accessed_at timestamptz NOT NULL,
    PRIMARY KEY(approval_request_id,reviewer_id,page_index)
);
CREATE TRIGGER supplier_credit_review_page_immutable BEFORE UPDATE OR DELETE ON finance_supplier_credit_review_page
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE FUNCTION guard_supplier_credit_review_page() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS(
        SELECT 1 FROM finance_supplier_credit_note_review r
        JOIN approval_request p ON p.organization_id=r.organization_id AND p.subject_id=r.id
            AND p.subject_type='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW' AND p.subject_version=r.subject_version
            AND p.policy_key='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW' AND p.policy_version=r.policy_version
        JOIN approval_assignment a ON a.approval_request_id=p.id AND a.principal_user_id=NEW.reviewer_id
        JOIN finance_supplier_credit_note_ready_proof e ON e.organization_id=r.organization_id
            AND e.note_id=r.credit_note_id AND e.evidence_id=r.evidence_id AND e.sha256=r.evidence_sha256
        WHERE p.id=NEW.approval_request_id AND p.state='PENDING' AND a.state='ASSIGNED'
          AND r.id=NEW.review_id AND p.requester_user_id<>NEW.reviewer_id AND e.evidence_id=NEW.evidence_id AND e.sha256=NEW.sha256
    ) THEN RAISE EXCEPTION 'Current assigned credit-document review required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_review_page_guard BEFORE INSERT ON finance_supplier_credit_review_page
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_credit_review_page();

CREATE FUNCTION supplier_credit_document_seen(p_approval uuid,p_reviewer uuid,p_evidence uuid,p_sha char(64))
RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT count(*)>0 AND min(page_count)=max(page_count) AND count(*)=max(page_count)
 FROM finance_supplier_credit_review_page
 WHERE approval_request_id=p_approval AND reviewer_id=p_reviewer AND evidence_id=p_evidence AND sha256=p_sha;
$$;
