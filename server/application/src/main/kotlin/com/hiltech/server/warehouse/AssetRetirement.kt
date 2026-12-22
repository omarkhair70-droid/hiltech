package com.hiltech.server.warehouse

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
import com.hiltech.server.platform.IdempotencyKeyContract
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.IdempotentCommandOutcome
import com.hiltech.server.platform.IdempotentCommandSpec
import com.hiltech.server.platform.ProductApiException
import jakarta.servlet.http.HttpServletRequest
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
import java.time.ZoneOffset
import java.util.UUID

const val ASSET_RETIREMENT_SUBJECT = "ASSET_RETIREMENT_REQUEST"
private const val RETIREMENT_POLICY = "ASSET_RETIREMENT_REVIEW"
private const val RETIREMENT_REVIEWER = "ASSET_RETIREMENT_REVIEWER"
private val dispositions = setOf("SCRAP", "SALE", "TRANSFER_OUT", "WRITE_OFF")

data class AssetRetirementPrepare(
    val operationId: UUID, val assetVersion: Long, val custodyMovementId: UUID,
    val condition: AssetCondition, val disposition: String, val assessment: String,
)
data class AssetRetirementFinalize(
    val operationId: UUID, val result: String, val reference: String, val notes: String, val saleInvoiceNumber: String? = null,
)
data class AssetRetirementDto(
    val id: UUID, val assetId: UUID, val assetCode: String, val locationCode: String, val condition: String,
    val disposition: String, val assessment: String, val state: String, val reference: String?, val notes: String?,
    val financeSaleJournalId: UUID?, val canRecord: Boolean, val canCancel: Boolean,
)
data class AssetRetirementPage(
    val assetId: UUID, val canPrepare: Boolean, val assetVersion: Long, val custodyMovementId: UUID?,
    val actions: List<String>, val history: List<AssetRetirementDto>,
)
internal data class AssetRetirementSnapshot(
    val subject: ApprovalSubjectRef, val actor: UUID, val assetVersion: Long, val custody: UUID, val storage: UUID,
    val policy: Int, val binding: UUID, val bindingVersion: Long, val data: AssetRetirementDto,
)

@Component
class AssetRetirementSource(
    private val jdbc: JdbcTemplate, private val assets: AssetPassportPersistence,
    private val warehouse: WarehousePersistencePort, private val authority: WarehouseAuthorizationPort,
    private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun asset(id: UUID, lock: Boolean = false) = assets.asset(id, lock)
    internal fun custody(id: UUID) = assets.custody(id)

    internal fun manager(actor: UUID, a: AssetIdentityView): Boolean {
        val w = a.warehouseId?.let(warehouse::warehouse)?.takeIf { it.organizationId == a.organizationId && it.active } ?: return false
        return authority.canManageMaster(actor, w)
    }

    internal fun physical(actor: UUID, a: AssetIdentityView, c: AssetCustodyView): Boolean {
        val s = c.storageLocationId?.let(warehouse::storageLocation)?.takeIf {
            it.organizationId == a.organizationId && it.warehouseId == a.warehouseId && it.lifecycleState == StorageLocationLifecycle.ACTIVE
        } ?: return false
        return c.employeeId == null && c.workOrderId == null && authority.canTransferStock(actor, s)
    }

    internal fun reviewer(org: UUID, author: UUID): Triple<Int, UUID, Long>? {
        val at = clock.instant()
        val p = approvals.loadActivePolicy(org, RETIREMENT_POLICY, at)?.takeIf {
            it.organizationId == org && it.mode == ApprovalPolicyMode.SINGLE && it.approvalRequired && it.authorityKey == RETIREMENT_REVIEWER
        } ?: return null
        val b = approvals.resolveCurrentAuthority(org, RETIREMENT_REVIEWER, at)?.takeIf {
            it.organizationId == org && it.authorityKey == RETIREMENT_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != author && approvals.isActiveOrganizationMember(org, it.principalId, at)
        } ?: return null
        return Triple(p.versionNumber, b.id, b.version)
    }

    internal fun rows(org: UUID, asset: UUID) = jdbc.query("$select WHERE r.organization_id=? AND r.asset_id=? ORDER BY r.created_at DESC,r.id LIMIT 100",
        { rs, _ -> snapshot(rs) }, org, asset)

    internal fun one(org: UUID, id: UUID) = jdbc.query("$select WHERE r.organization_id=? AND r.id=?",
        { rs, _ -> snapshot(rs) }, org, id).singleOrNull()

    internal fun stillCurrent(r: AssetRetirementSnapshot): Boolean {
        val a = asset(r.data.assetId) ?: return false
        val c = custody(a.id) ?: return false
        return a.organizationId == r.subject.organizationId && a.lifecycle == "RETIREMENT_REQUESTED" && a.version == r.assetVersion + 1 &&
            c.sourceMovementId == r.custody && c.storageLocationId == r.storage && c.employeeId == null && c.workOrderId == null
    }

    override fun supports(subjectType: String) = subjectType == ASSET_RETIREMENT_SUBJECT

    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val r = one(subject.organizationId, subject.subjectId)?.takeIf { it.subject == subject && it.data.state == "UNDECIDED" } ?: return false
        val a = asset(r.data.assetId) ?: return false
        val c = custody(a.id) ?: return false
        return stillCurrent(r) && manager(r.actor, a) && physical(r.actor, a, c) &&
            reviewer(subject.organizationId, r.actor) == Triple(r.policy, r.binding, r.bindingVersion)
    }

    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor != context.requesterUserId && context.policyKey == RETIREMENT_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))

    private fun snapshot(r: ResultSet): AssetRetirementSnapshot {
        val id = r.retirementId("id")
        return AssetRetirementSnapshot(ApprovalSubjectRef(r.retirementId("organization_id"), ASSET_RETIREMENT_SUBJECT, id, r.getLong("review_version")),
            r.retirementId("created_by"), r.getLong("asset_version"), r.retirementId("custody_movement_id"), r.retirementId("storage_location_id"),
            r.getInt("policy_version"), r.retirementId("reviewer_binding_id"), r.getLong("reviewer_binding_version"),
            AssetRetirementDto(id, r.retirementId("asset_id"), r.getString("asset_code"), r.getString("location_code"),
                r.getString("observed_condition"), r.getString("proposed_disposition"), r.getString("assessment"),
                r.getString("result") ?: "UNDECIDED", r.getString("reference"), r.getString("notes"),
                r.getObject("finance_sale_journal_id", UUID::class.java), false, false))
    }

    private val select = """
        SELECT r.*,a.asset_code,s.code AS location_code,o.result,o.reference,o.notes,o.finance_sale_journal_id
        FROM asset_retirement_request r JOIN asset a ON a.id=r.asset_id
        JOIN storage_location s ON s.id=r.storage_location_id
        LEFT JOIN asset_retirement_outcome o ON o.request_id=r.id
    """.trimIndent()
}

@Service
class AssetRetirementService(
    private val jdbc: JdbcTemplate, private val source: AssetRetirementSource, private val approvals: ApprovalEngineService,
    private val approvalStore: ApprovalPersistencePort, private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun page(actor: UUID, asset: UUID): AssetRetirementPage {
        val a = managed(actor, asset)
        val c = source.custody(asset)
        val physical = c != null && source.physical(actor, a, c)
        val reserved = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM asset_reservation WHERE asset_id=? AND state='ACTIVE')",
            Boolean::class.java, asset) ?: true
        return AssetRetirementPage(asset, physical && !reserved && a.lifecycle == "ACTIVE" && source.reviewer(a.organizationId, actor) != null,
            a.version, c?.sourceMovementId, dispositions.toList(), source.rows(a.organizationId, asset).map { view(it, physical) })
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): AssetRetirementDto {
        val a = approvalStore.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType == ASSET_RETIREMENT_SUBJECT && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: retirementUnavailable()
        reads.one(actor, approval)
        val r = source.one(a.organizationId, a.subjectId)?.takeIf {
            it.subject.subjectVersion == a.subjectVersion && source.isCurrent(it.subject)
        } ?: retirementStale()
        return r.data.copy(state = "PENDING")
    }

    @Transactional
    fun prepare(ctx: AssetCommandContext, asset: UUID, input: AssetRetirementPrepare): AssetRetirementDto {
        val before = managed(ctx.actor, asset)
        val id = retirementUuid("asset-retirement:${ctx.operationId}")
        val assessment = retirementText(input.assessment, 4000)
        if (input.disposition !in dispositions || input.condition.name == "UNKNOWN") retirementInvalid()
        write(ctx, id, "ASSET_RETIREMENT_REQUESTED", "$asset|$input") {
            val a = lock(ctx.actor, asset)
            val c = source.custody(asset)?.takeIf {
                it.sourceMovementId == input.custodyMovementId && source.physical(ctx.actor, a, it)
            } ?: retirementStale()
            val policy = source.reviewer(a.organizationId, ctx.actor) ?: retirementUnavailable()
            val digest = MessageDigest.getInstance("SHA-256").digest("$input|$asset|${c.storageLocationId}|$policy".encodeToByteArray())
            val version = ByteBuffer.wrap(digest).long.and(Long.MAX_VALUE).coerceAtLeast(1)
            jdbc.update("""
                INSERT INTO asset_retirement_request(id,organization_id,asset_id,asset_version,storage_location_id,custody_movement_id,
                    observed_condition,proposed_disposition,assessment,created_by,created_at,review_version,policy_version,
                    reviewer_binding_id,reviewer_binding_version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), id, a.organizationId, asset, input.assetVersion, c.storageLocationId, c.sourceMovementId,
                input.condition.name, input.disposition, assessment, ctx.actor, clock.instant().atOffset(ZoneOffset.UTC),
                version, policy.first, policy.second, policy.third)
            val review = approvals.requestException(ctx.actor, retirementUuid("asset-retirement-review:$id"),
                ApprovalSubjectRef(a.organizationId, ASSET_RETIREMENT_SUBJECT, id, version), RETIREMENT_POLICY,
                "ASSET_RETIREMENT_REVIEW", null, ctx.correlationId, allowAuthorityBypass = false)
            if (review.state != ApprovalRequestState.PENDING || review.approvalRequestId == null || review.policyVersion != policy.first)
                retirementStale()
        }
        return view(source.one(before.organizationId, id) ?: retirementStale(), true)
    }

    @Transactional
    fun finalize(ctx: AssetCommandContext, asset: UUID, id: UUID, input: AssetRetirementFinalize): AssetRetirementDto {
        val before = managed(ctx.actor, asset)
        val result = input.result.takeIf { it in setOf("CANCELLED", "RETIRED") } ?: retirementInvalid()
        val reference = retirementText(input.reference, 180)
        val notes = retirementText(input.notes, 2000)
        write(ctx, id, "ASSET_RETIREMENT_OUTCOME_RECORDED", "$asset|$id|$input") {
            val a = lock(ctx.actor, asset)
            val c = source.custody(asset)
            val r = source.one(a.organizationId, id)?.takeIf { it.data.assetId == asset } ?: retirementUnavailable()
            val view = view(r, c != null && source.physical(ctx.actor, a, c))
            if ((result == "RETIRED" && !view.canRecord) || (result == "CANCELLED" && !view.canCancel)) retirementStale()
            val saleNumber = input.saleInvoiceNumber?.trim()?.takeIf(String::isNotBlank)
            val isSale = result == "RETIRED" && r.data.disposition == "SALE"
            if (isSale != (saleNumber != null)) retirementInvalid()
            val journal = saleNumber?.let { number ->
                jdbc.query("""
                    SELECT j.id FROM finance_ar_posted_journal j JOIN finance_ar_issued_invoice v
                        ON v.id=j.issued_invoice_id AND v.organization_id=j.organization_id
                    WHERE j.organization_id=? AND v.invoice_number=?
                """.trimIndent(), { rs, _ -> rs.retirementId("id") }, a.organizationId, number).singleOrNull() ?: retirementStale()
            }
            jdbc.update("""
                INSERT INTO asset_retirement_outcome(id,request_id,organization_id,asset_id,result,reference,notes,
                    finance_sale_journal_id,recorded_by,recorded_at,correlation_id)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(), retirementUuid("asset-retirement-outcome:${ctx.operationId}"), id, a.organizationId, asset, result,
                reference, notes, journal, ctx.actor, clock.instant().atOffset(ZoneOffset.UTC), ctx.correlationId)
        }
        return view(source.one(before.organizationId, id) ?: retirementStale(), false)
    }

    private fun managed(actor: UUID, asset: UUID) = source.asset(asset)?.takeIf { source.manager(actor, it) } ?: retirementUnavailable()
    private fun lock(actor: UUID, asset: UUID) = source.asset(asset, lock = true)?.takeIf { source.manager(actor, it) } ?: retirementUnavailable()

    private fun view(r: AssetRetirementSnapshot, physical: Boolean): AssetRetirementDto {
        if (r.data.state != "UNDECIDED") return r.data
        val status = approvals.subjectStatus(r.subject, RETIREMENT_POLICY)?.state?.name ?: "UNAVAILABLE"
        val current = source.stillCurrent(r)
        return r.data.copy(state = status, canRecord = current && physical && status == "APPROVED", canCancel = current)
    }

    private fun write(ctx: AssetCommandContext, target: UUID, action: String, stamp: String, block: () -> Unit) {
        try {
            commands.execute(IdempotentCommandSpec(ctx.operationId, ctx.actor, action, ASSET_RETIREMENT_SUBJECT, target,
                IdempotencyKeyContract.fingerprint(stamp), ctx.correlationId)) {
                block()
                audit.append(AuditEventRecord(actorUserId = ctx.actor, action = action, targetType = ASSET_RETIREMENT_SUBJECT,
                    targetId = target, occurredAt = clock.instant(), correlationId = ctx.correlationId))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) {
            retirementStale()
        }
    }
}

@RestController
class AssetRetirementController(private val service: AssetRetirementService) {
    @GetMapping("/v1/assets/{asset}/retirement")
    fun page(http: HttpServletRequest, @PathVariable asset: UUID) = noStore(service.page(http.assetActor(), asset))

    @GetMapping("/v1/asset-retirement-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(http.assetActor(), approval))

    @PostMapping("/v1/assets/{asset}/retirement")
    fun prepare(http: HttpServletRequest, @PathVariable asset: UUID, @RequestBody input: AssetRetirementPrepare) =
        noStore(service.prepare(http.assetContext(input.operationId), asset, input))

    @PostMapping("/v1/assets/{asset}/retirement/{id}/outcome")
    fun finalize(http: HttpServletRequest, @PathVariable asset: UUID, @PathVariable id: UUID, @RequestBody input: AssetRetirementFinalize) =
        noStore(service.finalize(http.assetContext(input.operationId), asset, id, input))

    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}

private fun retirementUuid(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray())
private fun ResultSet.retirementId(name: String): UUID = getObject(name, UUID::class.java)
private fun retirementText(value: String, max: Int) = value.trim().takeIf { it.length in 1..max } ?: retirementInvalid()
private fun retirementInvalid(): Nothing = throw ProductApiException("ASSET_RETIREMENT_INVALID", "Check the disposal assessment and signed reference.", HttpStatus.UNPROCESSABLE_ENTITY)
private fun retirementUnavailable(): Nothing = throw ProductApiException("ASSET_RETIREMENT_UNAVAILABLE", "Authorized warehouse asset required.", HttpStatus.NOT_FOUND)
private fun retirementStale(): Nothing = throw ProductApiException("ASSET_RETIREMENT_STALE", "Reload the asset, custody or approved disposal record.", HttpStatus.CONFLICT)
