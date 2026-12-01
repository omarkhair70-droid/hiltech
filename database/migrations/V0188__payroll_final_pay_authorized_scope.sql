-- Pin the approved per-employee sources and the private HR document for the
-- exact offboarding version and payroll cutoff. Calculation stays in Payroll.
ALTER TABLE offboarding_case ADD UNIQUE(id,organization_id,employee_id);
CREATE TABLE payroll_final_pay_scope (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL UNIQUE,
    organization_id uuid NOT NULL,
    period_id uuid NOT NULL REFERENCES payroll_period(id),
    case_id uuid NOT NULL,
    employee_id uuid NOT NULL,
    case_version bigint NOT NULL CHECK(case_version>0),
    last_working_date date NOT NULL,
    revision bigint NOT NULL CHECK(revision>0),
    document_id uuid NOT NULL,
    document_version bigint NOT NULL CHECK(document_version>0),
    evidence_id uuid NOT NULL REFERENCES evidence(id),
    evidence_sha256 char(64) NOT NULL CHECK(evidence_sha256 ~ '^[0-9a-f]{64}$'),
    compensation_id uuid NOT NULL,
    finance_id uuid NOT NULL,
    statutory_policy_id uuid NOT NULL,
    subject_version bigint NOT NULL CHECK(subject_version>0),
    review_policy_version integer NOT NULL CHECK(review_policy_version>0),
    reviewer_binding_id uuid NOT NULL,
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE(organization_id,case_id,period_id,revision),
    FOREIGN KEY(case_id,organization_id,employee_id) REFERENCES offboarding_case(id,organization_id,employee_id),
    FOREIGN KEY(document_id,employee_id,organization_id) REFERENCES employee_document(id,employee_id,organization_id),
    FOREIGN KEY(organization_id,compensation_id) REFERENCES payroll_source_record(organization_id,id),
    FOREIGN KEY(organization_id,finance_id) REFERENCES payroll_source_record(organization_id,id),
    FOREIGN KEY(organization_id,statutory_policy_id) REFERENCES payroll_source_record(organization_id,id),
    FOREIGN KEY(reviewer_binding_id,organization_id) REFERENCES approval_authority_binding(id,organization_id)
);

CREATE FUNCTION payroll_final_pay_approved_source(org uuid, period_id uuid, src uuid, domain text, employee_id uuid)
RETURNS boolean LANGUAGE sql STABLE AS $$
SELECT EXISTS(
    SELECT 1 FROM payroll_source_record s
    JOIN approval_request a ON a.organization_id=s.organization_id AND a.subject_id=s.id AND a.subject_version=1
        AND a.subject_type='PAYROLL_SOURCE_RECORD' AND a.policy_key='PAYROLL_SOURCE_REVIEW'
        AND a.requester_user_id=s.prepared_by_user_id AND a.state='APPROVED'
    JOIN approval_decision d ON d.approval_request_id=a.id AND d.decision='APPROVE'
        AND d.subject_version=1 AND d.actor_user_id<>s.prepared_by_user_id
    JOIN approval_policy_version v ON v.organization_id=a.organization_id AND v.policy_key=a.policy_key
        AND v.version_number=a.policy_version AND v.lifecycle_state IN ('ACTIVE','RETIRED')
        AND v.approval_required AND v.step_mode='SINGLE' AND v.reason_required AND v.authority_key='PAYROLL_SOURCE_REVIEWER'
        AND v.effective_from<=a.completed_at AND (v.effective_to IS NULL OR a.completed_at<v.effective_to)
    WHERE s.organization_id=org AND s.payroll_period_id=period_id AND s.id=src AND s.source_domain=domain
        AND s.employee_id IS NOT DISTINCT FROM payroll_final_pay_approved_source.employee_id
        AND NOT EXISTS(SELECT 1 FROM payroll_source_record later
            WHERE later.organization_id=s.organization_id AND later.payroll_period_id=s.payroll_period_id
              AND later.source_domain=s.source_domain AND later.employee_id IS NOT DISTINCT FROM s.employee_id AND later.revision>s.revision)
)
$$;

CREATE VIEW payroll_final_pay_document AS
SELECT d.organization_id,d.employee_id,d.id AS document_id,d.version AS document_version,e.id AS evidence_id,
    e.sha256,d.document_label,d.verified_at,d.issue_date,d.expiry_date
FROM employee_document d JOIN evidence e ON e.organization_id=d.organization_id AND e.id=d.evidence_id
    AND e.target_id=d.id AND e.target_type='EMPLOYEE_DOCUMENT'
JOIN evidence_upload_session u ON u.evidence_id=e.id
WHERE d.document_type_code='FINAL_PAY_AUTHORIZATION' AND d.verification_state='VERIFIED'
    AND d.verified_by_user_id<>e.captured_by_user_id AND d.verified_at>=e.finalized_at
    AND e.content_type='application/pdf' AND e.storage_state='READY' AND e.client_visibility_mode='INTERNAL_ONLY'
    AND e.object_key_ref IS NOT NULL AND u.state='READY' AND u.finalized_at IS NOT NULL
    AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes AND e.size_bytes>0;

CREATE FUNCTION payroll_final_pay_scope_matches(record payroll_final_pay_scope) RETURNS boolean LANGUAGE sql STABLE AS $$
SELECT EXISTS(
    SELECT 1 FROM offboarding_case c JOIN payroll_period p ON p.organization_id=c.organization_id AND p.id=record.period_id
    JOIN payroll_employee_input_snapshot ss ON ss.organization_id=c.organization_id AND ss.payroll_period_id=p.id AND ss.employee_id=c.employee_id
    JOIN payroll_final_pay_document d ON d.organization_id=c.organization_id AND d.employee_id=c.employee_id
        AND d.document_id=record.document_id AND d.document_version=record.document_version AND d.evidence_id=record.evidence_id
        AND d.sha256=record.evidence_sha256 AND d.verified_at<=record.prepared_at
    WHERE c.organization_id=record.organization_id AND c.id=record.case_id AND c.employee_id=record.employee_id
        AND c.version=record.case_version AND c.last_working_date=record.last_working_date AND c.last_working_date<=p.cutoff_date
        AND ss.employee_state IN ('OFFBOARDING','FORMER') AND p.state='INPUTS_SNAPSHOTTED'
        AND d.issue_date>=(c.started_at AT TIME ZONE 'UTC')::date
        AND (d.expiry_date IS NULL OR d.expiry_date>=p.cutoff_date)
        AND payroll_final_pay_approved_source(record.organization_id,p.id,record.compensation_id,'COMPENSATION',record.employee_id)
        AND payroll_final_pay_approved_source(record.organization_id,p.id,record.finance_id,'FINANCE',record.employee_id)
        AND payroll_final_pay_approved_source(record.organization_id,p.id,record.statutory_policy_id,'POLICY',NULL)
)
$$;

CREATE FUNCTION guard_payroll_final_pay_scope() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE previous_revision bigint;
BEGIN
    PERFORM 1 FROM payroll_period WHERE id=NEW.period_id AND organization_id=NEW.organization_id FOR UPDATE;
    PERFORM 1 FROM offboarding_case WHERE id=NEW.case_id AND organization_id=NEW.organization_id FOR UPDATE;
    SELECT coalesce(max(revision),0) INTO previous_revision FROM payroll_final_pay_scope
        WHERE organization_id=NEW.organization_id AND case_id=NEW.case_id AND period_id=NEW.period_id;
    IF NEW.revision<>previous_revision+1 OR NOT payroll_final_pay_scope_matches(NEW)
    THEN RAISE EXCEPTION 'Final pay requires exact current offboarding, verified HR PDF and independently approved payroll sources' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payroll_final_pay_scope_guard BEFORE INSERT ON payroll_final_pay_scope
    FOR EACH ROW EXECUTE FUNCTION guard_payroll_final_pay_scope();
CREATE TRIGGER payroll_final_pay_scope_immutable BEFORE UPDATE OR DELETE ON payroll_final_pay_scope
    FOR EACH ROW EXECUTE FUNCTION payroll_9a_immutable_guard();
CREATE TRIGGER payroll_final_pay_scope_no_truncate BEFORE TRUNCATE ON payroll_final_pay_scope
    FOR EACH STATEMENT EXECUTE FUNCTION payroll_9a_immutable_guard();

CREATE VIEW payroll_final_pay_scope_approved AS
SELECT s.* FROM payroll_final_pay_scope s
JOIN approval_request a ON a.organization_id=s.organization_id AND a.subject_id=s.id AND a.subject_version=s.subject_version
    AND a.subject_type='PAYROLL_FINAL_PAY_SCOPE' AND a.policy_key='PAYROLL_FINAL_PAY_SCOPE_REVIEW'
    AND a.policy_version=s.review_policy_version AND a.requester_user_id=s.prepared_by AND a.state='APPROVED'
JOIN approval_decision d ON d.approval_request_id=a.id AND d.decision='APPROVE'
    AND d.subject_version=s.subject_version AND d.actor_user_id<>s.prepared_by
JOIN approval_authority_binding b ON b.organization_id=s.organization_id AND b.id=s.reviewer_binding_id
    AND b.principal_user_id=d.actor_user_id AND b.version>=s.reviewer_binding_version
    AND b.authority_key='PAYROLL_FINAL_PAY_SCOPE_REVIEWER'
WHERE payroll_final_pay_scope_matches(s)
    AND NOT EXISTS(SELECT 1 FROM payroll_final_pay_scope later
        WHERE later.organization_id=s.organization_id AND later.case_id=s.case_id AND later.period_id=s.period_id AND later.revision>s.revision);
