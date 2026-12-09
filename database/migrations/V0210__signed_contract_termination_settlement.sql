-- A termination records an independently reviewed signed agreement after
-- the project's work and recognized receivables are accounted for. The event
-- leaves the signed award and previously issued accounting records intact.
CREATE VIEW finance_contract_termination_scope AS
SELECT a.organization_id,a.opportunity_id,a.project_id,a.contract_id,a.currency,c.contract_code,
       c.effective_date,c.end_date,c.signed_evidence_id,e.sha256 AS signed_sha256
FROM commercial_finance_award_source a
JOIN commercial_contract c ON c.organization_id=a.organization_id AND c.id=a.contract_id
JOIN evidence e ON e.organization_id=a.organization_id AND e.id=c.signed_evidence_id
WHERE c.state='SIGNED' AND c.effective_date IS NOT NULL
    AND service_delivery_evidence_current(a.organization_id,a.project_id,e.id,e.sha256);

CREATE TABLE finance_contract_termination_proposal (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    opportunity_id uuid NOT NULL,
    contract_id uuid NOT NULL,
    effective_on date NOT NULL,
    agreement_evidence_id uuid NOT NULL REFERENCES evidence(id),
    agreement_sha256 char(64) NOT NULL CHECK(agreement_sha256 ~ '^[a-f0-9]{64}$'),
    award_sha256 char(64) NOT NULL CHECK(award_sha256 ~ '^[a-f0-9]{64}$'),
    scope_sha256 char(64) NOT NULL CHECK(scope_sha256 ~ '^[a-f0-9]{64}$'),
    treatment text NOT NULL CHECK(treatment IN ('NO_FINANCIAL_EFFECT','SETTLED_BY_INVOICE')),
    final_invoice_id uuid REFERENCES finance_ar_issued_invoice(id),
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    FOREIGN KEY(contract_id,organization_id,opportunity_id) REFERENCES commercial_contract(id,organization_id,opportunity_id),
    UNIQUE(id,organization_id,contract_id),
    CHECK((treatment='SETTLED_BY_INVOICE')=(final_invoice_id IS NOT NULL))
);
CREATE INDEX finance_contract_termination_proposal_op ON finance_contract_termination_proposal(organization_id,opportunity_id,prepared_at DESC);
CREATE TABLE finance_contract_termination (
    proposal_id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    contract_id uuid NOT NULL UNIQUE,
    operation_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    recorded_at timestamptz NOT NULL,
    recorded_by uuid NOT NULL REFERENCES user_identity(id),
    FOREIGN KEY(proposal_id,organization_id,contract_id) REFERENCES finance_contract_termination_proposal(id,organization_id,contract_id)
);

CREATE VIEW finance_contract_termination_invoice AS
SELECT d.organization_id,d.opportunity_id,d.project_id,d.signed_contract_id,d.id AS candidate_id,
    i.id AS invoice_id,i.invoice_number,i.gross_amount,i.currency,
    j.id AS journal_id,r.allocated_amount,r.outstanding_amount,r.reversed,
    coalesce(j.id IS NOT NULL AND r.journal_id IS NOT NULL AND NOT r.reversed
       AND r.gross_amount=i.gross_amount AND r.allocated_amount=i.gross_amount AND r.outstanding_amount=0,false) AS fully_settled
FROM finance_ar_invoice_candidate d
LEFT JOIN finance_ar_issued_invoice i ON i.organization_id=d.organization_id AND i.candidate_id=d.id AND i.currency=d.currency
LEFT JOIN finance_ar_posted_journal j ON j.organization_id=i.organization_id AND j.issued_invoice_id=i.id AND j.currency=i.currency
LEFT JOIN finance_ap_ar_source_balance r ON r.organization_id=j.organization_id AND r.journal_id=j.id
    AND r.source_kind='AR' AND r.currency=j.currency;

CREATE FUNCTION finance_termination_scope_sha256(s finance_contract_termination_scope) RETURNS text
LANGUAGE sql STABLE STRICT AS $$
 SELECT encode(sha256(convert_to(concat_ws('|',s.organization_id,s.opportunity_id,s.project_id,s.contract_id,s.currency,
    s.effective_date,s.end_date,s.signed_evidence_id,s.signed_sha256,
    (SELECT string_agg(concat_ws(':',w.id,w.lifecycle_state,w.version),',' ORDER BY w.id)
        FROM work_order w WHERE w.project_id=s.project_id),
    (SELECT string_agg(concat_ws(':',x.candidate_id,x.invoice_id,x.gross_amount,x.currency,x.journal_id,
        x.allocated_amount,x.outstanding_amount,x.reversed,x.fully_settled),',' ORDER BY x.candidate_id)
        FROM finance_contract_termination_invoice x WHERE x.organization_id=s.organization_id
            AND x.signed_contract_id=s.contract_id AND x.project_id=s.project_id)
 ),'UTF8')),'hex')
$$;

CREATE FUNCTION finance_termination_proposal_current(p finance_contract_termination_proposal) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT EXISTS (
    SELECT 1 FROM finance_contract_termination_scope s
    JOIN evidence e ON e.id=p.agreement_evidence_id AND e.organization_id=s.organization_id
       AND e.target_id=s.opportunity_id AND e.target_type='FINANCE_CONTRACT_TERMINATION'
    JOIN evidence_upload_session u ON u.evidence_id=e.id
    JOIN finance_ar_document_source_binding b ON b.evidence_id=e.id
    WHERE s.organization_id=p.organization_id AND s.opportunity_id=p.opportunity_id AND s.contract_id=p.contract_id
      AND p.effective_on>=s.effective_date AND (s.end_date IS NULL OR p.effective_on<=s.end_date)
      AND p.scope_sha256=finance_termination_scope_sha256(s)
      AND e.evidence_type_code='FINANCE_CONTRACT_TERMINATION' AND e.classification_code='HIGHLY_RESTRICTED'
      AND e.client_visibility_mode='INTERNAL_ONLY' AND e.security_scan_class='SIGNED_DOCUMENT'
      AND e.storage_state='READY' AND u.state='READY' AND e.content_type='application/pdf'
      AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL AND e.object_key_ref IS NOT NULL
      AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes AND e.sha256=p.agreement_sha256
      AND b.source_sha256=p.award_sha256
      AND NOT EXISTS (SELECT 1 FROM work_order w WHERE w.project_id=s.project_id
        AND w.lifecycle_state NOT IN ('ACCEPTED','CLOSED','CANCELLED'))
      AND NOT EXISTS (SELECT 1 FROM finance_contract_termination_invoice x
        WHERE x.organization_id=s.organization_id AND x.signed_contract_id=s.contract_id AND NOT x.fully_settled)
      AND (p.final_invoice_id IS NULL OR EXISTS (
        SELECT 1 FROM finance_contract_termination_invoice x WHERE x.organization_id=s.organization_id
           AND x.signed_contract_id=s.contract_id AND x.project_id=s.project_id AND x.invoice_id=p.final_invoice_id
           AND x.fully_settled))
 )
$$;

CREATE FUNCTION guard_finance_contract_termination() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_contract_termination_proposal;
BEGIN
    SELECT * INTO STRICT p FROM finance_contract_termination_proposal WHERE id=NEW.proposal_id
        AND organization_id=NEW.organization_id;
    PERFORM 1 FROM commercial_opportunity WHERE organization_id=p.organization_id AND id=p.opportunity_id FOR UPDATE;
    PERFORM 1 FROM project target JOIN commercial_project_handoff h ON h.project_id=target.id
        WHERE h.organization_id=p.organization_id AND h.contract_id=p.contract_id FOR UPDATE OF target;
    PERFORM 1 FROM work_order w JOIN commercial_project_handoff h ON h.project_id=w.project_id
        WHERE h.organization_id=p.organization_id AND h.contract_id=p.contract_id ORDER BY w.id FOR SHARE OF w;
    PERFORM 1 FROM finance_ar_posted_journal j JOIN finance_ar_issued_invoice i
        ON i.organization_id=j.organization_id AND i.id=j.issued_invoice_id
        JOIN finance_ar_invoice_candidate c ON c.organization_id=i.organization_id AND c.id=i.candidate_id
        WHERE c.organization_id=p.organization_id AND c.signed_contract_id=p.contract_id ORDER BY j.id FOR UPDATE OF j;
    IF NOT finance_termination_proposal_current(p) OR p.effective_on>(NEW.recorded_at AT TIME ZONE 'UTC')::date
        OR NEW.recorded_at<p.prepared_at OR NOT EXISTS (
        SELECT 1 FROM approval_request a
        JOIN approval_decision d ON d.approval_request_id=a.id
        JOIN approval_authority_binding b ON b.id=p.reviewer_binding_id AND b.organization_id=p.organization_id
        JOIN approval_policy_version v ON v.organization_id=p.organization_id
            AND v.policy_key=a.policy_key AND v.version_number=a.policy_version
        WHERE a.id=NEW.approval_request_id AND a.organization_id=p.organization_id
          AND a.subject_type='FINANCE_CONTRACT_TERMINATION' AND a.subject_id=p.id AND a.subject_version=1
          AND a.policy_key='FINANCE_CONTRACT_TERMINATION_REVIEW' AND a.policy_version=p.policy_version
          AND a.requester_user_id=p.prepared_by AND a.state='APPROVED' AND a.completed_at<=NEW.recorded_at
          AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id=b.principal_user_id
          AND d.actor_user_id<>p.prepared_by AND d.actor_user_id<>NEW.recorded_by AND d.decided_at<=NEW.recorded_at
          AND b.authority_key='FINANCE_CONTRACT_TERMINATION_REVIEWER' AND b.principal_type='USER'
          AND b.active AND b.version=p.reviewer_binding_version
          AND b.effective_from<=NEW.recorded_at AND (b.effective_to IS NULL OR b.effective_to>NEW.recorded_at)
          AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE' AND v.authority_key=b.authority_key
          AND v.effective_from<=NEW.recorded_at AND (v.effective_to IS NULL OR v.effective_to>NEW.recorded_at)
    ) THEN RAISE EXCEPTION 'Independent termination approval and current scoped settlement are required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_contract_termination_guard BEFORE INSERT ON finance_contract_termination
    FOR EACH ROW EXECUTE FUNCTION guard_finance_contract_termination();
CREATE TRIGGER finance_contract_termination_immutable BEFORE UPDATE OR DELETE ON finance_contract_termination
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_contract_termination_no_truncate BEFORE TRUNCATE ON finance_contract_termination
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_contract_termination_proposal_immutable BEFORE UPDATE OR DELETE ON finance_contract_termination_proposal
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER finance_contract_termination_proposal_no_truncate BEFORE TRUNCATE ON finance_contract_termination_proposal
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE FUNCTION finance_contract_billing_open(org uuid,contract uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS(SELECT 1 FROM finance_contract_termination t WHERE t.organization_id=org AND t.contract_id=contract)
$$;
CREATE FUNCTION guard_terminated_contract_billing() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE source_org uuid;
        source_contract uuid;
        source_opportunity uuid;
BEGIN
    IF TG_TABLE_NAME='finance_ar_invoice_candidate' THEN
        source_org:=NEW.organization_id;
        source_contract:=NEW.signed_contract_id;
        source_opportunity:=NEW.opportunity_id;
    ELSE
        SELECT c.organization_id,c.signed_contract_id,c.opportunity_id INTO STRICT source_org,source_contract,source_opportunity
        FROM finance_ar_invoice_candidate c WHERE c.organization_id=NEW.organization_id AND c.id=NEW.candidate_id;
    END IF;
    PERFORM 1 FROM commercial_opportunity WHERE organization_id=source_org AND id=source_opportunity FOR SHARE;
    IF NOT finance_contract_billing_open(source_org,source_contract) THEN
        RAISE EXCEPTION 'The signed contract termination closed future billing' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_ar_candidate_termination_guard BEFORE INSERT ON finance_ar_invoice_candidate
    FOR EACH ROW EXECUTE FUNCTION guard_terminated_contract_billing();
CREATE TRIGGER finance_ar_issued_invoice_termination_guard BEFORE INSERT ON finance_ar_issued_invoice
    FOR EACH ROW EXECUTE FUNCTION guard_terminated_contract_billing();
