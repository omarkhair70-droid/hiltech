-- V0161: independent stocktake posting requires the exact reviewed source.
-- The generic settlement trigger and V0159 source/account/period guard remain in force.
CREATE FUNCTION finance_stocktake_posting_eligible(
 org_id uuid, proposal_id_arg uuid, approval_id uuid, poster_id uuid, period_id_arg uuid, at_time timestamptz
) RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT EXISTS(
  SELECT 1 FROM finance_stocktake_posting_proposal_current p
  JOIN approval_request a ON a.organization_id=p.organization_id AND a.id=approval_id
  JOIN approval_decision d ON d.approval_request_id=a.id AND d.subject_version=a.subject_version
  JOIN approval_policy_version v ON v.organization_id=a.organization_id AND v.policy_key=a.policy_key AND v.version_number=a.policy_version
  JOIN finance_gl_period per ON per.organization_id=p.organization_id AND per.id=p.period_id
  WHERE p.organization_id=org_id AND p.id=proposal_id_arg AND p.period_id=period_id_arg
   AND per.state='OPEN' AND (at_time AT TIME ZONE 'UTC')::date BETWEEN per.date_start AND per.date_end
   AND a.subject_type='FINANCE_STOCKTAKE_POSTING' AND a.subject_id=p.id AND a.subject_version=p.subject_version
   AND a.policy_key=p.policy_key AND a.policy_version=p.policy_version AND a.requester_user_id=p.prepared_by_user_id
   AND a.state='APPROVED' AND a.completed_at>=p.created_at AND a.completed_at<=at_time
   AND d.decision='APPROVE' AND d.decided_at>=p.created_at AND d.decided_at<=a.completed_at
   AND p.prepared_by_user_id<>poster_id AND d.actor_user_id<>poster_id AND d.actor_user_id<>p.prepared_by_user_id
   AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE'
   AND v.effective_from<=at_time AND (v.effective_to IS NULL OR v.effective_to>at_time)
   AND EXISTS(SELECT 1 FROM organization_membership m JOIN user_identity u ON u.id=m.user_identity_id
    WHERE m.organization_id=p.organization_id AND u.id=poster_id AND u.status='ACTIVE' AND m.state='ACTIVE'
     AND m.valid_from<=at_time AND (m.valid_until IS NULL OR m.valid_until>at_time))
   AND (p.delta_quantity<0 OR EXISTS(
    SELECT 1 FROM finance_stocktake_review_delivery r JOIN evidence e ON e.id=r.evidence_id AND e.organization_id=r.organization_id
    WHERE r.approval_request_id=a.id AND r.reviewer_user_id=d.actor_user_id AND r.organization_id=p.organization_id
     AND r.proposal_id=p.id AND r.subject_version=p.subject_version AND r.evidence_id=p.evidence_id
     AND r.evidence_sha256=p.evidence_sha256 AND r.delivered_at>=a.created_at AND r.delivered_at<=d.decided_at
     AND e.captured_by_user_id=p.prepared_by_user_id AND e.target_type='FINANCE_STOCKTAKE_VALUATION'
     AND e.target_id=p.adjustment_id AND e.evidence_type_code='FINANCE_STOCKTAKE_VALUATION'
     AND e.evidence_requirement_key='FINANCE_STOCKTAKE_VALUATION_BINARY' AND e.size_bytes BETWEEN 1 AND 10485760
     AND ((e.security_scan_class='SIGNED_DOCUMENT' AND e.content_type='application/pdf')
      OR (e.security_scan_class='NATIVE_MEDIA' AND e.content_type IN('image/png','image/jpeg')))))
 )
$$;
CREATE FUNCTION finance_stocktake_independent_posting_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.source_type='STOCKTAKE_ADJUSTMENT' AND NOT finance_stocktake_posting_eligible(
   NEW.organization_id,NEW.source_id,NEW.source_approval_id,NEW.posted_by_user_id,NEW.period_id,NEW.posted_at)
 THEN RAISE EXCEPTION 'Exact independent stocktake approval and surplus proof delivery required' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER finance_stocktake_independent_posting_guard BEFORE INSERT ON finance_settlement_gl_journal
 FOR EACH ROW EXECUTE FUNCTION finance_stocktake_independent_posting_guard();
