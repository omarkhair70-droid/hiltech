-- Bind proof to an immutable receipt draft before any upload.
CREATE TABLE finance_financing_receipt_draft (
 id uuid PRIMARY KEY, operation_id uuid NOT NULL UNIQUE,
 organization_id uuid NOT NULL REFERENCES organization(id) ON DELETE RESTRICT,
 financing_source_id uuid NOT NULL, bank_statement_line_id uuid NOT NULL,
 amount numeric(24,6) NOT NULL CHECK(amount>0),
 currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
 prepared_by_user_id uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
 created_at timestamptz NOT NULL,
 UNIQUE(organization_id,id),
 FOREIGN KEY(organization_id,financing_source_id) REFERENCES finance_financing_source(organization_id,id) ON DELETE RESTRICT,
 FOREIGN KEY(bank_statement_line_id,organization_id) REFERENCES finance_bank_statement_intake_line(id,organization_id) ON DELETE RESTRICT
);
CREATE TRIGGER finance_financing_receipt_draft_immutable BEFORE UPDATE OR DELETE ON finance_financing_receipt_draft
 FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
