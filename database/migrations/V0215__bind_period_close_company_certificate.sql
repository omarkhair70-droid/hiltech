-- Preserve historical closures and require a recorded company reconciliation for new ones.
ALTER TABLE finance_gl_period_close
    ADD COLUMN company_certification_id uuid,
    ADD CONSTRAINT finance_gl_period_close_company_certificate_fk
        FOREIGN KEY(company_certification_id) REFERENCES finance_period_certification_record(proposal_id);

CREATE FUNCTION guard_finance_period_close_company_certification() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM finance_gl_period WHERE organization_id=NEW.organization_id AND id=NEW.period_id FOR UPDATE;
    IF NOT EXISTS (
        SELECT 1
        FROM finance_period_certification_record r
        JOIN finance_period_certification_proposal p
          ON p.organization_id=r.organization_id AND p.id=r.proposal_id
        JOIN finance_gl_period_integrity live
          ON live.organization_id=p.organization_id AND live.period_id=p.period_id
        WHERE r.proposal_id=NEW.company_certification_id AND r.organization_id=NEW.organization_id
          AND p.period_id=NEW.period_id AND p.ledger_sha256=NEW.snapshot_sha256
          AND live.structurally_balanced AND live.snapshot_sha256=p.ledger_sha256
          AND r.recorded_at<=NEW.closed_at
    ) THEN
        RAISE EXCEPTION 'A recorded company reconciliation for the current period ledger is required' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_gl_close_company_certificate_guard BEFORE INSERT ON finance_gl_period_close
    FOR EACH ROW EXECUTE FUNCTION guard_finance_period_close_company_certification();
