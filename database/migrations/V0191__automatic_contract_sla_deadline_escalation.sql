ALTER TABLE service_contract_sla_event
    ALTER COLUMN recorded_by DROP NOT NULL,
    ADD COLUMN automatic_deadline timestamptz,
    ADD CONSTRAINT service_sla_automatic_deadline_event CHECK (
        (recorded_by IS NULL) = (automatic_deadline IS NOT NULL)
        AND (automatic_deadline IS NULL OR (
            event_type IN ('RESPONSE_ESCALATED','RESOLUTION_ESCALATED')
            AND occurred_at=recorded_at AND automatic_deadline<recorded_at
        ))
    );

CREATE FUNCTION guard_service_sla_deadline_escalation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- The existing SLA guard acquires this same lock when appending an event.
    PERFORM 1 FROM service_support_ticket WHERE id=NEW.ticket_id FOR UPDATE;
    IF EXISTS (SELECT 1 FROM service_contract_sla_event e WHERE e.ticket_id=NEW.ticket_id
        AND e.event_type=NEW.event_type) THEN
        RAISE EXCEPTION 'The contractual target is already escalated' USING ERRCODE='23514';
    END IF;
    IF NEW.automatic_deadline IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM service_support_ticket t JOIN service_contract_sla_policy p
            ON p.organization_id=t.organization_id AND p.project_id=t.project_id AND p.id=NEW.policy_id
        WHERE t.id=NEW.ticket_id AND NEW.automatic_deadline >= t.created_at + make_interval(mins =>
            CASE WHEN NEW.event_type='RESPONSE_ESCALATED' THEN p.response_minutes ELSE p.resolution_minutes END)
    ) THEN
        RAISE EXCEPTION 'The automated escalation precedes the contractual target' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER service_sla_deadline_escalation_guard BEFORE INSERT ON service_contract_sla_event
    FOR EACH ROW WHEN (NEW.event_type IN ('RESPONSE_ESCALATED','RESOLUTION_ESCALATED'))
    EXECUTE FUNCTION guard_service_sla_deadline_escalation();

CREATE OR REPLACE VIEW service_sla_owner_escalation AS
SELECT e.id,e.organization_id,e.project_id,e.ticket_id,e.event_type,e.event_number,e.recorded_at,
    p.escalation_owner,ack.event_number AS acknowledged_version,ack.recorded_at AS acknowledged_at,e.automatic_deadline
FROM service_contract_sla_event e JOIN service_contract_sla_policy p
    ON p.organization_id=e.organization_id AND p.project_id=e.project_id AND p.id=e.policy_id
LEFT JOIN LATERAL (
    SELECT a.event_number,a.recorded_at FROM service_contract_sla_event a
    WHERE a.ticket_id=e.ticket_id AND a.organization_id=e.organization_id AND a.policy_id=e.policy_id
        AND a.event_type='ESCALATION_ACKNOWLEDGED' AND a.event_number>e.event_number AND a.recorded_by=p.escalation_owner
    ORDER BY a.event_number LIMIT 1
) ack ON true
WHERE e.event_type IN ('RESPONSE_ESCALATED','RESOLUTION_ESCALATED');
