package com.hiltech.server.inbox

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.service.ContractSlaOwnerAttentionChanged
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

internal const val SLA_ESCALATION_INBOX_SOURCE = "SERVICE_SLA_ESCALATION"

@Component
class ContractSlaInboxProjection(private val jdbc: JdbcTemplate) {
    @ApplicationModuleListener
    fun on(event: ContractSlaOwnerAttentionChanged) {
        jdbc.queryForObject("SELECT inbox_project_sla_owner_ticket(?, ?, ?)", Long::class.java,
            event.organizationId, event.ticketId, event.correlationId)
    }
}

@Component
class ContractSlaInboxAccess(private val jdbc: JdbcTemplate, private val approvals: ApprovalPersistencePort) {
    fun canRead(actor: UUID, item: InboxItemRecord, at: Instant): Boolean {
        if (item.sourceType != SLA_ESCALATION_INBOX_SOURCE || item.actionKey != "ACKNOWLEDGE_SLA" ||
            item.targetPrincipalType != InboxTargetPrincipalType.USER || item.targetPrincipalId != actor ||
            !approvals.isActiveOrganizationMember(item.organizationId, actor, at)) return false
        return jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM service_sla_owner_escalation e
                WHERE e.organization_id=? AND e.id=? AND e.escalation_owner=?
                  AND coalesce(e.acknowledged_version,e.event_number)=?
                  AND (e.acknowledged_at IS NULL)=?)
        """.trimIndent(), Boolean::class.java, item.organizationId, item.sourceId, actor, item.sourceVersion,
            item.state == InboxItemState.OPEN) == true
    }
}
