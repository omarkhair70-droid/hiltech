ALTER TABLE service_contract_sla_event
    ADD COLUMN acknowledges_escalation_id uuid REFERENCES service_contract_sla_event(id),
    ADD CONSTRAINT service_sla_acknowledgement_target_type CHECK (
        acknowledges_escalation_id IS NULL OR
        (event_type='ESCALATION_ACKNOWLEDGED' AND recorded_by IS NOT NULL)
    );

CREATE UNIQUE INDEX uq_service_sla_exact_acknowledgement ON service_contract_sla_event(acknowledges_escalation_id)
    WHERE acknowledges_escalation_id IS NOT NULL;

CREATE OR REPLACE VIEW service_sla_owner_escalation AS
SELECT e.id,e.organization_id,e.project_id,e.ticket_id,e.event_type,e.event_number,e.recorded_at,
    p.escalation_owner,ack.event_number AS acknowledged_version,ack.recorded_at AS acknowledged_at,e.automatic_deadline
FROM service_contract_sla_event e JOIN service_contract_sla_policy p
    ON p.organization_id=e.organization_id AND p.project_id=e.project_id AND p.id=e.policy_id
LEFT JOIN LATERAL (
    SELECT a.event_number,a.recorded_at FROM service_contract_sla_event a
    WHERE a.ticket_id=e.ticket_id AND a.organization_id=e.organization_id AND a.policy_id=e.policy_id
        AND a.event_type='ESCALATION_ACKNOWLEDGED' AND a.event_number>e.event_number AND a.recorded_by=p.escalation_owner
        AND (a.acknowledges_escalation_id=e.id OR a.acknowledges_escalation_id IS NULL)
    ORDER BY a.event_number LIMIT 1
) ack ON true
WHERE e.event_type IN ('RESPONSE_ESCALATED','RESOLUTION_ESCALATED');

CREATE FUNCTION guard_service_sla_acknowledgement_target() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- Share the ticket lock with generic acknowledgements and escalation writers.
    PERFORM 1 FROM service_support_ticket WHERE id=NEW.ticket_id FOR UPDATE;
    IF NOT EXISTS (
        SELECT 1 FROM service_sla_owner_escalation target
        JOIN service_contract_sla_event e ON e.id=target.id
        WHERE target.id=NEW.acknowledges_escalation_id AND target.organization_id=NEW.organization_id
            AND target.project_id=NEW.project_id AND target.ticket_id=NEW.ticket_id
            AND e.policy_id=NEW.policy_id AND target.escalation_owner=NEW.recorded_by
            AND target.event_number<NEW.event_number AND target.acknowledged_at IS NULL
    ) THEN
        RAISE EXCEPTION 'Acknowledgement requires the exact open escalation for the accountable owner' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER service_sla_acknowledgement_target_guard BEFORE INSERT ON service_contract_sla_event
    FOR EACH ROW WHEN (NEW.acknowledges_escalation_id IS NOT NULL)
    EXECUTE FUNCTION guard_service_sla_acknowledgement_target();
