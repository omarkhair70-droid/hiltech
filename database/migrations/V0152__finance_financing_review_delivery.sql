-- The exact restricted document bytes were verified and served to the assigned reviewer.
-- Delivery is not a decision and does not assert that a human read the document.
CREATE TABLE finance_financing_review_delivery (
 approval_request_id uuid NOT NULL REFERENCES approval_request(id) ON DELETE RESTRICT,
 reviewer_user_id uuid NOT NULL REFERENCES user_identity(id) ON DELETE RESTRICT,
 organization_id uuid NOT NULL REFERENCES organization(id) ON DELETE RESTRICT,
 proposal_id uuid NOT NULL,
 subject_version bigint NOT NULL CHECK(subject_version>0),
 evidence_id uuid NOT NULL REFERENCES evidence(id) ON DELETE RESTRICT,
 evidence_sha256 char(64) NOT NULL CHECK(evidence_sha256 ~ '^[a-f0-9]{64}$'),
 delivered_at timestamptz NOT NULL,
 PRIMARY KEY(approval_request_id,reviewer_user_id),
 FOREIGN KEY(organization_id,proposal_id) REFERENCES finance_financing_receipt_proposal(organization_id,id) ON DELETE RESTRICT
);
CREATE FUNCTION finance_financing_review_delivery_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NOT EXISTS(SELECT 1 FROM approval_request a
   JOIN finance_financing_receipt_proposal p ON p.organization_id=a.organization_id AND p.id=a.subject_id
   WHERE a.id=NEW.approval_request_id AND a.organization_id=NEW.organization_id
     AND a.subject_type='FINANCE_FINANCING_RECEIPT' AND a.state='PENDING'
     AND a.subject_id=NEW.proposal_id AND a.subject_version=NEW.subject_version
     AND a.subject_version=p.review_version AND a.policy_key=p.policy_key
     AND a.requester_user_id=p.prepared_by_user_id AND a.requester_user_id<>NEW.reviewer_user_id
     AND p.evidence_id=NEW.evidence_id AND p.evidence_sha256=NEW.evidence_sha256
     AND a.created_at<=NEW.delivered_at)
 THEN RAISE EXCEPTION 'Financing review delivery must match a pending independent source' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_financing_review_delivery_guard BEFORE INSERT ON finance_financing_review_delivery
 FOR EACH ROW EXECUTE FUNCTION finance_financing_review_delivery_guard();
CREATE TRIGGER finance_financing_review_delivery_immutable BEFORE UPDATE OR DELETE ON finance_financing_review_delivery
 FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
