package com.hiltech.server.service

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "hiltech.phase11.support", name = ["enabled"], havingValue = "true")
class ContractSlaDeadlineScheduling(
    private val jdbc: JdbcTemplate, private val sla: ContractSlaService, private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private data class Ticket(val organization: UUID, val project: UUID, val id: UUID)

    @Scheduled(fixedDelayString = "\${hiltech.phase11.support.deadline-poll-ms:60000}")
    fun recordMissedContractualTargets() {
        val cutoff = clock.instant().atOffset(ZoneOffset.UTC).minusMinutes(1)
        var cursor: UUID? = null
        while (true) {
            val batch = jdbc.query("""
                SELECT t.organization_id,t.project_id,t.id FROM service_support_ticket t
                WHERE t.created_at<? AND (CAST(? AS uuid) IS NULL OR t.id>?)
                  AND EXISTS (
                    SELECT 1 FROM service_contract_sla_policy p WHERE p.organization_id=t.organization_id AND p.project_id=t.project_id
                      AND EXISTS (
                         SELECT 1 FROM approval_request a WHERE a.organization_id=p.organization_id AND a.subject_id=p.id
                           AND a.subject_type='SERVICE_CONTRACT_SLA' AND a.subject_version=p.review_version
                           AND a.policy_key='SERVICE_CONTRACT_SLA_REVIEW' AND a.policy_version=p.policy_version AND a.state='APPROVED'
                      )
                  )
                  AND NOT (
                    EXISTS (SELECT 1 FROM service_contract_sla_event e WHERE e.ticket_id=t.id AND e.event_type='RESPONSE_ESCALATED')
                    AND EXISTS (SELECT 1 FROM service_contract_sla_event e WHERE e.ticket_id=t.id AND e.event_type='RESOLUTION_ESCALATED')
                  )
                ORDER BY t.id LIMIT 100
            """.trimIndent(), { r, _ -> Ticket(r.getObject(1, UUID::class.java), r.getObject(2, UUID::class.java),
                r.getObject(3, UUID::class.java)) }, cutoff, cursor, cursor)
            if (batch.isEmpty()) return
            for (ticket in batch) {
                try {
                    sla.escalateDueTargets(ticket.organization, ticket.project, ticket.id)
                } catch (failure: DataAccessException) {
                    log.warn("Could not record contractual deadline escalation for ticket {}", ticket.id, failure)
                }
            }
            cursor = batch.last().id
        }
    }
}
