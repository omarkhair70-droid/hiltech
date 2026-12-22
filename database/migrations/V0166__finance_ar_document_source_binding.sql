CREATE TABLE finance_ar_document_source_binding (
    evidence_id uuid PRIMARY KEY REFERENCES evidence(id) ON DELETE RESTRICT,
    source_sha256 char(64) NOT NULL CHECK (source_sha256 ~ '^[0-9a-f]{64}$')
);

CREATE TRIGGER finance_ar_document_source_binding_immutable
    BEFORE UPDATE OR DELETE ON finance_ar_document_source_binding
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
