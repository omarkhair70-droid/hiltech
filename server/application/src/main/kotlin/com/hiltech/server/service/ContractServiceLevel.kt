package com.hiltech.server.service

import com.hiltech.server.approval.ApprovalDecisionConstraint
import com.hiltech.server.approval.ApprovalDecisionContext
import com.hiltech.server.approval.ApprovalDecisionType
import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalPolicyMode
import com.hiltech.server.approval.ApprovalReadService
import com.hiltech.server.approval.ApprovalRequestState
import com.hiltech.server.approval.ApprovalSubjectRef
import com.hiltech.server.approval.ApprovalSubjectVersionSource
import com.hiltech.server.audit.AuditEventRecord
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.platform.HiltechRequestContext
import com.hiltech.server.platform.IdempotencyKeyContract
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.IdempotentCommandOutcome
import com.hiltech.server.platform.IdempotentCommandSpec
import com.hiltech.server.platform.ProductApiException
import com.hiltech.server.projects.ProjectAuthorizationPort
import com.hiltech.server.projects.ProjectSnapshot
import com.hiltech.server.projects.ProjectsPersistencePort
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

const val CONTRACT_SLA_SUBJECT = "SERVICE_CONTRACT_SLA"
private const val SLA_REVIEW_POLICY = "SERVICE_CONTRACT_SLA_REVIEW"
private const val SLA_REVIEWER = "SERVICE_CONTRACT_SLA_REVIEWER"
private val pauseCodes = setOf("CLIENT_ACCESS","AWAITING_CLIENT_DECISION","EXTERNAL_DEPENDENCY")
private val proofEvents = setOf("RESPONSE_CONFIRMED","RESOLUTION_CONFIRMED")
private val escalationEvents = setOf("RESPONSE_ESCALATED","RESOLUTION_ESCALATED")

data class ContractSlaOwnerAttentionChanged(val organizationId: UUID, val ticketId: UUID, val correlationId: String)
data class ContractSlaInboxAcknowledgement(val operationId: UUID, val expectedVersion: Int, val reason: String)
data class ContractSlaInboxDetail(
    val escalationId: UUID, val projectId: UUID, val projectName: String, val ticketId: UUID, val ticketTitle: String,
    val escalationKind: String, val escalatedAt: String, val acknowledgedAt: String?, val latestVersion: Int,
    val response: ContractSlaTarget, val resolution: ContractSlaTarget, val canAcknowledge: Boolean,
    val automaticDeadline: String? = null,
)

data class ContractSlaPrepare(
    val operationId: UUID, val termsReference: String, val effectiveFrom: LocalDate, val zone: String,
    val weekdays: Int, val opens: Int, val closes: Int, val exclusions: List<LocalDate>,
    val responseMinutes: Int, val resolutionMinutes: Int, val pauses: List<String>,
)
data class ContractSlaPolicyView(
    val id: UUID, val contractId: UUID, val termsReference: String, val effectiveFrom: String, val zone: String,
    val weekdays: Int, val opens: Int, val closes: Int, val exclusions: List<String>,
    val responseMinutes: Int, val resolutionMinutes: Int, val pauses: List<String>, val ownerName: String,
    val state: String, val approvalRequestId: UUID?,
)
data class ContractSlaProjectPage(val projectId: UUID, val canPrepare: Boolean, val ownerName: String?, val policies: List<ContractSlaPolicyView>)
data class ContractSlaEventInput(
    val operationId: UUID, val policyId: UUID, val expectedVersion: Int, val action: String,
    val reason: String, val occurredAt: Instant? = null, val evidenceId: UUID? = null,
)
data class ContractSlaEventView(
    val number: Int, val action: String, val reason: String, val actual: String, val actor: String,
    val automaticDeadline: String? = null,
    val acknowledgedEscalationNumber: Int? = null,
)
data class ContractSlaProof(val id: UUID, val label: String)
data class ContractSlaTarget(val state: String, val deadline: String?, val completedAt: String?)
data class ContractSlaTicketPage(
    val ticketId: UUID, val policy: ContractSlaPolicyView?, val latestVersion: Int,
    val response: ContractSlaTarget?, val resolution: ContractSlaTarget?, val escalated: Boolean,
    val actions: List<String>, val proofs: List<ContractSlaProof>, val history: List<ContractSlaEventView>,
)
internal data class ContractSlaTerms(val id: UUID, val evidence: UUID, val start: LocalDate?,val end: LocalDate?)
internal data class ContractSlaPolicy(
    val subject: ApprovalSubjectRef,val project: UUID,val contract: UUID,val agreement: UUID,
    val input: ContractSlaPrepare,val owner: UUID,val author: UUID,val binding: UUID,val bindingVersion: Long,val policyVersion:Int,
) {
    fun calendar()=ContractServiceCalendar(ZoneId.of(input.zone),input.weekdays,input.opens,input.closes,input.exclusions.toSet())
}
internal data class SlaEvent(
    val number: Int, val type: String, val reason: String, val time: Instant, val actor: UUID?,
    val automaticDeadline: Instant? = null,
    val acknowledgedEscalationNumber: Int? = null,
)
internal data class SlaTiming(val response: ContractSlaTarget,val resolution: ContractSlaTarget,
    val pauseStart: Instant?,val resolutionAt: Instant?,val escalated:Boolean)

internal fun SlaTiming.unescalatedMisses(events: List<SlaEvent>): List<Pair<String, Instant>> =
    listOf("RESPONSE_ESCALATED" to response, "RESOLUTION_ESCALATED" to resolution).mapNotNull { (kind, target) ->
        target.deadline?.takeIf { target.state in setOf("OVERDUE", "BREACHED") && events.none { it.type == kind } }
            ?.let { kind to Instant.parse(it) }
    }

internal fun measureContractSla(cal: ContractServiceCalendar, start: Instant, now: Instant, responseMinutes: Int,
                                resolutionMinutes: Int, events: List<SlaEvent>): SlaTiming {
    val pauses = mutableListOf<ServicePause>()
    var pauseStart: Instant? = null
    var completedResponse: Instant? = null
    var completedResolution: Instant? = null
    val unacknowledgedEscalations = mutableSetOf<Int>()
    events.forEach { e -> when (e.type) {
        "PAUSE_AUTHORIZED" -> pauseStart=e.time
        "PAUSE_ENDED" -> {pauseStart?.let { pauses+=ServicePause(it,e.time) };pauseStart=null}
        "RESPONSE_CONFIRMED" -> completedResponse=e.time
        "RESOLUTION_CONFIRMED" -> completedResolution=e.time
        "SERVICE_REOPENED" -> completedResolution=null
        "RESPONSE_ESCALATED","RESOLUTION_ESCALATED" -> unacknowledgedEscalations.add(e.number)
        "ESCALATION_ACKNOWLEDGED" -> {
            val acknowledged = e.acknowledgedEscalationNumber
            if (acknowledged == null) unacknowledgedEscalations.clear()
            else unacknowledgedEscalations.remove(acknowledged)
        }
    } }
    fun target(minutes: Int, completed: Instant?): ContractSlaTarget {
        val deadline=cal.deadline(start,minutes,pauses + listOfNotNull(pauseStart?.let { ServicePause(it,now) }))
        val state=when {
            completed!=null -> if (completed<=deadline) "MET" else "BREACHED"
            pauseStart!=null && pauseStart!!<=deadline -> "PAUSED"
            now>deadline -> "OVERDUE"
            else -> "TRACKING"
        }
        return ContractSlaTarget(state,deadline.toString().takeUnless { state=="PAUSED" },completed?.toString())
    }
    return SlaTiming(target(responseMinutes,completedResponse),target(resolutionMinutes,completedResolution),
        pauseStart,completedResolution,unacknowledgedEscalations.isNotEmpty())
}

@Component
class ContractSlaSource(private val jdbc: JdbcTemplate,private val projects: ProjectsPersistencePort,
    private val auth: ProjectAuthorizationPort,private val approvals: ApprovalPersistencePort,private val clock: Clock
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun project(id:UUID)=projects.project(id,clock.instant())
    internal fun manages(actor:UUID,p:ProjectSnapshot)=auth.canManageProject(actor,p)
    internal fun member(org:UUID,actor:UUID)=approvals.isActiveOrganizationMember(org,actor,clock.instant())

    internal fun contract(org: UUID, project: UUID): ContractSlaTerms? = jdbc.query("""
        SELECT s.contract_id,s.signed_evidence_id,s.effective_date,s.end_date FROM commercial_support_contract_source s
        JOIN evidence e ON e.id=s.signed_evidence_id AND e.organization_id=s.organization_id
        JOIN evidence_upload_session u ON u.evidence_id=e.id
        WHERE s.organization_id=? AND s.project_id=? AND e.storage_state='READY' AND u.state='READY'
            AND e.object_key_ref IS NOT NULL AND e.finalized_at IS NOT NULL AND u.finalized_at IS NOT NULL
            AND e.sha256=u.expected_sha256 AND e.size_bytes=u.expected_size_bytes
    """.trimIndent(),{r,_->ContractSlaTerms(r.sid("contract_id"),r.sid("signed_evidence_id"),
        r.getObject("effective_date",LocalDate::class.java),r.getObject("end_date",LocalDate::class.java))},org,project).singleOrNull()

    internal fun reviewer(org:UUID): Triple<Int,UUID,Long>? {
        val now=clock.instant()
        val p=approvals.loadActivePolicy(org,SLA_REVIEW_POLICY,now)?.takeIf {
            it.organizationId==org && it.mode==ApprovalPolicyMode.SINGLE && it.approvalRequired && it.authorityKey==SLA_REVIEWER
        } ?: return null
        val a=approvals.resolveCurrentAuthority(org,SLA_REVIEWER,now)?.takeIf {
            it.organizationId==org && it.authorityKey==SLA_REVIEWER && it.principalType.name=="USER" && member(org,it.principalId)
        } ?: return null
        return Triple(p.versionNumber,a.id,a.version)
    }

    internal fun independent(org:UUID,actor:UUID):Boolean =
        approvals.resolveCurrentAuthority(org,SLA_REVIEWER,clock.instant())?.principalId?.let { it!=actor }==true

    internal fun rows(org:UUID,project:UUID):List<ContractSlaPolicy> = jdbc.query("""
        SELECT * FROM service_contract_sla_policy WHERE organization_id=? AND project_id=?
        ORDER BY effective_from DESC,prepared_at DESC,id LIMIT 50
    """.trimIndent(), {r,_->policy(r)},org,project)

    internal fun one(org:UUID,id:UUID):ContractSlaPolicy? = jdbc.query(
        "SELECT * FROM service_contract_sla_policy WHERE organization_id=? AND id=?", {r,_->policy(r)},org,id).singleOrNull()

    internal fun applicable(org:UUID,project:UUID,source:ContractSlaTerms,opened:Instant):ContractSlaPolicy? = jdbc.query("""
        SELECT p.* FROM service_contract_sla_policy p
        WHERE p.organization_id=? AND p.project_id=? AND p.contract_id=? AND p.agreement_evidence_id=?
            AND p.effective_from<=(CAST(? AS timestamptz) AT TIME ZONE p.time_zone)::date
            AND (CAST(? AS date) IS NULL OR (CAST(? AS timestamptz) AT TIME ZONE p.time_zone)::date<=?)
            AND EXISTS (
                SELECT 1 FROM approval_request a WHERE a.organization_id=p.organization_id AND a.subject_type='SERVICE_CONTRACT_SLA'
                    AND a.subject_id=p.id AND a.subject_version=p.review_version AND a.policy_key='SERVICE_CONTRACT_SLA_REVIEW'
                    AND a.policy_version=p.policy_version AND a.state='APPROVED'
            )
        ORDER BY p.effective_from DESC,p.prepared_at DESC,p.id LIMIT 1
    """.trimIndent(),{r,_->policy(r)},org,project,source.id,source.evidence,opened.atOffset(ZoneOffset.UTC),
        source.end,opened.atOffset(ZoneOffset.UTC),source.end).singleOrNull()

    private fun policy(r:ResultSet):ContractSlaPolicy {
        val id=r.sid("id")
        val input=ContractSlaPrepare(id,r.getString("terms_reference"),r.getObject("effective_from",LocalDate::class.java),
            r.getString("time_zone"),r.getInt("weekday_mask"),r.getInt("opening_minute"),r.getInt("closing_minute"),
            (r.getArray("calendar_exclusions").array as Array<*>).map { LocalDate.parse(it.toString()) },
            r.getInt("response_minutes"),r.getInt("resolution_minutes"),
            (r.getArray("pause_reasons").array as Array<*>).map { it.toString() })
        return ContractSlaPolicy(ApprovalSubjectRef(r.sid("organization_id"),CONTRACT_SLA_SUBJECT,id,r.getLong("review_version")),
            r.sid("project_id"),r.sid("contract_id"),r.sid("agreement_evidence_id"),input,r.sid("escalation_owner"),r.sid("prepared_by"),
            r.sid("reviewer_binding_id"),r.getLong("reviewer_binding_version"),r.getInt("policy_version"))
    }

    override fun supports(subjectType:String)=subjectType==CONTRACT_SLA_SUBJECT
    override fun isCurrent(subject:ApprovalSubjectRef):Boolean {
        if(!supports(subject.subjectType)) return false
        val p=one(subject.organizationId,subject.subjectId)?.takeIf { it.subject==subject } ?: return false
        val contract=contract(subject.organizationId,p.project) ?: return false
        val project=project(p.project) ?: return false
        return contract.id==p.contract && contract.evidence==p.agreement && project.organizationId==subject.organizationId &&
            manages(p.author,project) && project.responsibility?.linkedUserIdentityId==p.owner && member(project.organizationId,p.owner) &&
            reviewer(subject.organizationId)==Triple(p.policyVersion,p.binding,p.bindingVersion) &&
            independent(subject.organizationId,p.author)
    }
    override fun canDecide(actor:UUID,context:ApprovalDecisionContext,decision:ApprovalDecisionType)=
        actor!=context.requesterUserId && context.policyKey==SLA_REVIEW_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId,context.subjectType,context.subjectId,context.subjectVersion))
}

@Service
class ContractSlaService(private val jdbc:JdbcTemplate,private val source:ContractSlaSource,private val docs:ServiceDeliveryRepository,
    private val approvals:ApprovalEngineService,private val approvalStore:ApprovalPersistencePort,private val approvalReads:ApprovalReadService,
    private val commands:IdempotentCommandExecutor,private val audit:AuditEventWriter,private val clock:Clock,
    private val events: ApplicationEventPublisher) {
    @Transactional(readOnly=true)
    fun project(actor:UUID,project:UUID):ContractSlaProjectPage {
        val p=manageable(actor,project)
        val owner=p.responsibility?.linkedUserIdentityId?.takeIf { source.member(p.organizationId,it) }
        val ready=owner!=null && source.contract(p.organizationId,project)!=null &&
            source.reviewer(p.organizationId)!=null && source.independent(p.organizationId,actor)
        return ContractSlaProjectPage(project,ready,owner?.let(docs::name),source.rows(p.organizationId,project).map(::view))
    }

    @Transactional
    fun prepare(actor:UUID,project:UUID,input:ContractSlaPrepare,correlation:String):ContractSlaPolicyView {
        val p=manageable(actor,project)
        val org=p.organizationId
        val id=UUID.nameUUIDFromBytes("contract-sla:${input.operationId}".encodeToByteArray())
        val term=input.termsReference.trim()
        if(term.length !in 1..180 || input.zone !in ZoneId.getAvailableZoneIds() || input.weekdays !in 1..127 ||
            input.opens !in 0..1439 || input.closes !in (input.opens+1)..1440 || input.responseMinutes !in 1..259200 ||
            input.resolutionMinutes !in input.responseMinutes..259200 || input.exclusions.size>366 ||
            !pauseCodes.containsAll(input.pauses) || input.pauses.distinct().size!=input.pauses.size) slaInvalid()
        val stamp=IdempotencyKeyContract.fingerprint(listOf(project,input).joinToString("|"))
        write(actor,id,input.operationId,"SERVICE_CONTRACT_SLA_PREPARED",stamp,correlation) {
            val current=manageable(actor,project)
            val owner=current.responsibility?.linkedUserIdentityId?.takeIf { source.member(org,it) } ?: slaHidden()
            val c=source.contract(org,project) ?: slaHidden()
            if(c.start?.let { input.effectiveFrom<it }==true || c.end?.let { input.effectiveFrom>it }==true) slaInvalid()
            val policy=source.reviewer(org)?.takeIf { source.independent(org,actor) } ?: slaHidden()
            val version=ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                .digest("$stamp|${c.id}|${c.evidence}|$policy|$owner".encodeToByteArray())).long.and(Long.MAX_VALUE).coerceAtLeast(1)
            jdbc.update("""
                INSERT INTO service_contract_sla_policy(id,organization_id,project_id,contract_id,agreement_evidence_id,terms_reference,
                    effective_from,time_zone,weekday_mask,opening_minute,closing_minute,calendar_exclusions,response_minutes,resolution_minutes,
                    pause_reasons,escalation_owner,prepared_by,prepared_at,review_version,policy_version,reviewer_binding_id,reviewer_binding_version)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,COALESCE(string_to_array(NULLIF(?,''),',')::date[],'{}'),?,?,
                    COALESCE(string_to_array(NULLIF(?,''),',')::varchar[],'{}'),?,?,?,?,?,?,?)
            """.trimIndent(),id,org,project,c.id,c.evidence,term,input.effectiveFrom,input.zone,input.weekdays,input.opens,input.closes,
                input.exclusions.distinct().joinToString(","),input.responseMinutes,input.resolutionMinutes,input.pauses.joinToString(","),
                owner,actor,clock.instant().atOffset(ZoneOffset.UTC),version,policy.first,policy.second,policy.third)
            val review=approvals.requestException(actor,UUID.nameUUIDFromBytes("sla-review:$id".encodeToByteArray()),
                ApprovalSubjectRef(org,CONTRACT_SLA_SUBJECT,id,version),SLA_REVIEW_POLICY,
                "SERVICE_CONTRACT_SLA_REVIEW",null,correlation,allowAuthorityBypass=false)
            if(review.state!=ApprovalRequestState.PENDING || review.approvalRequestId==null || review.policyVersion!=policy.first) slaStale()
        }
        return view(source.one(org,id) ?: slaHidden())
    }

    @Transactional(readOnly=true)
    fun review(actor:UUID,id:UUID):ContractSlaPolicyView {
        val a=approvalStore.loadPendingAssignedRequest(id)?.takeIf {
            it.subjectType==CONTRACT_SLA_SUBJECT && it.state==ApprovalRequestState.PENDING && it.requesterUserId!=actor
        } ?: slaHidden()
        approvalReads.one(actor,id)
        val p=source.one(a.organizationId,a.subjectId)?.takeIf { it.subject.subjectVersion==a.subjectVersion && source.isCurrent(it.subject) } ?: slaStale()
        return view(p)
    }

    @Transactional(readOnly=true)
    fun ticket(actor:UUID,project:UUID,ticket:UUID):ContractSlaTicketPage = snapshot(actor,project,ticket).second

    @Transactional
    fun escalateDueTargets(org: UUID, project: UUID, ticket: UUID) {
        val opened = jdbc.query("""
            SELECT created_at FROM service_support_ticket
            WHERE organization_id=? AND project_id=? AND id=? FOR UPDATE SKIP LOCKED
        """.trimIndent(), { r, _ -> r.getObject(1, OffsetDateTime::class.java).toInstant() }, org, project, ticket)
            .singleOrNull() ?: return
        val previous = history(org, project, ticket)
        val policy = ticketPolicy(org, project, opened, previous) ?: return
        if (!source.member(org, policy.owner)) return
        val now = clock.instant()
        if (now < opened) return
        val recorded = previous.map { it.second }
        val timing = measureContractSla(policy.calendar(), opened, now, policy.input.responseMinutes,
            policy.input.resolutionMinutes, recorded)
        val missed = timing.unescalatedMisses(recorded)
        if (missed.isEmpty()) return
        val correlation = "sla-deadline:$ticket"
        val timestamp = now.atOffset(ZoneOffset.UTC)
        for ((index, miss) in missed.withIndex()) {
            val (kind, deadline) = miss
            val id = UUID.nameUUIDFromBytes("$correlation:$kind".encodeToByteArray())
            jdbc.update("""
                INSERT INTO service_contract_sla_event(id,organization_id,project_id,ticket_id,policy_id,
                    event_number,event_type,reason,recorded_at,occurred_at,automatic_deadline)
                VALUES(?,?,?,?,?,?,?,'CONTRACTUAL_TARGET_MISSED',?,?,?)
            """.trimIndent(), id, org, project, ticket, policy.subject.subjectId,
                (recorded.lastOrNull()?.number ?: 0) + index + 1, kind, timestamp, timestamp, deadline.atOffset(ZoneOffset.UTC))
        }
        events.publishEvent(ContractSlaOwnerAttentionChanged(org, ticket, correlation))
    }

    @Transactional(readOnly = true)
    fun inboxDetail(actor: UUID, event: UUID): ContractSlaInboxDetail {
        val entry = inboxEscalation(actor, event)
        val project = source.project(entry.project)?.takeIf { it.organizationId == entry.org } ?: slaHidden()
        val (policy, current) = snapshot(actor, entry.project, entry.ticket)
        if (policy?.owner != actor || current.response == null || current.resolution == null) slaHidden()
        return ContractSlaInboxDetail(event, entry.project, project.name, entry.ticket, entry.title, entry.kind,
            entry.recorded.toString(), entry.acknowledged?.toString(), current.latestVersion, current.response, current.resolution,
            entry.acknowledged == null && "ESCALATION_ACKNOWLEDGED" in current.actions, entry.automaticDeadline?.toString())
    }

    @Transactional
    fun acknowledgeInbox(actor: UUID, event: UUID, input: ContractSlaInboxAcknowledgement, correlation: String): ContractSlaInboxDetail {
        val entry = inboxEscalation(actor, event)
        val policy = snapshot(actor, entry.project, entry.ticket).first?.takeIf { it.owner == actor } ?: slaHidden()
        record(actor, entry.project, entry.ticket, ContractSlaEventInput(input.operationId, policy.subject.subjectId,
            input.expectedVersion, "ESCALATION_ACKNOWLEDGED", input.reason, null, null), correlation, requiredEscalation = event)
        return inboxDetail(actor, event)
    }

    private data class InboxEscalation(val org: UUID, val project: UUID, val ticket: UUID, val title: String, val kind: String,
        val recorded: Instant, val acknowledged: Instant?, val automaticDeadline: Instant?)
    private fun inboxEscalation(actor: UUID, id: UUID): InboxEscalation {
        val entry = jdbc.query("""
            SELECT e.organization_id,e.project_id,e.ticket_id,t.title,e.event_type,e.recorded_at,e.acknowledged_at,e.automatic_deadline
            FROM service_sla_owner_escalation e JOIN service_support_ticket t ON t.organization_id=e.organization_id
                AND t.project_id=e.project_id AND t.id=e.ticket_id
            WHERE e.id=? AND e.escalation_owner=?
        """.trimIndent(), { r, _ -> InboxEscalation(r.getObject(1, UUID::class.java), r.getObject(2, UUID::class.java),
            r.getObject(3, UUID::class.java), r.getString(4), r.getString(5), r.getObject(6, OffsetDateTime::class.java).toInstant(),
            r.getObject(7, OffsetDateTime::class.java)?.toInstant(), r.getObject(8, OffsetDateTime::class.java)?.toInstant()) },
            id, actor).singleOrNull() ?: slaHidden()
        if (!source.member(entry.org, actor)) slaHidden()
        return entry
    }

    @Transactional
    fun record(actor:UUID,project:UUID,ticket:UUID,input:ContractSlaEventInput,correlation:String,
        requiredEscalation: UUID? = null):ContractSlaTicketPage {
        val key=UUID.nameUUIDFromBytes("contract-sla-event:${input.operationId}".encodeToByteArray())
        val reason=input.reason.trim().takeIf { it.length in 1..500 } ?: slaInvalid()
        val fingerprint = listOfNotNull(project, ticket, input, requiredEscalation).joinToString("|")
        write(actor,key,input.operationId,"SERVICE_CONTRACT_SLA_EVENT_RECORDED",fingerprint,correlation) {
            val org=source.project(project)?.organizationId ?: slaHidden()
            val locked=jdbc.query("SELECT id FROM service_support_ticket WHERE organization_id=? AND project_id=? AND id=? FOR UPDATE",
                {r,_->r.sid("id")},org,project,ticket).singleOrNull()
            if(locked!=ticket) slaHidden()
            if (requiredEscalation != null) {
                val claimed = inboxEscalation(actor, requiredEscalation)
                if (claimed.org != org || claimed.project != project || claimed.ticket != ticket || claimed.acknowledged != null ||
                    input.action != "ESCALATION_ACKNOWLEDGED") slaStale()
            }
            val (p,screen)=snapshot(actor,project,ticket)
            if(p==null || p.subject.subjectId!=input.policyId || screen.latestVersion!=input.expectedVersion ||
                input.action !in screen.actions) slaStale()
            if(input.action=="PAUSE_AUTHORIZED" && reason !in p.input.pauses) slaInvalid()
            val proofRequired=input.action in proofEvents
            if (proofRequired != (input.evidenceId!=null) || proofRequired != (input.occurredAt!=null)) slaInvalid()
            if (proofRequired && screen.proofs.none { it.id==input.evidenceId }) slaInvalid()
            val now=clock.instant()
            val whenOccurred=input.occurredAt ?: now
            val opened=openedAt(org,project,ticket)
            if(whenOccurred<opened || whenOccurred>now) slaInvalid()
            jdbc.update("""
                INSERT INTO service_contract_sla_event(id,organization_id,project_id,ticket_id,policy_id,event_number,event_type,
                    reason,evidence_id,recorded_by,recorded_at,occurred_at,acknowledges_escalation_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),key,org,project,ticket,input.policyId,input.expectedVersion+1,input.action,reason,input.evidenceId,
                actor,now.atOffset(ZoneOffset.UTC),whenOccurred.atOffset(ZoneOffset.UTC),requiredEscalation)
            if (input.action in escalationEvents || input.action == "ESCALATION_ACKNOWLEDGED") {
                events.publishEvent(ContractSlaOwnerAttentionChanged(org, ticket, correlation))
            }
        }
        return snapshot(actor,project,ticket).second
    }

    private fun snapshot(actor:UUID,project:UUID,ticket:UUID):Pair<ContractSlaPolicy?,ContractSlaTicketPage> {
        val p=source.project(project) ?: slaHidden()
        val org=p.organizationId
        if(!source.member(org,actor)) slaHidden()
        val opened=openedAt(org,project,ticket)
        val previous=history(org,project,ticket)
        val policy=ticketPolicy(org,project,opened,previous)
        val manager=source.manages(actor,p)
        if(!manager && policy?.owner!=actor) slaHidden()
        if(policy==null) return null to ContractSlaTicketPage(ticket,null,0,null,null,false,emptyList(),emptyList(),emptyList())
        val events=previous.map { it.second }
        val timing=measureContractSla(policy.calendar(),opened,clock.instant(),policy.input.responseMinutes,policy.input.resolutionMinutes,events)
        val actions=buildList {
            if(manager && timing.response.completedAt==null) add("RESPONSE_CONFIRMED")
            if(manager && timing.response.completedAt!=null && timing.resolutionAt==null && timing.pauseStart==null) add("RESOLUTION_CONFIRMED")
            if(manager && timing.resolutionAt!=null) add("SERVICE_REOPENED")
            if(actor==policy.owner && timing.resolutionAt==null && timing.pauseStart==null && policy.input.pauses.isNotEmpty()) add("PAUSE_AUTHORIZED")
            if(actor==policy.owner && timing.pauseStart!=null) add("PAUSE_ENDED")
            if(manager && timing.response.state in setOf("OVERDUE","BREACHED") && events.none{it.type=="RESPONSE_ESCALATED"}) add("RESPONSE_ESCALATED")
            if(manager && timing.resolution.state in setOf("OVERDUE","BREACHED") && events.none{it.type=="RESOLUTION_ESCALATED"}) add("RESOLUTION_ESCALATED")
            if(actor==policy.owner && timing.escalated) add("ESCALATION_ACKNOWLEDGED")
        }
        val proofs=if(manager && actions.any(proofEvents::contains)) docs.readyDocuments(org,project)
            .filter { it.purpose=="CLIENT_RESPONSE" && it.targetType=="SERVICE_DELIVERY_DOCUMENT" }
            .map { ContractSlaProof(it.id,it.title) } else emptyList()
        val names=events.mapNotNull { it.actor }.distinct().associateWith(docs::name)
        val history=events.map { ContractSlaEventView(it.number,it.type,it.reason,it.time.toString(),it.actor?.let(names::get).orEmpty(),
            it.automaticDeadline?.toString(), it.acknowledgedEscalationNumber) }
        return policy to ContractSlaTicketPage(ticket,view(policy),events.lastOrNull()?.number ?: 0,timing.response,timing.resolution,
            timing.escalated,actions,proofs,history)
    }

    private fun history(org: UUID, project: UUID, ticket: UUID): List<Pair<UUID, SlaEvent>> = jdbc.query("""
        SELECT e.policy_id,e.event_number,e.event_type,e.reason,e.occurred_at,e.recorded_by,e.automatic_deadline,
            target.event_number AS acknowledged_number
        FROM service_contract_sla_event e LEFT JOIN service_contract_sla_event target ON target.id=e.acknowledges_escalation_id
        WHERE e.organization_id=? AND e.project_id=? AND e.ticket_id=? ORDER BY e.event_number
    """.trimIndent(), { r, _ -> r.sid("policy_id") to SlaEvent(r.getInt("event_number"), r.getString("event_type"),
        r.getString("reason"), r.getObject("occurred_at", OffsetDateTime::class.java).toInstant(),
        r.getObject("recorded_by", UUID::class.java), r.getObject("automatic_deadline", OffsetDateTime::class.java)?.toInstant(),
        r.getObject("acknowledged_number", Int::class.javaObjectType))
    }, org, project, ticket)

    private fun ticketPolicy(org: UUID, project: UUID, opened: Instant, history: List<Pair<UUID, SlaEvent>>) =
        history.firstOrNull()?.let { source.one(org, it.first) }
            ?: source.contract(org, project)?.let { source.applicable(org, project, it, opened) }

    private fun view(p:ContractSlaPolicy):ContractSlaPolicyView {
        val a=approvals.subjectStatus(p.subject,SLA_REVIEW_POLICY)
        val input=p.input
        return ContractSlaPolicyView(p.subject.subjectId,p.contract,input.termsReference,input.effectiveFrom.toString(),input.zone,
            input.weekdays,input.opens,input.closes,input.exclusions.map { it.toString() },input.responseMinutes,input.resolutionMinutes,
            input.pauses,docs.name(p.owner),a?.state?.name ?: "UNAVAILABLE",a?.approvalRequestId)
    }
    private fun manageable(actor:UUID,project:UUID):ProjectSnapshot=source.project(project)?.takeIf { source.manages(actor,it) } ?: slaHidden()
    private fun openedAt(org:UUID,project:UUID,ticket:UUID)=jdbc.query("""
        SELECT created_at FROM service_support_ticket WHERE organization_id=? AND project_id=? AND id=?
    """.trimIndent(),{r,_->r.getObject(1,OffsetDateTime::class.java).toInstant()},org,project,ticket).singleOrNull() ?: slaHidden()

    private fun write(actor:UUID,id:UUID,operation:UUID,command:String,stamp:String,correlation:String,block:()->Unit) {
        try {
            commands.execute(IdempotentCommandSpec(operation,actor,command,CONTRACT_SLA_SUBJECT,id,
                IdempotencyKeyContract.fingerprint(stamp),correlation)) {
                block()
                audit.append(AuditEventRecord(actorUserId=actor,action=command,targetType=CONTRACT_SLA_SUBJECT,
                    targetId=id,occurredAt=clock.instant(),correlationId=correlation))
                IdempotentCommandOutcome(command)
            }
        } catch (_:DataIntegrityViolationException) { slaStale() }
    }
}

@RestController
class ContractSlaController(private val service:ContractSlaService) {
    @GetMapping("/v1/projects/{project}/contract-sla")
    fun project(http:HttpServletRequest,@PathVariable project:UUID)=noStore(service.project(actor(http),project))
    @GetMapping("/v1/contract-sla-reviews/{approval}")
    fun review(http:HttpServletRequest,@PathVariable approval:UUID)=noStore(service.review(actor(http),approval))
    @GetMapping("/v1/projects/{project}/support-tickets/{ticket}/contract-sla")
    fun ticket(http:HttpServletRequest,@PathVariable project:UUID,@PathVariable ticket:UUID)=noStore(service.ticket(actor(http),project,ticket))
    @GetMapping("/v1/service/sla-escalations/{event}")
    fun inboxDetail(http: HttpServletRequest, @PathVariable event: UUID) = noStore(service.inboxDetail(actor(http), event))
    @PostMapping("/v1/service/sla-escalations/{event}/acknowledgements")
    fun acknowledgeInbox(http: HttpServletRequest, @PathVariable event: UUID, @RequestBody input: ContractSlaInboxAcknowledgement) =
        noStore(service.acknowledgeInbox(actor(http), event, input, context(http, input.operationId)))
    @PostMapping("/v1/projects/{project}/contract-sla")
    fun prepare(http:HttpServletRequest,@PathVariable project:UUID,@RequestBody input:ContractSlaPrepare)=
        noStore(service.prepare(actor(http),project,input,context(http,input.operationId)))
    @PostMapping("/v1/projects/{project}/support-tickets/{ticket}/contract-sla")
    fun record(http:HttpServletRequest,@PathVariable project:UUID,@PathVariable ticket:UUID,@RequestBody input:ContractSlaEventInput)=
        noStore(service.record(actor(http),project,ticket,input,context(http,input.operationId)))

    private fun actor(http:HttpServletRequest)=HiltechRequestContext.current(http).identityId?.let(UUID::fromString)
        ?: throw ProductApiException("UNAUTHENTICATED","Sign in first.",HttpStatus.UNAUTHORIZED)
    private fun context(http:HttpServletRequest,operation:UUID)=HiltechRequestContext.current(http).also {
        IdempotencyKeyContract.requireMatches(it.idempotencyKey,operation)
    }.correlationId
    private fun <T> noStore(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}
private fun ResultSet.sid(column:String):UUID=getObject(column,UUID::class.java)
private fun slaHidden():Nothing=throw ProductApiException("CONTRACT_SLA_UNAVAILABLE","Authorized service contract required.",HttpStatus.NOT_FOUND)
private fun slaInvalid():Nothing=throw ProductApiException("CONTRACT_SLA_INVALID","Check the contractual calendar or source evidence.",HttpStatus.UNPROCESSABLE_ENTITY)
private fun slaStale():Nothing=throw ProductApiException("CONTRACT_SLA_STALE","Reload the contractual SLA source.",HttpStatus.CONFLICT)
