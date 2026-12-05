-- Internal SLA follow-up is assigned from the approved policy, not from
-- caller-supplied recipient information or a notification provider.
CREATE VIEW service_sla_owner_escalation AS
SELECT e.id,e.organization_id,e.project_id,e.ticket_id,e.event_type,e.event_number,e.recorded_at,
    p.escalation_owner,ack.event_number AS acknowledged_version,ack.recorded_at AS acknowledged_at
FROM service_contract_sla_event e JOIN service_contract_sla_policy p
    ON p.organization_id=e.organization_id AND p.project_id=e.project_id AND p.id=e.policy_id
LEFT JOIN LATERAL (
    SELECT a.event_number,a.recorded_at FROM service_contract_sla_event a
    WHERE a.ticket_id=e.ticket_id AND a.organization_id=e.organization_id AND a.policy_id=e.policy_id
        AND a.event_type='ESCALATION_ACKNOWLEDGED' AND a.event_number>e.event_number AND a.recorded_by=p.escalation_owner
    ORDER BY a.event_number LIMIT 1
) ack ON true
WHERE e.event_type IN ('RESPONSE_ESCALATED','RESOLUTION_ESCALATED');

CREATE FUNCTION inbox_project_sla_owner_ticket(org uuid,ticket uuid,correlation text)
RETURNS bigint LANGUAGE sql AS $$
WITH written AS (
    INSERT INTO inbox_item(id,organization_id,producer_key,source_type,source_id,source_version,action_key,attention_class,
        target_principal_type,target_user_id,state,safe_title_code,source_event_id,created_at,updated_at,resolved_at,correlation_id)
    SELECT md5('hiltech:inbox:sla:'||e.id::text)::uuid,e.organization_id,'sla-escalation:'||e.id::text,
        'SERVICE_SLA_ESCALATION',e.id,coalesce(e.acknowledged_version,e.event_number),'ACKNOWLEDGE_SLA','ACTION_REQUIRED',
        'USER',e.escalation_owner,CASE WHEN e.acknowledged_at IS NULL THEN 'OPEN' ELSE 'RESOLVED' END,
        CASE WHEN e.event_type='RESPONSE_ESCALATED' THEN 'SLA_RESPONSE_ESCALATED' ELSE 'SLA_RESOLUTION_ESCALATED' END,
        e.id,e.recorded_at,coalesce(e.acknowledged_at,e.recorded_at),e.acknowledged_at,correlation
    FROM service_sla_owner_escalation e WHERE e.organization_id=org AND e.ticket_id=ticket
    ON CONFLICT(producer_key) DO UPDATE SET
        source_version=EXCLUDED.source_version,state=EXCLUDED.state,updated_at=EXCLUDED.updated_at,
        resolved_at=EXCLUDED.resolved_at,version=inbox_item.version+1
    WHERE inbox_item.source_version<EXCLUDED.source_version
    RETURNING id
)
SELECT count(*) FROM written
$$;

-- Existing escalations are projected with their original timestamps and
-- any already recorded acknowledgement. The same function handles replay.
DO $$
DECLARE source_ticket record;
BEGIN
    FOR source_ticket IN SELECT DISTINCT organization_id,ticket_id FROM service_sla_owner_escalation LOOP
        PERFORM inbox_project_sla_owner_ticket(source_ticket.organization_id,source_ticket.ticket_id,NULL);
    END LOOP;
END;
$$;
