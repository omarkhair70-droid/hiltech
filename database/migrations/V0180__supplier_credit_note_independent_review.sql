-- Document review only. Approval never alters AP or GL.
ALTER TABLE finance_supplier_credit_note_intake ADD UNIQUE(id,organization_id);
CREATE TABLE finance_supplier_credit_note_review (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    credit_note_id uuid NOT NULL UNIQUE,
    payable_fingerprint char(64) NOT NULL CHECK(payable_fingerprint ~ '^[a-f0-9]{64}$'),
    subject_version bigint NOT NULL CHECK(subject_version>0),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL,
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    FOREIGN KEY(credit_note_id,organization_id) REFERENCES finance_supplier_credit_note_intake(id,organization_id),
    FOREIGN KEY(reviewer_binding_id,organization_id) REFERENCES approval_authority_binding(id,organization_id)
);
CREATE FUNCTION guard_supplier_credit_note_review() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE n finance_supplier_credit_note_intake;
BEGIN
    SELECT * INTO STRICT n FROM finance_supplier_credit_note_intake WHERE id=NEW.credit_note_id AND organization_id=NEW.organization_id;
    PERFORM 1 FROM finance_ap_posted_journal WHERE id=n.payable_journal_id AND organization_id=n.organization_id FOR UPDATE;
    IF NEW.prepared_by<>n.recorded_by OR NEW.prepared_at<n.recorded_at OR NOT EXISTS (
        SELECT 1 FROM finance_supplier_credit_note_source s JOIN finance_ap_posted_journal j
          ON j.organization_id=s.organization_id AND j.id=s.payable_journal_id
        WHERE s.organization_id=n.organization_id AND s.response_id=n.response_id AND s.payable_journal_id=n.payable_journal_id
          AND s.currency=n.currency AND j.ledger_fingerprint_sha256=NEW.payable_fingerprint
    ) THEN RAISE EXCEPTION 'Exact current credit note and original payable required' USING ERRCODE='23514'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM approval_policy_version p JOIN approval_authority_binding b ON b.organization_id=p.organization_id AND b.authority_key=p.authority_key
        WHERE p.organization_id=NEW.organization_id AND p.policy_key='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEW'
          AND p.version_number=NEW.policy_version AND p.lifecycle_state='ACTIVE' AND p.approval_required AND p.step_mode='SINGLE'
          AND p.authority_key='FINANCE_SUPPLIER_CREDIT_NOTE_REVIEWER' AND p.effective_from<=NEW.prepared_at
          AND (p.effective_to IS NULL OR p.effective_to>NEW.prepared_at)
          AND b.id=NEW.reviewer_binding_id AND b.version=NEW.reviewer_binding_version AND b.active AND b.principal_type='USER'
          AND b.principal_user_id<>NEW.prepared_by AND b.effective_from<=NEW.prepared_at
          AND (b.effective_to IS NULL OR b.effective_to>NEW.prepared_at)
    ) THEN RAISE EXCEPTION 'Independent credit note reviewer required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER supplier_credit_note_review_guard BEFORE INSERT ON finance_supplier_credit_note_review
    FOR EACH ROW EXECUTE FUNCTION guard_supplier_credit_note_review();
CREATE TRIGGER supplier_credit_note_review_immutable BEFORE UPDATE OR DELETE ON finance_supplier_credit_note_review
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER supplier_credit_note_review_no_truncate BEFORE TRUNCATE ON finance_supplier_credit_note_review
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
