-- Asset register facts at their accounting period. Capitalization binds
-- previously posted balances; later treatments move the subledger in their own
-- posting period.
CREATE VIEW finance_asset_register_movement AS
SELECT h.organization_id,h.asset_id,h.id AS record_id,
    CASE WHEN h.action='CAPITALIZE' THEN coalesce(ap.fiscal_period_id,opening.period_id) ELSE h.period_id END AS period_id,
    b.cost_account_id,b.contra_account_id,h.currency,
    CASE h.action
        WHEN 'CAPITALIZE' THEN h.gross_amount
        WHEN 'DERECOGNIZE' THEN -h.gross_amount
        WHEN 'SALE_RETIREMENT' THEN -h.gross_amount
        ELSE 0
    END AS gross_delta,
    CASE h.action
        WHEN 'CAPITALIZE' THEN h.accumulated_amount
        WHEN 'DEPRECIATE' THEN h.depreciation_amount
        WHEN 'DEPR_REVERSAL' THEN -original.depreciation_amount
        WHEN 'DERECOGNIZE' THEN -h.accumulated_amount
        WHEN 'SALE_RETIREMENT' THEN -h.accumulated_amount
    END AS accumulated_delta
FROM finance_asset_accounting_history h
JOIN finance_asset_accounting_basis b ON b.organization_id=h.organization_id AND b.asset_id=h.asset_id
LEFT JOIN finance_asset_accounting_history original ON original.organization_id=h.organization_id
    AND original.id=h.original_depreciation_id AND original.asset_id=h.asset_id AND original.action='DEPRECIATE'
LEFT JOIN finance_ap_posted_journal ap ON h.action='CAPITALIZE' AND h.source_kind='AP'
    AND ap.organization_id=h.organization_id AND ap.id=h.source_journal_id
LEFT JOIN finance_gl_opening_journal opening ON h.action='CAPITALIZE' AND h.source_kind='OPENING'
    AND opening.organization_id=h.organization_id AND opening.id=h.source_journal_id;

CREATE TABLE finance_asset_certification_proposal (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    period_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    snapshot_sha256 char(64) NOT NULL CHECK (snapshot_sha256 ~ '^[a-f0-9]{64}$'),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    policy_version integer NOT NULL CHECK (policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK (reviewer_binding_version>0),
    UNIQUE(organization_id,period_id,snapshot_sha256,policy_version,reviewer_binding_id,reviewer_binding_version),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id)
);
CREATE INDEX finance_asset_certification_period
    ON finance_asset_certification_proposal(organization_id,period_id,prepared_at DESC,id);

CREATE TRIGGER finance_asset_certification_immutable BEFORE UPDATE OR DELETE ON finance_asset_certification_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_asset_certification_no_truncate BEFORE TRUNCATE ON finance_asset_certification_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
