-- Exact restricted valuation bytes delivered to an independently assigned stocktake reviewer.
-- Delivery does not imply a human read the document or approved it.
CREATE TABLE finance_stocktake_review_delivery (
 approval_request_id uuid NOT NULL REFERENCES approval_request(id) ON DELETE RESTRICT,
 reviewer_user_id uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
 organization_id uuid NOT NULL REFERENCES organization(id) ON DELETE RESTRICT,
 proposal_id uuid NOT NULL REFERENCES finance_stocktake_posting_proposal(id) ON DELETE RESTRICT,
 subject_version bigint NOT NULL CHECK(subject_version>0),
 evidence_id uuid NOT NULL REFERENCES evidence(id) ON DELETE RESTRICT,
 evidence_sha256 char(64) NOT NULL CHECK(evidence_sha256 ~ '^[0-9a-f]{64}$'),
 delivered_at timestamptz NOT NULL,
 PRIMARY KEY(approval_request_id,reviewer_user_id)
);
CREATE FUNCTION finance_stocktake_review_delivery_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NOT EXISTS(SELECT 1 FROM approval_request a
 JOIN finance_stocktake_posting_proposal_current p ON p.organization_id=a.organization_id AND p.id=a.subject_id
 JOIN organization_membership m ON m.organization_id=a.organization_id AND m.user_identity_id=NEW.reviewer_user_id
 JOIN user_identity u ON u.id=m.user_identity_id
 WHERE a.id=NEW.approval_request_id AND a.organization_id=NEW.organization_id
 AND a.subject_type='FINANCE_STOCKTAKE_POSTING' AND a.state='PENDING' AND p.delta_quantity>0
 AND a.subject_id=NEW.proposal_id AND a.subject_version=NEW.subject_version AND a.subject_version=p.subject_version
 AND a.policy_key=p.policy_key AND a.policy_version=p.policy_version
 AND a.requester_user_id=p.prepared_by_user_id AND a.requester_user_id<>NEW.reviewer_user_id
 AND p.evidence_id=NEW.evidence_id AND p.evidence_sha256=NEW.evidence_sha256 AND a.created_at<=NEW.delivered_at
 AND m.state='ACTIVE' AND u.status='ACTIVE' AND m.valid_from<=NEW.delivered_at
 AND (m.valid_until IS NULL OR m.valid_until>NEW.delivered_at))
 THEN RAISE EXCEPTION 'Stocktake valuation delivery must match a pending independent surplus review' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stocktake_review_delivery_guard BEFORE INSERT ON finance_stocktake_review_delivery
 FOR EACH ROW EXECUTE FUNCTION finance_stocktake_review_delivery_guard();
CREATE TRIGGER finance_stocktake_review_delivery_immutable BEFORE UPDATE OR DELETE ON finance_stocktake_review_delivery
 FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_stocktake_review_delivery_no_truncate BEFORE TRUNCATE ON finance_stocktake_review_delivery
 FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
