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
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

const val SUPPLIER_RETURN_SUBJECT = "PROCUREMENT_SUPPLIER_RETURN"
private const val RETURN_POLICY = "PROCUREMENT_SUPPLIER_RETURN_REVIEW"
private const val RETURN_REVIEWER = "PROCUREMENT_SUPPLIER_RETURN_REVIEWER"

data class PrepareSupplierReturnClaim(
    val operationId: UUID, val receivingLineId: UUID, val lineVersion: Long,
    val quantity: String, val reason: String, val requestedResolution: String,
)
data class RecordSupplierReturnDispatch(val operationId: UUID, val signedHandoffReference: String)
data class RecordSupplierReturnResponse(
    val operationId: UUID, val kind: String, val quantity: String,
    val documentReference: String, val documentLineReference: String, val notes: String,
)
data class RecordSupplierReplacementReceipt(
    val operationId: UUID, val responseId: UUID, val quantity: String, val condition: String,
    val deliveryDocumentReference: String, val deliveryLineReference: String,
)
data class SupplierReplacementReceiptDto(
    val id: UUID, val responseId: UUID, val receivingRecordId: UUID, val quantity: String,
    val condition: String, val documentReference: String, val documentLineReference: String,
)
data class SupplierReturnResponseDto(
    val id: UUID, val kind: String, val quantity: String, val documentReference: String,
    val documentLineReference: String, val notes: String, val recordedAt: String,
    val replacementReceived: String? = null, val replacementRemaining: String? = null,
)
data class SupplierReturnResponseSummary(
    val replacementQuantity: String, val creditQuantity: String, val refusedQuantity: String, val unansweredQuantity: String,
)
data class SupplierReturnCapacity(
    val receivingLineId: UUID, val purchaseOrderId: UUID, val poCode: String,
    val itemCode: String, val itemName: String, val lineVersion: Long, val unitCode: String,
    val receivedQuantity: String, val remainingQuantity: String,
)
data class SupplierReturnClaimDto(
    val id: UUID, val receivingRecordId: UUID, val receivingLineId: UUID, val purchaseOrderId: UUID,
    val poCode: String, val itemCode: String, val itemName: String, val quantity: String, val unitCode: String,
    val reason: String, val requestedResolution: String, val state: String,
    val canDispatch: Boolean = false, val dispatchReference: String? = null, val dispatchMovementId: UUID? = null,
    val canRecordResponse: Boolean = false, val responseSummary: SupplierReturnResponseSummary? = null,
    val responses: List<SupplierReturnResponseDto> = emptyList(),
    val replacementReceipts: List<SupplierReplacementReceiptDto> = emptyList(),
)
data class SupplierReturnPage(
    val receivingRecordId: UUID, val canPrepare: Boolean, val lines: List<SupplierReturnCapacity>, val claims: List<SupplierReturnClaimDto>,
)
internal data class SupplierReturnSnapshot(
    val subject: ApprovalSubjectRef, val preparer: UUID, val lineVersion: Long,
    val policy: Int, val binding: UUID, val bindingVersion: Long, val dto: SupplierReturnClaimDto,
)
internal data class SupplierReturnSourceLine(val org: UUID, val location: UUID, val dto: SupplierReturnCapacity)

internal fun supplierReturnQuantity(raw: String): BigDecimal? =
    raw.trim().takeIf { Regex("""[0-9]{1,14}(\.[0-9]{1,6})?""").matches(it) }
        ?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }

@Component
class SupplierReturnClaimSource(
    private val jdbc: JdbcTemplate, private val receiving: ReceivingPersistence,
    private val warehouse: WarehousePersistencePort, private val authority: WarehouseAuthorizationPort,
    private val approvals: ApprovalPersistencePort, private val clock: Clock,
) : ApprovalSubjectVersionSource, ApprovalDecisionConstraint {
    internal fun authorized(actor: UUID, record: UUID): ReceivingRecordView? {
        val r = receiving.record(record) ?: return null
        val s = warehouse.storageLocation(r.destinationStorageLocationId)?.takeIf {
            it.organizationId == r.organizationId && it.lifecycleState == StorageLocationLifecycle.ACTIVE
        } ?: return null
        val w = s.warehouseId?.let(warehouse::warehouse)?.takeIf { it.active && it.organizationId == r.organizationId } ?: return null
        return r.takeIf { authority.canManageMaster(actor, w) && authority.canReceiveAt(actor, s) }
    }

    internal fun canDispatch(actor: UUID, record: UUID): Boolean {
        val r = authorized(actor, record) ?: return false
        val location = warehouse.storageLocation(r.destinationStorageLocationId) ?: return false
        return authority.canTransferStock(actor, location)
    }

    internal fun reviewer(org: UUID, author: UUID): Triple<Int, UUID, Long>? {
        val at = clock.instant()
        val p = approvals.loadActivePolicy(org, RETURN_POLICY, at)?.takeIf {
            it.organizationId == org && it.mode == ApprovalPolicyMode.SINGLE && it.approvalRequired && it.authorityKey == RETURN_REVIEWER
        } ?: return null
        val b = approvals.resolveCurrentAuthority(org, RETURN_REVIEWER, at)?.takeIf {
            it.organizationId == org && it.authorityKey == RETURN_REVIEWER && it.principalType.name == "USER" &&
                it.principalId != author && approvals.isActiveOrganizationMember(org, it.principalId, at)
        } ?: return null
        return Triple(p.versionNumber, b.id, b.version)
    }

    internal fun lines(org: UUID, record: UUID) = jdbc.query(
        "SELECT * FROM procurement_supplier_return_claim_capacity WHERE organization_id=? AND receiving_record_id=? ORDER BY receiving_line_id",
        { r, _ -> capacity(r) }, org, record)

    internal fun line(org: UUID, record: UUID, line: UUID) = jdbc.query(
        "SELECT * FROM procurement_supplier_return_claim_capacity WHERE organization_id=? AND receiving_record_id=? AND receiving_line_id=?",
        { r, _ -> capacity(r) }, org, record, line).singleOrNull()

    internal fun rows(org: UUID, record: UUID) = jdbc.query(
        "$select WHERE c.organization_id=? AND c.receiving_record_id=? ORDER BY c.prepared_at DESC,c.id",
        { r, _ -> snapshot(r) }, org, record)

    internal fun one(org: UUID, id: UUID) = jdbc.query(
        "$select WHERE c.organization_id=? AND c.id=?", { r, _ -> snapshot(r) }, org, id).singleOrNull()

    internal fun responseSummary(org: UUID, dispatch: UUID) = jdbc.query(
        "SELECT * FROM procurement_supplier_return_response_summary WHERE organization_id=? AND dispatch_id=?",
        { r, _ -> SupplierReturnResponseSummary(r.getBigDecimal("replacement_quantity").toPlainString(),
            r.getBigDecimal("credit_quantity").toPlainString(), r.getBigDecimal("refused_quantity").toPlainString(),
            r.getBigDecimal("unanswered_quantity").toPlainString()) }, org, dispatch).singleOrNull()

    internal fun responses(org: UUID, dispatch: UUID) = jdbc.query(
        """SELECT r.*,b.received_quantity AS replacement_received,b.remaining_quantity AS replacement_remaining
            FROM procurement_supplier_return_response r LEFT JOIN procurement_supplier_replacement_response_balance b
                ON b.organization_id=r.organization_id AND b.response_id=r.id
            WHERE r.organization_id=? AND r.dispatch_id=? ORDER BY r.recorded_at,r.id""".trimIndent(),
        { r, _ -> SupplierReturnResponseDto(r.returnId("id"), r.getString("response_kind"), r.getBigDecimal("quantity").toPlainString(),
            r.getString("document_reference"), r.getString("document_line_reference"), r.getString("notes"),
            r.getObject("recorded_at", java.time.OffsetDateTime::class.java).toString(),
            r.getBigDecimal("replacement_received")?.toPlainString(),r.getBigDecimal("replacement_remaining")?.toPlainString()) }, org, dispatch)

    internal fun replacements(org: UUID, dispatch: UUID) = jdbc.query("""
        SELECT x.* FROM procurement_supplier_replacement_receipt x JOIN procurement_supplier_return_response r
          ON r.organization_id=x.organization_id AND r.id=x.response_id
        WHERE x.organization_id=? AND r.dispatch_id=? ORDER BY x.recorded_at,x.id
    """.trimIndent(), { r, _ -> SupplierReplacementReceiptDto(r.returnId("id"),r.returnId("response_id"),
        r.returnId("receiving_record_id"),r.getBigDecimal("quantity").toPlainString(),r.getString("condition_received"),
        r.getString("delivery_document_reference"),r.getString("delivery_line_reference")) },org,dispatch)

    internal fun stockAvailable(row: SupplierReturnSnapshot): Boolean = jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM procurement_supplier_return_claim_capacity c
          JOIN stock_balance b ON b.organization_id=c.organization_id AND b.stock_item_id=c.expected_stock_item_id
            AND b.storage_location_id=c.destination_storage_location_id
          JOIN stock_item i ON i.organization_id=c.organization_id AND i.id=c.expected_stock_item_id
          WHERE c.organization_id=? AND c.receiving_line_id=? AND i.active
          AND b.on_hand_qty-current_reserved_stock(i.id,b.storage_location_id,?)-b.damaged_qty-b.quarantine_qty>=?)
    """.trimIndent(), Boolean::class.java, row.subject.organizationId, row.dto.receivingLineId,
        clock.instant().atOffset(ZoneOffset.UTC), row.dto.quantity.toBigDecimal()) == true

    override fun supports(subjectType: String) = subjectType == SUPPLIER_RETURN_SUBJECT
    override fun isCurrent(subject: ApprovalSubjectRef): Boolean {
        if (!supports(subject.subjectType)) return false
        val c = one(subject.organizationId, subject.subjectId)?.takeIf { it.subject == subject } ?: return false
        val d = c.dto
        if (d.dispatchMovementId != null) return false
        val r = authorized(c.preparer, d.receivingRecordId)?.takeIf { it.organizationId == subject.organizationId } ?: return false
        val l = line(r.organizationId, r.id, d.receivingLineId)?.dto ?: return false
        return l.purchaseOrderId == d.purchaseOrderId && l.lineVersion == c.lineVersion && l.unitCode == d.unitCode &&
            d.quantity.toBigDecimal() <= l.receivedQuantity.toBigDecimal() &&
            reviewer(subject.organizationId, c.preparer) == Triple(c.policy, c.binding, c.bindingVersion)
    }
    override fun canDecide(actor: UUID, context: ApprovalDecisionContext, decision: ApprovalDecisionType) =
        actor != context.requesterUserId && context.policyKey == RETURN_POLICY &&
            isCurrent(ApprovalSubjectRef(context.organizationId, context.subjectType, context.subjectId, context.subjectVersion))

    private fun capacity(r: ResultSet) = SupplierReturnSourceLine(r.returnId("organization_id"), r.returnId("destination_storage_location_id"),
        SupplierReturnCapacity(r.returnId("receiving_line_id"), r.returnId("purchase_order_id"), r.getString("po_code"),
            r.getString("item_code"), r.getString("item_name"), r.getLong("line_version"), r.getString("unit_code"),
            r.getBigDecimal("received_quantity").toPlainString(), r.getBigDecimal("remaining_quantity").toPlainString()))

    private fun snapshot(r: ResultSet): SupplierReturnSnapshot {
        val id = r.returnId("id")
        return SupplierReturnSnapshot(ApprovalSubjectRef(r.returnId("organization_id"), SUPPLIER_RETURN_SUBJECT, id, r.getLong("subject_version")),
            r.returnId("prepared_by"), r.getLong("receipt_line_version"), r.getInt("policy_version"),
            r.returnId("reviewer_binding_id"), r.getLong("reviewer_binding_version"),
            SupplierReturnClaimDto(id, r.returnId("receiving_record_id"), r.returnId("receiving_line_id"), r.returnId("purchase_order_id"),
                r.getString("po_code"), r.getString("item_code"), r.getString("item_name"), r.getBigDecimal("quantity").toPlainString(),
                r.getString("unit_code"), r.getString("reason"), r.getString("requested_resolution"), "UNAVAILABLE",
                dispatchReference = r.getString("dispatch_reference"), dispatchMovementId = r.getObject("dispatch_movement_id", UUID::class.java)))
    }
    private val select = """
        SELECT c.*,p.po_code,s.item_code,s.name AS item_name,d.signed_handoff_reference AS dispatch_reference,
            d.id AS dispatch_movement_id
        FROM procurement_supplier_return_claim c
        JOIN procurement_purchase_order p ON p.organization_id=c.organization_id AND p.id=c.purchase_order_id
        JOIN stock_item s ON s.organization_id=p.organization_id AND s.id=p.stock_item_id
        LEFT JOIN procurement_supplier_return_dispatch d ON d.organization_id=c.organization_id AND d.claim_id=c.id
    """.trimIndent()
}

@Service
class SupplierReturnClaimService(
    private val jdbc: JdbcTemplate, private val source: SupplierReturnClaimSource,
    private val approvals: ApprovalEngineService, private val stores: ApprovalPersistencePort, private val reads: ApprovalReadService,
    private val commands: IdempotentCommandExecutor, private val audit: AuditEventWriter, private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun page(actor: UUID, record: UUID): SupplierReturnPage {
        val r = source.authorized(actor, record) ?: returnUnavailable()
        val lines = source.lines(r.organizationId, record).map { it.dto }
        return SupplierReturnPage(record, source.reviewer(r.organizationId, actor) != null &&
            lines.any { it.remainingQuantity.toBigDecimal().signum() > 0 }, lines,
            source.rows(r.organizationId, record).map { view(it, actor) })
    }

    @Transactional(readOnly = true)
    fun review(actor: UUID, approval: UUID): SupplierReturnClaimDto {
        val a = stores.loadPendingAssignedRequest(approval)?.takeIf {
            it.subjectType == SUPPLIER_RETURN_SUBJECT && it.state == ApprovalRequestState.PENDING && it.requesterUserId != actor
        } ?: returnUnavailable()
        reads.one(actor, approval)
        val row = source.one(a.organizationId, a.subjectId)?.takeIf {
            it.subject.subjectVersion == a.subjectVersion && source.isCurrent(it.subject)
        } ?: returnStale()
        return row.dto.copy(state = "PENDING")
    }

    @Transactional
    fun prepare(ctx: StockCommandContext, record: UUID, input: PrepareSupplierReturnClaim): SupplierReturnClaimDto {
        val r = source.authorized(ctx.actor, record) ?: returnUnavailable()
        val amount = supplierReturnQuantity(input.quantity) ?: returnInvalid()
        val reason = input.reason.trim().takeIf { it.length in 12..2000 && it.none { ch -> ch.code < 32 } } ?: returnInvalid()
        if (input.requestedResolution !in setOf("REPLACEMENT","CREDIT","UNDECIDED")) returnInvalid()
        val id = UUID.nameUUIDFromBytes("supplier-return:${ctx.operationId}".encodeToByteArray())
        val action = "SUPPLIER_RETURN_CLAIM_PREPARED"
        try {
            commands.execute(IdempotentCommandSpec(ctx.operationId, ctx.actor, action, SUPPLIER_RETURN_SUBJECT, id,
                IdempotencyKeyContract.fingerprint("$record|$input"), ctx.correlationId)) {
                val current = source.authorized(ctx.actor, record)?.takeIf { it.organizationId == r.organizationId } ?: returnUnavailable()
                val line = source.line(current.organizationId, record, input.receivingLineId)?.dto ?: returnStale()
                if (line.lineVersion != input.lineVersion || amount > line.remainingQuantity.toBigDecimal()) returnStale()
                val reviewer = source.reviewer(current.organizationId, ctx.actor) ?: returnUnavailable()
                val digest = MessageDigest.getInstance("SHA-256").digest("$record|$input|$line|$reviewer".encodeToByteArray())
                val version = ByteBuffer.wrap(digest).long.and(Long.MAX_VALUE).coerceAtLeast(1)
                jdbc.update("""
                    INSERT INTO procurement_supplier_return_claim(id,organization_id,receiving_record_id,receiving_line_id,
                        purchase_order_id,receipt_line_version,quantity,unit_code,reason,requested_resolution,prepared_by,
                        prepared_at,subject_version,policy_version,reviewer_binding_id,reviewer_binding_version)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(), id, current.organizationId, record, input.receivingLineId, line.purchaseOrderId, line.lineVersion,
                    amount, line.unitCode, reason, input.requestedResolution, ctx.actor, clock.instant().atOffset(ZoneOffset.UTC),
                    version, reviewer.first, reviewer.second, reviewer.third)
                val ref = ApprovalSubjectRef(current.organizationId, SUPPLIER_RETURN_SUBJECT, id, version)
                val review = approvals.requestException(ctx.actor, UUID.nameUUIDFromBytes("supplier-return-review:$id".encodeToByteArray()),
                    ref, RETURN_POLICY, RETURN_POLICY, null, ctx.correlationId, allowAuthorityBypass = false)
                if (review.state != ApprovalRequestState.PENDING || review.approvalRequestId == null || review.policyVersion != reviewer.first) returnStale()
                audit.append(AuditEventRecord(actorUserId = ctx.actor, action = action, targetType = SUPPLIER_RETURN_SUBJECT,
                    targetId = id, occurredAt = clock.instant(), correlationId = ctx.correlationId))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { returnStale() }
        return view(source.one(r.organizationId, id) ?: returnStale(), ctx.actor)
    }

    @Transactional
    fun dispatch(ctx: StockCommandContext, record: UUID, claim: UUID, input: RecordSupplierReturnDispatch): SupplierReturnClaimDto {
        val r = source.authorized(ctx.actor, record) ?: returnUnavailable()
        if (!source.canDispatch(ctx.actor, record)) returnUnavailable()
        val reference = input.signedHandoffReference.trim().takeIf { it.length in 8..180 && it.none { ch -> ch.code < 32 } } ?: returnInvalid()
        val row = source.one(r.organizationId, claim)?.takeIf { it.dto.receivingRecordId == record } ?: returnUnavailable()
        val id = UUID.nameUUIDFromBytes("supplier-return-dispatch:${ctx.operationId}".encodeToByteArray())
        val action = "SUPPLIER_RETURN_DISPATCH_RECORDED"
        try {
            commands.execute(IdempotentCommandSpec(ctx.operationId, ctx.actor, action, SUPPLIER_RETURN_SUBJECT, claim,
                IdempotencyKeyContract.fingerprint("$record|$claim|$input"), ctx.correlationId)) {
                val current = source.one(r.organizationId, claim) ?: returnStale()
                if (!view(current, ctx.actor).canDispatch || current.subject != row.subject) returnStale()
                jdbc.update("""
                    INSERT INTO procurement_supplier_return_dispatch(id,organization_id,claim_id,operation_id,signed_handoff_reference,
                        recorded_by,recorded_at,correlation_id) VALUES(?,?,?,?,?,?,?,?)
                """.trimIndent(), id, r.organizationId, claim, ctx.operationId, reference,
                    ctx.actor, clock.instant().atOffset(ZoneOffset.UTC), ctx.correlationId)
                audit.append(AuditEventRecord(actorUserId=ctx.actor, action=action, targetType=SUPPLIER_RETURN_SUBJECT,
                    targetId=claim, occurredAt=clock.instant(), correlationId=ctx.correlationId))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { returnStale() }
        return view(source.one(r.organizationId, claim) ?: returnStale(), ctx.actor)
    }

    @Transactional
    fun recordResponse(ctx: StockCommandContext, record: UUID, claim: UUID, input: RecordSupplierReturnResponse): SupplierReturnClaimDto {
        val r = source.authorized(ctx.actor, record) ?: returnUnavailable()
        val row = source.one(r.organizationId, claim)?.takeIf { it.dto.receivingRecordId == record } ?: returnUnavailable()
        val dispatch = row.dto.dispatchMovementId ?: returnStale()
        val amount = supplierReturnQuantity(input.quantity) ?: returnInvalid()
        if (input.kind !in setOf("REPLACEMENT_PROMISED","CREDIT_PROMISED","REFUSED")) returnInvalid()
        val document = input.documentReference.trim().takeIf { it.length in 3..180 && it.none { ch -> ch.code < 32 } } ?: returnInvalid()
        val line = input.documentLineReference.trim().takeIf { it.length in 1..100 && it.none { ch -> ch.code < 32 } } ?: returnInvalid()
        val notes = input.notes.trim().takeIf { it.length in 1..2000 && it.none { ch -> ch.code < 32 } } ?: returnInvalid()
        val id = UUID.nameUUIDFromBytes("supplier-return-response:${ctx.operationId}".encodeToByteArray())
        val action = "SUPPLIER_RETURN_RESPONSE_RECORDED"
        try {
            commands.execute(IdempotentCommandSpec(ctx.operationId, ctx.actor, action, SUPPLIER_RETURN_SUBJECT, claim,
                IdempotencyKeyContract.fingerprint("$record|$claim|$input"), ctx.correlationId)) {
                if (source.authorized(ctx.actor, record)?.organizationId != r.organizationId) returnUnavailable()
                val summary = source.responseSummary(r.organizationId, dispatch) ?: returnStale()
                if (amount > summary.unansweredQuantity.toBigDecimal()) returnStale()
                val inserted = jdbc.update("""
                    INSERT INTO procurement_supplier_return_response(id,operation_id,organization_id,dispatch_id,
                        supplier_organization_id,response_kind,quantity,document_reference,document_line_reference,notes,
                        recorded_by,recorded_at,correlation_id)
                    SELECT ?,?,?,?,p.supplier_organization_id,?,?,?,?,?,?,?,?
                    FROM procurement_purchase_order p WHERE p.organization_id=? AND p.id=?
                """.trimIndent(), id, ctx.operationId, r.organizationId, dispatch, input.kind, amount, document, line, notes,
                    ctx.actor, clock.instant().atOffset(ZoneOffset.UTC), ctx.correlationId, r.organizationId, row.dto.purchaseOrderId)
                if (inserted != 1) returnStale()
                audit.append(AuditEventRecord(actorUserId=ctx.actor, action=action, targetType=SUPPLIER_RETURN_SUBJECT,
                    targetId=claim, occurredAt=clock.instant(), correlationId=ctx.correlationId))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { returnStale() }
        return view(source.one(r.organizationId, claim) ?: returnStale(), ctx.actor)
    }

    @Transactional
    fun receiveReplacement(ctx: StockCommandContext, record: UUID, claim: UUID, input: RecordSupplierReplacementReceipt): SupplierReturnClaimDto {
        val r = source.authorized(ctx.actor, record) ?: returnUnavailable()
        val row = source.one(r.organizationId, claim)?.takeIf { it.dto.receivingRecordId == record } ?: returnUnavailable()
        val dispatch = row.dto.dispatchMovementId ?: returnStale()
        val amount = supplierReturnQuantity(input.quantity) ?: returnInvalid()
        if (input.condition !in setOf("GOOD","FAIR")) returnInvalid()
        val document = input.deliveryDocumentReference.trim().takeIf { it.length in 3..180 && it.none { ch -> ch.code < 32 } } ?: returnInvalid()
        val line = input.deliveryLineReference.trim().takeIf { it.length in 1..100 && it.none { ch -> ch.code < 32 } } ?: returnInvalid()
        val id = UUID.nameUUIDFromBytes("supplier-replacement:${ctx.operationId}".encodeToByteArray())
        val action = "SUPPLIER_REPLACEMENT_RECEIVED"
        try {
            commands.execute(IdempotentCommandSpec(ctx.operationId,ctx.actor,action,SUPPLIER_RETURN_SUBJECT,claim,
                IdempotencyKeyContract.fingerprint("$record|$claim|$input"),ctx.correlationId)) {
                if (source.authorized(ctx.actor,record)?.organizationId != r.organizationId) returnUnavailable()
                val response = source.responses(r.organizationId,dispatch).singleOrNull {
                    it.id == input.responseId && it.kind == "REPLACEMENT_PROMISED"
                } ?: returnStale()
                if (amount > (response.replacementRemaining?.toBigDecimalOrNull() ?: returnStale())) returnStale()
                val inserted = jdbc.update("""
                    INSERT INTO procurement_supplier_replacement_receipt(id,operation_id,organization_id,response_id,
                        supplier_organization_id,receiving_record_id,quantity,condition_received,delivery_document_reference,
                        delivery_line_reference,recorded_by,recorded_at,correlation_id)
                    SELECT ?,?,?,r.id,r.supplier_organization_id,?,?,?,?,?,?,?,?
                    FROM procurement_supplier_return_response r WHERE r.organization_id=? AND r.dispatch_id=? AND r.id=?
                """.trimIndent(),id,ctx.operationId,r.organizationId,id,amount,input.condition,document,line,ctx.actor,
                    clock.instant().atOffset(ZoneOffset.UTC),ctx.correlationId,r.organizationId,dispatch,input.responseId)
                if (inserted != 1) returnStale()
                audit.append(AuditEventRecord(actorUserId=ctx.actor,action=action,targetType=SUPPLIER_RETURN_SUBJECT,
                    targetId=claim,occurredAt=clock.instant(),correlationId=ctx.correlationId))
                IdempotentCommandOutcome(action)
            }
        } catch (_: DataIntegrityViolationException) { returnStale() }
        return view(source.one(r.organizationId,claim) ?: returnStale(),ctx.actor)
    }

    private fun view(row: SupplierReturnSnapshot, actor: UUID): SupplierReturnClaimDto {
        row.dto.dispatchMovementId?.let { dispatch ->
            val summary = source.responseSummary(row.subject.organizationId, dispatch) ?: returnStale()
            return row.dto.copy(state = if (summary.unansweredQuantity.toBigDecimal().signum() == 0)
                "RESPONSE_RECORDED" else "DISPATCHED", canDispatch = false,
                canRecordResponse = summary.unansweredQuantity.toBigDecimal().signum() > 0 &&
                    source.authorized(actor, row.dto.receivingRecordId) != null,
                responseSummary = summary, responses = source.responses(row.subject.organizationId, dispatch),
                replacementReceipts = source.replacements(row.subject.organizationId, dispatch))
        }
        val status = approvals.subjectStatus(row.subject, RETURN_POLICY)?.state?.name ?: "UNAVAILABLE"
        return row.dto.copy(state = status, canDispatch = status == "APPROVED" &&
            source.canDispatch(actor, row.dto.receivingRecordId) && source.isCurrent(row.subject) && source.stockAvailable(row))
    }
}

@RestController
class SupplierReturnClaimController(private val service: SupplierReturnClaimService) {
    @GetMapping("/v1/receiving/{record}/supplier-return-claims")
    fun page(http: HttpServletRequest, @PathVariable record: UUID) = noStore(service.page(http.stockActor(), record))
    @PostMapping("/v1/receiving/{record}/supplier-return-claims")
    fun prepare(http: HttpServletRequest, @PathVariable record: UUID, @RequestBody input: PrepareSupplierReturnClaim) =
        noStore(service.prepare(http.stockContext(input.operationId), record, input))
    @PostMapping("/v1/receiving/{record}/supplier-return-claims/{claim}/dispatch")
    fun dispatch(http: HttpServletRequest, @PathVariable record: UUID, @PathVariable claim: UUID, @RequestBody input: RecordSupplierReturnDispatch) =
        noStore(service.dispatch(http.stockContext(input.operationId), record, claim, input))
    @PostMapping("/v1/receiving/{record}/supplier-return-claims/{claim}/responses")
    fun response(http: HttpServletRequest, @PathVariable record: UUID, @PathVariable claim: UUID, @RequestBody input: RecordSupplierReturnResponse) =
        noStore(service.recordResponse(http.stockContext(input.operationId), record, claim, input))
    @PostMapping("/v1/receiving/{record}/supplier-return-claims/{claim}/replacement-receipts")
    fun replacement(http: HttpServletRequest, @PathVariable record: UUID, @PathVariable claim: UUID, @RequestBody input: RecordSupplierReplacementReceipt) =
        noStore(service.receiveReplacement(http.stockContext(input.operationId),record,claim,input))
    @GetMapping("/v1/supplier-return-reviews/{approval}")
    fun review(http: HttpServletRequest, @PathVariable approval: UUID) = noStore(service.review(http.stockActor(), approval))
    private fun <T> noStore(value: T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}
private fun ResultSet.returnId(name: String): UUID = getObject(name, UUID::class.java)
private fun returnInvalid(): Nothing = throw ProductApiException("SUPPLIER_RETURN_INVALID", "Check quantity, reason and requested resolution.", HttpStatus.UNPROCESSABLE_ENTITY)
private fun returnUnavailable(): Nothing = throw ProductApiException("SUPPLIER_RETURN_UNAVAILABLE", "Authorized warehouse and independent reviewer required.", HttpStatus.NOT_FOUND)
private fun returnStale(): Nothing = throw ProductApiException("SUPPLIER_RETURN_STALE", "Reload the accepted receipt and remaining claim capacity.", HttpStatus.CONFLICT)
