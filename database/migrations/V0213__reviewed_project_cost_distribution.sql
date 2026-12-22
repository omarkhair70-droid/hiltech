-- New authorizations are explicit opt-in grants. Prior keys retain their scope.
ALTER TABLE operational_authority_binding DROP CONSTRAINT operational_authority_binding_authority_key_check;
ALTER TABLE operational_authority_binding ADD CONSTRAINT operational_authority_binding_authority_key_check
    CHECK (authority_key IN (
        'PROCUREMENT_BUYER',
        'PROCUREMENT_TECHNICAL_REVIEW',
        'PROCUREMENT_NEED_REQUEST',
        'PROCUREMENT_NEED_REVIEW',
        'PROCUREMENT_ORDER_ISSUE',
        'PROCUREMENT_SERVICE_ACCEPT',
        'FINANCE_SUPPLIER_REVIEW',
        'FINANCE_EMPLOYEE_REVIEW',
        'FINANCE_COMMERCIAL_REVIEW',
        'FINANCE_PAYABLE_PREPARE',
        'FINANCE_PAYABLE_POST',
        'FINANCE_RECEIVABLE_PREPARE',
        'FINANCE_RECEIVABLE_EXECUTE',
        'FINANCE_EMPLOYEE_PREPARE',
        'FINANCE_EMPLOYEE_EXECUTE',
        'FINANCE_BANK_STATEMENT_PREPARE',
        'FINANCE_BANK_STATEMENT_IMPORT',
        'FINANCE_BANK_RECONCILIATION_PREPARE',
        'FINANCE_BANK_RECONCILIATION_FINALIZE',
        'FINANCE_CASH_PREPARE',
        'FINANCE_CASH_EXECUTE',
        'FINANCE_PERIOD_CLOSE_PREPARE',
        'FINANCE_PERIOD_CLOSE_EXECUTE',
        'FINANCE_PROJECT_COST_PREPARE',
        'FINANCE_PROJECT_COST_POST',
        'FINANCE_REPORT_READ'
    ));
ALTER TABLE responsibility_administration_binding DROP CONSTRAINT responsibility_administration_binding_authority_key_check;
ALTER TABLE responsibility_administration_binding ADD CONSTRAINT responsibility_administration_binding_authority_key_check
    CHECK (authority_key IN (
        'PEOPLE_ADMIN',
        'PROJECT_ADMIN',
        'SALES_VIEW',
        'SALES_WRITE',
        'SALES_COST_VIEW',
        'SALES_RELEASE',
        'SALES_AWARD',
        'PAYROLL_READ',
        'PAYROLL_PREPARE',
        'PAYROLL_REVIEW',
        'SUPPLIER_MASTER_DATA_ADMIN',
        'APPROVAL_POLICY_ADMIN',
        'COMPANY_SETTINGS_ADMIN',
        'FINANCE_PAYROLL_PREPARE',
        'FINANCE_PAYROLL_REVIEW',
        'PROCUREMENT_BUYER',
        'PROCUREMENT_TECHNICAL_REVIEW',
        'PROCUREMENT_NEED_REQUEST',
        'PROCUREMENT_NEED_REVIEW',
        'PROCUREMENT_ORDER_ISSUE',
        'PROCUREMENT_SERVICE_ACCEPT',
        'FINANCE_SUPPLIER_REVIEW',
        'FINANCE_EMPLOYEE_REVIEW',
        'FINANCE_COMMERCIAL_REVIEW',
        'FINANCE_PAYABLE_PREPARE',
        'FINANCE_PAYABLE_POST',
        'FINANCE_RECEIVABLE_PREPARE',
        'FINANCE_RECEIVABLE_EXECUTE',
        'FINANCE_EMPLOYEE_PREPARE',
        'FINANCE_EMPLOYEE_EXECUTE',
        'FINANCE_BANK_STATEMENT_PREPARE',
        'FINANCE_BANK_STATEMENT_IMPORT',
        'FINANCE_BANK_RECONCILIATION_PREPARE',
        'FINANCE_BANK_RECONCILIATION_FINALIZE',
        'FINANCE_CASH_PREPARE',
        'FINANCE_CASH_EXECUTE',
        'FINANCE_PERIOD_CLOSE_PREPARE',
        'FINANCE_PERIOD_CLOSE_EXECUTE',
        'FINANCE_PROJECT_COST_PREPARE',
        'FINANCE_PROJECT_COST_POST',
        'FINANCE_REPORT_READ'
    ));

-- Project cost distribution identifies an exact posted expense line. It
-- changes its project attribution without duplicating the company's journal.
CREATE VIEW finance_project_cost_ledger_line AS
WITH scope AS (
    SELECT j.organization_id,j.fiscal_period_id AS period_id,'AP'::text AS family,j.id AS journal_id,j.currency,
           l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_ap_posted_journal j JOIN finance_ap_posted_journal_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.target_period_id,'AP_REVERSAL',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_ap_journal_reversal j JOIN finance_ap_journal_reversal_line l
      ON l.organization_id=j.organization_id AND l.reversal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.period_id,'SETTLEMENT',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_settlement_gl_journal j JOIN finance_settlement_gl_journal_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.period_id,'PAYROLL',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_payroll_gl_journal j JOIN finance_payroll_gl_journal_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
    UNION ALL
    SELECT j.organization_id,j.period_id,'FIXED_ASSET',j.id,j.currency,l.line_number,l.gl_account_id,l.side,l.amount
    FROM finance_asset_accounting_history j JOIN finance_asset_accounting_line l
      ON l.organization_id=j.organization_id AND l.journal_id=j.id
)
SELECT s.organization_id,s.period_id,s.family,s.journal_id,s.currency,s.line_number,
       a.id AS account_id,a.account_kind,a.account_code,s.amount,
       CASE s.side WHEN 'DEBIT' THEN 1 ELSE -1 END AS direction,
       count(d.project_id) AS direct_attributions
FROM scope s
JOIN finance_gl_account a ON a.organization_id=s.organization_id AND a.id=s.gl_account_id
LEFT JOIN finance_project_posted_contribution_line d
    ON d.organization_id=s.organization_id AND d.period_id=s.period_id
    AND d.journal_id=s.journal_id AND d.line_number=s.line_number AND d.account_id=s.gl_account_id
    AND d.direct_cost<>0
WHERE a.account_kind IN ('EXPENSE','PAYROLL_EXPENSE') AND s.amount>0 AND s.side IN ('DEBIT','CREDIT')
GROUP BY s.organization_id,s.period_id,s.family,s.journal_id,s.currency,s.line_number,a.id,a.account_kind,a.account_code,s.amount,s.side;

CREATE TABLE finance_project_cost_distribution_proposal (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    period_id uuid NOT NULL,
    source_family text NOT NULL CHECK(source_family IN ('AP','AP_REVERSAL','SETTLEMENT','PAYROLL','FIXED_ASSET')),
    journal_id uuid NOT NULL,
    line_number integer NOT NULL CHECK(line_number>0),
    account_id uuid NOT NULL,
    currency char(3) NOT NULL CHECK(currency ~ '^[A-Z]{3}$'),
    source_amount numeric(24,6) NOT NULL CHECK(source_amount>0),
    direction integer NOT NULL CHECK(direction IN (-1,1)),
    policy_reference varchar(180) NOT NULL CHECK(length(trim(policy_reference))>=4 AND policy_reference !~ '[[:cntrl:]]'),
    reason varchar(500) NOT NULL CHECK(length(trim(reason))>=8 AND reason !~ '[[:cntrl:]]'),
    corrects_id uuid,
    policy_version integer NOT NULL CHECK(policy_version>0),
    reviewer_binding_id uuid NOT NULL REFERENCES approval_authority_binding(id),
    reviewer_binding_version bigint NOT NULL CHECK(reviewer_binding_version>0),
    prepared_by uuid NOT NULL REFERENCES user_identity(id),
    prepared_at timestamptz NOT NULL,
    UNIQUE(organization_id,id),
    FOREIGN KEY(organization_id,period_id) REFERENCES finance_gl_period(organization_id,id),
    FOREIGN KEY(organization_id,account_id) REFERENCES finance_gl_account(organization_id,id)
);
CREATE INDEX finance_project_cost_distribution_source ON finance_project_cost_distribution_proposal
    (organization_id,period_id,source_family,journal_id,line_number,prepared_at);

CREATE TABLE finance_project_cost_distribution_split (
    organization_id uuid NOT NULL,
    proposal_id uuid NOT NULL,
    project_id uuid NOT NULL REFERENCES project(id),
    amount numeric(24,6) NOT NULL CHECK(amount>0),
    PRIMARY KEY(proposal_id,project_id),
    FOREIGN KEY(organization_id,proposal_id) REFERENCES finance_project_cost_distribution_proposal(organization_id,id)
);

CREATE TABLE finance_project_cost_distribution_posted (
    proposal_id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    approval_request_id uuid NOT NULL UNIQUE REFERENCES approval_request(id),
    posted_by uuid NOT NULL REFERENCES user_identity(id),
    posted_at timestamptz NOT NULL,
    UNIQUE(organization_id,proposal_id),
    FOREIGN KEY(organization_id,proposal_id) REFERENCES finance_project_cost_distribution_proposal(organization_id,id)
);
ALTER TABLE finance_project_cost_distribution_proposal ADD FOREIGN KEY(organization_id,corrects_id)
    REFERENCES finance_project_cost_distribution_posted(organization_id,proposal_id);
CREATE INDEX finance_project_cost_distribution_previous ON finance_project_cost_distribution_proposal
    (corrects_id) WHERE corrects_id IS NOT NULL;

CREATE VIEW finance_project_cost_distribution_current AS
SELECT p.* FROM finance_project_cost_distribution_proposal p JOIN finance_project_cost_distribution_posted a
  ON a.organization_id=p.organization_id AND a.proposal_id=p.id
WHERE NOT EXISTS (
    SELECT 1 FROM finance_project_cost_distribution_proposal revision
    JOIN finance_project_cost_distribution_posted applied
      ON applied.organization_id=revision.organization_id AND applied.proposal_id=revision.id
    WHERE revision.organization_id=p.organization_id AND revision.corrects_id=p.id
);

CREATE FUNCTION finance_project_cost_distribution_ready(p finance_project_cost_distribution_proposal) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT EXISTS (
    SELECT 1 FROM finance_project_cost_ledger_line l
    JOIN finance_gl_period f ON f.organization_id=l.organization_id AND f.id=l.period_id
    WHERE l.organization_id=p.organization_id AND l.period_id=p.period_id AND l.family=p.source_family
      AND l.journal_id=p.journal_id AND l.line_number=p.line_number AND l.account_id=p.account_id
      AND l.currency=p.currency AND l.amount=p.source_amount AND l.direction=p.direction AND l.direct_attributions=0
      AND f.state='OPEN' AND NOT EXISTS (
          SELECT FROM finance_gl_period_close c WHERE c.organization_id=f.organization_id AND c.period_id=f.id)
 ) AND (
    SELECT count(*)<=50 AND coalesce(sum(s.amount),0)<=p.source_amount AND
           (count(*)>0 OR p.corrects_id IS NOT NULL)
           AND coalesce(bool_and(t.organization_id=p.organization_id AND (t.currency_code IS NULL OR t.currency_code=p.currency)),true)
    FROM finance_project_cost_distribution_split s JOIN project t ON t.id=s.project_id
    WHERE s.organization_id=p.organization_id AND s.proposal_id=p.id
 ) AND p.corrects_id IS NOT DISTINCT FROM (
    SELECT active.id FROM finance_project_cost_distribution_current active
    WHERE (active.organization_id,active.period_id,active.source_family,active.journal_id,active.line_number)=
          (p.organization_id,p.period_id,p.source_family,p.journal_id,p.line_number)
 )
$$;

CREATE FUNCTION guard_finance_project_cost_distribution_split() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_project_cost_distribution_proposal WHERE organization_id=NEW.organization_id
        AND id=NEW.proposal_id FOR UPDATE;
    IF NOT EXISTS (SELECT FROM project WHERE organization_id=NEW.organization_id AND id=NEW.project_id)
       OR EXISTS (SELECT FROM approval_request WHERE organization_id=NEW.organization_id
           AND subject_type='FINANCE_PROJECT_COST_DISTRIBUTION' AND subject_id=NEW.proposal_id)
       OR EXISTS (SELECT FROM finance_project_cost_distribution_posted WHERE proposal_id=NEW.proposal_id)
    THEN RAISE EXCEPTION 'Distribution split is outside scope or already submitted' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_project_cost_distribution_split_guard BEFORE INSERT ON finance_project_cost_distribution_split
    FOR EACH ROW EXECUTE FUNCTION guard_finance_project_cost_distribution_split();

CREATE FUNCTION guard_finance_project_cost_distribution_posted() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p finance_project_cost_distribution_proposal;
BEGIN
    SELECT * INTO STRICT p FROM finance_project_cost_distribution_proposal
     WHERE organization_id=NEW.organization_id AND id=NEW.proposal_id FOR UPDATE;
    -- The fiscal period serializes changes to its source and rival allocations.
    PERFORM 1 FROM finance_gl_period WHERE organization_id=p.organization_id AND id=p.period_id FOR UPDATE;
    PERFORM 1 FROM project t JOIN finance_project_cost_distribution_split s ON s.project_id=t.id
        WHERE s.organization_id=p.organization_id AND s.proposal_id=p.id ORDER BY t.id FOR SHARE OF t;
    IF NEW.posted_at<p.prepared_at OR NOT finance_project_cost_distribution_ready(p)
       OR NOT EXISTS (
        SELECT 1 FROM approval_request a
        JOIN approval_decision d ON d.approval_request_id=a.id
        JOIN approval_authority_binding b ON b.id=p.reviewer_binding_id AND b.organization_id=p.organization_id
        JOIN approval_policy_version v ON v.organization_id=p.organization_id AND v.policy_key=a.policy_key
          AND v.version_number=a.policy_version
        WHERE a.id=NEW.approval_request_id AND a.organization_id=p.organization_id
          AND a.subject_type='FINANCE_PROJECT_COST_DISTRIBUTION' AND a.subject_id=p.id AND a.subject_version=1
          AND a.policy_key='FINANCE_PROJECT_COST_DISTRIBUTION_REVIEW' AND a.policy_version=p.policy_version
          AND a.requester_user_id=p.prepared_by AND a.state='APPROVED' AND a.completed_at<=NEW.posted_at
          AND d.decision='APPROVE' AND d.subject_version=1 AND d.actor_user_id=b.principal_user_id
          AND d.actor_user_id<>p.prepared_by AND d.actor_user_id<>NEW.posted_by AND d.decided_at<=NEW.posted_at
          AND b.authority_key='FINANCE_PROJECT_COST_DISTRIBUTION_REVIEWER' AND b.principal_type='USER'
          AND b.active AND b.version=p.reviewer_binding_version
          AND b.effective_from<=NEW.posted_at AND (b.effective_to IS NULL OR b.effective_to>NEW.posted_at)
          AND v.lifecycle_state='ACTIVE' AND v.approval_required AND v.step_mode='SINGLE' AND v.authority_key=b.authority_key
          AND v.effective_from<=NEW.posted_at AND (v.effective_to IS NULL OR v.effective_to>NEW.posted_at)
     ) THEN RAISE EXCEPTION 'Current approved project cost distribution required' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_project_cost_distribution_post_guard BEFORE INSERT ON finance_project_cost_distribution_posted
    FOR EACH ROW EXECUTE FUNCTION guard_finance_project_cost_distribution_posted();

DO $$
DECLARE name text;
BEGIN
    FOREACH name IN ARRAY ARRAY['finance_project_cost_distribution_proposal','finance_project_cost_distribution_split',
      'finance_project_cost_distribution_posted'] LOOP
        EXECUTE format('CREATE TRIGGER distribution_immutable BEFORE UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation()',name);
        EXECUTE format('CREATE TRIGGER distribution_no_truncate BEFORE TRUNCATE ON %I FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation()',name);
    END LOOP;
END;
$$;

CREATE VIEW finance_project_distributed_cost_line AS
SELECT p.organization_id,s.project_id,p.period_id,p.currency,p.source_family,p.journal_id,p.line_number,
       p.account_id,p.id AS distribution_id,s.amount*p.direction AS allocated_cost
FROM finance_project_cost_distribution_current p JOIN finance_project_cost_distribution_split s
   ON s.organization_id=p.organization_id AND s.proposal_id=p.id
JOIN finance_project_cost_ledger_line l ON (l.organization_id,l.period_id,l.family,l.journal_id,l.line_number)=
   (p.organization_id,p.period_id,p.source_family,p.journal_id,p.line_number)
WHERE l.direct_attributions=0;

CREATE VIEW finance_project_cost_distribution_reconciliation AS
SELECT l.organization_id,l.period_id,l.account_id,l.currency,
       sum(l.amount*l.direction) AS company_cost,
       sum(CASE WHEN l.direct_attributions=1 THEN l.amount*l.direction ELSE 0 END) AS direct_cost,
       sum(coalesce(a.allocated,0)) AS distributed_cost,
       sum(CASE WHEN l.direct_attributions=1 THEN 0 ELSE l.amount*l.direction-coalesce(a.allocated,0) END) AS unassigned_cost,
       count(*) FILTER(WHERE l.direct_attributions>1 OR
           (l.direct_attributions=0 AND l.amount<>abs(coalesce(a.allocated,0)))) AS lines_needing_attribution
FROM finance_project_cost_ledger_line l
LEFT JOIN LATERAL (
    SELECT sum(d.allocated_cost) AS allocated FROM finance_project_distributed_cost_line d
    WHERE (d.organization_id,d.period_id,d.source_family,d.journal_id,d.line_number)=
          (l.organization_id,l.period_id,l.family,l.journal_id,l.line_number)
) a ON true
GROUP BY l.organization_id,l.period_id,l.account_id,l.currency;
