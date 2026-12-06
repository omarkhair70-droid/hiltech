-- Apply prospectively. Existing AP reversal allocations retain their recorded
-- treatment, including those in already closed periods.
CREATE TABLE finance_ap_project_reversal_attribution (
    organization_id uuid NOT NULL,
    reversal_id uuid NOT NULL,
    PRIMARY KEY (organization_id, reversal_id),
    FOREIGN KEY (organization_id, reversal_id) REFERENCES finance_ap_journal_reversal(organization_id, id)
);

CREATE TRIGGER ap_project_reversal_attribution_immutable
    BEFORE UPDATE OR DELETE ON finance_ap_project_reversal_attribution
    FOR EACH ROW EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();
CREATE TRIGGER ap_project_reversal_attribution_no_truncate
    BEFORE TRUNCATE ON finance_ap_project_reversal_attribution
    FOR EACH STATEMENT EXECUTE FUNCTION finance_ap_reject_snapshot_mutation();

CREATE FUNCTION register_ap_project_reversal_attribution() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO finance_ap_project_reversal_attribution VALUES (NEW.organization_id, NEW.id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_ap_register_project_reversal_attribution
    AFTER INSERT ON finance_ap_journal_reversal
    FOR EACH ROW EXECUTE FUNCTION register_ap_project_reversal_attribution();

-- Share the same original-journal lock as AP reversals, before either posting
-- takes its period lock. The existing posting guard checks eligibility again
-- under this lock, which also freezes previously approved project shares.
CREATE FUNCTION lock_ap_project_distribution() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal j
    JOIN finance_project_cost_distribution_proposal p ON p.organization_id=j.organization_id AND p.journal_id=j.id
    WHERE p.organization_id=NEW.organization_id AND p.id=NEW.proposal_id AND p.source_family='AP'
    FOR UPDATE OF j;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_a_ap_project_distribution_lock
    BEFORE INSERT ON finance_project_cost_distribution_posted
    FOR EACH ROW EXECUTE FUNCTION lock_ap_project_distribution();

CREATE FUNCTION lock_ap_project_reversal_original() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_ap_posted_journal j
    WHERE j.organization_id=NEW.organization_id AND j.id=NEW.original_journal_id FOR UPDATE;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_a_ap_project_reversal_original_lock
    BEFORE INSERT ON finance_ap_journal_reversal
    FOR EACH ROW EXECUTE FUNCTION lock_ap_project_reversal_original();

CREATE FUNCTION finance_project_cost_distribution_source_available(org uuid, family text, journal uuid)
RETURNS boolean LANGUAGE sql STABLE STRICT AS $$
 SELECT CASE family
    WHEN 'AP' THEN NOT EXISTS (
        SELECT FROM finance_ap_journal_reversal r JOIN finance_ap_project_reversal_attribution a
          ON a.organization_id=r.organization_id AND a.reversal_id=r.id
        WHERE r.organization_id=org AND r.original_journal_id=journal)
    WHEN 'AP_REVERSAL' THEN NOT EXISTS (
        SELECT FROM finance_ap_project_reversal_attribution a WHERE a.organization_id=org AND a.reversal_id=journal)
    WHEN 'SERVICE_AP' THEN NOT EXISTS (
        SELECT FROM finance_service_payable_posted r WHERE r.organization_id=org AND r.original_id=journal)
    WHEN 'SERVICE_AP_REVERSAL' THEN false
    ELSE true END
$$;

CREATE OR REPLACE FUNCTION finance_project_cost_distribution_ready(p finance_project_cost_distribution_proposal) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
 SELECT finance_project_cost_distribution_source_available(p.organization_id,p.source_family,p.journal_id) AND EXISTS (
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

CREATE OR REPLACE VIEW finance_project_distributed_cost_line AS
SELECT p.organization_id,s.project_id,p.period_id,p.currency,p.source_family,p.journal_id,p.line_number,
       p.account_id,p.id AS distribution_id,s.amount*p.direction AS allocated_cost
FROM finance_project_cost_distribution_current p JOIN finance_project_cost_distribution_split s
   ON s.organization_id=p.organization_id AND s.proposal_id=p.id
JOIN finance_project_cost_ledger_line l ON (l.organization_id,l.period_id,l.family,l.journal_id,l.line_number)=
   (p.organization_id,p.period_id,p.source_family,p.journal_id,p.line_number)
WHERE l.direct_attributions=0
UNION ALL
SELECT r.organization_id,s.project_id,r.period_id,r.currency,'SERVICE_AP_REVERSAL',r.id,p.line_number,
       p.account_id,p.id,-s.amount*p.direction
FROM finance_service_payable_posted r
JOIN finance_project_cost_distribution_current p
    ON p.organization_id=r.organization_id AND p.source_family='SERVICE_AP' AND p.journal_id=r.original_id
JOIN finance_project_cost_distribution_split s ON s.organization_id=p.organization_id AND s.proposal_id=p.id
UNION ALL
SELECT r.organization_id,s.project_id,r.target_period_id,r.currency,'AP_REVERSAL',r.id,l.line_number,
       l.gl_account_id,p.id,-s.amount*p.direction
FROM finance_ap_project_reversal_attribution a
JOIN finance_ap_journal_reversal r ON r.organization_id=a.organization_id AND r.id=a.reversal_id
JOIN finance_project_cost_distribution_current p
    ON p.organization_id=r.organization_id AND p.source_family='AP' AND p.journal_id=r.original_journal_id
JOIN finance_ap_journal_reversal_line l
    ON l.organization_id=r.organization_id AND l.reversal_id=r.id AND l.line_number=p.line_number
    AND l.gl_account_id=p.account_id AND l.amount=p.source_amount
JOIN finance_project_cost_ledger_line original
    ON (original.organization_id,original.period_id,original.family,original.journal_id,original.line_number)=
       (p.organization_id,p.period_id,p.source_family,p.journal_id,p.line_number)
    AND original.direct_attributions=0
JOIN finance_project_cost_distribution_split s ON s.organization_id=p.organization_id AND s.proposal_id=p.id;
