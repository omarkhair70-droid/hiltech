-- Approved purchase-service acceptance and invoice matching do not create a GL journal.
-- An accepted, nonzero service therefore needs a source-bound posting path before
-- a company reconciliation certificate can cover this period.
CREATE FUNCTION finance_period_service_acceptance_basis(target_org uuid,target_period uuid,observed_at timestamptz)
RETURNS TABLE(unrecognized_count bigint,fingerprint char(64))
LANGUAGE sql STABLE AS $$
WITH scope AS (
    SELECT (date_end+1)::timestamp AT TIME ZONE 'UTC' AS cutoff
    FROM finance_gl_period WHERE organization_id=target_org AND id=target_period
), reviews AS (
    SELECT DISTINCT ON (a.service_order_id)
        a.id,a.service_order_id,a.evidence_sha256,a.outcome,a.reviewed_at,o.currency,o.total_amount
    FROM procurement_service_acceptance a
    JOIN procurement_service_order o ON o.organization_id=a.organization_id AND o.id=a.service_order_id
    CROSS JOIN scope s
    WHERE a.organization_id=target_org AND a.reviewed_at<s.cutoff AND a.reviewed_at<=observed_at
    ORDER BY a.service_order_id,a.reviewed_at DESC,a.id DESC
)
SELECT count(r.id) FILTER (WHERE r.outcome='ACCEPTED' AND r.total_amount>0),
    encode(sha256(convert_to(coalesce(string_agg(
        jsonb_build_array(r.id,r.service_order_id,r.evidence_sha256,r.outcome,r.currency,r.total_amount)::text,
        E'\n' ORDER BY r.service_order_id) FILTER (WHERE r.id IS NOT NULL),''),'UTF8')),'hex')::char(64)
FROM scope s LEFT JOIN reviews r ON true
GROUP BY s.cutoff
$$;

CREATE FUNCTION guard_finance_period_purchased_service_coverage() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target_period uuid;
        observed_at timestamptz;
BEGIN
    IF TG_TABLE_NAME='finance_gl_period_close' THEN
        target_period:=NEW.period_id;
        observed_at:=NEW.closed_at;
    ELSE
        SELECT p.period_id INTO STRICT target_period FROM finance_period_certification_proposal p
        WHERE p.organization_id=NEW.organization_id AND p.id=NEW.proposal_id;
        observed_at:=NEW.recorded_at;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM finance_period_service_acceptance_basis(NEW.organization_id,target_period,observed_at)
        WHERE unrecognized_count=0
    ) THEN
        RAISE EXCEPTION 'Accepted purchase services require source-bound accounting before period certification'
            USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER finance_period_certification_service_guard BEFORE INSERT ON finance_period_certification_record
    FOR EACH ROW EXECUTE FUNCTION guard_finance_period_purchased_service_coverage();
CREATE TRIGGER finance_gl_close_service_acceptance_guard BEFORE INSERT ON finance_gl_period_close
    FOR EACH ROW EXECUTE FUNCTION guard_finance_period_purchased_service_coverage();
