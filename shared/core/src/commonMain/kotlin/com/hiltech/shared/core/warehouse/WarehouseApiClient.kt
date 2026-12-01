package com.hiltech.shared.core.warehouse

import com.hiltech.shared.core.network.HiltechApiClient
import com.hiltech.shared.core.network.HiltechRequestOptions
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLQueryComponent
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException

/**
 * Same HILTECH authenticated HTTP transport as People/Projects.
 *
 * Phase 5 / Slice 01 is online-only setup and import review. This client
 * intentionally does not enqueue offline inventory or custody commands.
 */
class WarehouseApiClient(
    private val api: HiltechApiClient,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    },
) {
    suspend fun employeeWarehouseResponsibilities(
        employeeId: String,
        installationId: String,
    ): EmployeeWarehouseResponsibilitiesDto = get(
        "/v1/employees/" + uuid(employeeId) + "/warehouse-responsibilities",
        installationId,
        EmployeeWarehouseResponsibilitiesDto.serializer(),
    )

    suspend fun applyEmployeeWarehouseAuthority(
        intent: EmployeeWarehouseAuthorityIntent,
        installationId: String,
        priorOutcomeUnknown: Boolean = false,
        onCommandSending: () -> Unit = {},
    ): WarehouseAuthorityCommandResponseDto {
        require(intent.authorityKey in setOf("WAREHOUSE_VIEWER", "WAREHOUSE_OPERATOR"))
        uuid(intent.organizationId)
        uuid(intent.principalId)
        uuid(intent.employeeId)
        require(intent.employeeVersion >= 1)
        if (!priorOutcomeUnknown) {
            val employee = try {
                employeeWarehouseResponsibilities(intent.employeeId, installationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw EmployeeWarehousePreparationException("EMPLOYEE_RESPONSIBILITY_PREFLIGHT_FAILED")
            }
            if (employee.employeeId != intent.employeeId || employee.organizationId != intent.organizationId ||
                employee.employeeVersion != intent.employeeVersion || employee.linkedIdentityId != intent.principalId ||
                employee.accountStatus != "CURRENT" || employee.scope != "MANAGED_WAREHOUSES_ONLY") {
                throw EmployeeWarehousePreparationException("EMPLOYEE_RESPONSIBILITY_TARGET_CHANGED")
            }
        }
        // Unknown retries deliberately retain the captured account and operation.
        // People links cannot transfer this account to another person; Warehouse
        // rechecks current membership when executing the existing command.
        onCommandSending()
        val result = when (intent.action) {
            "GRANT" -> grantWarehouseAuthority(
                intent.warehouseId,
                WarehouseAuthorityGrantRequestDto(
                    operationId = intent.operationId,
                    authorityKey = intent.authorityKey,
                    principalType = "USER",
                    principalId = intent.principalId,
                    effectiveFrom = intent.effectiveFrom,
                    clientOccurredAt = intent.clientOccurredAt,
                ),
                installationId,
            )
            "END" -> endWarehouseAuthority(
                intent.warehouseId,
                requireNotNull(intent.bindingId),
                AuthorityEndRequestDto(
                    operationId = intent.operationId,
                    baseVersion = requireNotNull(intent.baseVersion).also { require(it >= 1) },
                    clientOccurredAt = intent.clientOccurredAt,
                ),
                installationId,
            )
            else -> error("Unknown warehouse responsibility action")
        }
        // A response for another employee/warehouse is not an acknowledgement.
        require(result.warehouseId == intent.warehouseId && result.principalId == intent.principalId)
        require(result.organizationId == intent.organizationId && result.operationId == intent.operationId)
        require(result.principalType == "USER" && result.authorityKey == intent.authorityKey)
        // A successful grant may have been ended before its lost response is
        // replayed. Its acknowledgement and present-day access are separate.
        require(if (intent.action == "GRANT") result.current || result.replayed else !result.current)
        uuid(result.bindingId)
        require(result.version >= 1)
        if (intent.action == "END") require(result.bindingId == intent.bindingId)
        return result
    }

    suspend fun fulfillmentRecipients(warehouse: String, search: String, installationId: String): List<FulfillmentEmployeeChoiceDto> =
        get("/v1/warehouses/" + uuid(warehouse) + "/fulfillment-recipients?search=" + search.encodeURLQueryComponent(),
            installationId, ListSerializer(FulfillmentEmployeeChoiceDto.serializer()))

    suspend fun issueReservedStock(id: String, request: IssueReservedStockDto, installationId: String): StockFulfillmentReceiptDto =
        post("/v1/stock-items/" + uuid(id) + "/issue", request.operationId,
            json.encodeToString(IssueReservedStockDto.serializer(), request), installationId, StockFulfillmentReceiptDto.serializer())

    suspend fun returnUnusedStock(id: String, request: AdjustIssuedStockDto, installationId: String): StockFulfillmentReceiptDto =
        post("/v1/stock-items/" + uuid(id) + "/return-unused", request.operationId,
            json.encodeToString(AdjustIssuedStockDto.serializer(), request), installationId, StockFulfillmentReceiptDto.serializer())

    suspend fun consumeIssuedStock(id: String, request: AdjustIssuedStockDto, installationId: String): StockFulfillmentReceiptDto =
        post("/v1/stock-items/" + uuid(id) + "/consume", request.operationId,
            json.encodeToString(AdjustIssuedStockDto.serializer(), request), installationId, StockFulfillmentReceiptDto.serializer())

    suspend fun issuedStockDirectory(id: String, warehouse: String, search: String, installationId: String): IssuedStockDirectoryDto =
        get("/v1/stock-items/" + uuid(id) + "/issued-directory?warehouseId=" + uuid(warehouse) +
            "&search=" + search.encodeURLQueryComponent(), installationId, IssuedStockDirectoryDto.serializer())

    suspend fun stockFulfillmentHistory(id: String, warehouse: String, search: String, installationId: String,
        afterRecordedAt: String? = null, afterMovementId: String? = null): StockFulfillmentHistoryDto {
        val supplied = listOf(afterRecordedAt, afterMovementId).count { it != null }
        require(supplied == 0 || supplied == 2) { "Stock history cursor must be complete." }
        val cursor = if (supplied == 0) "" else
            "&afterRecordedAt=" + requireNotNull(afterRecordedAt).encodeURLQueryComponent() +
                "&afterMovementId=" + uuid(requireNotNull(afterMovementId))
        return get("/v1/stock-items/" + uuid(id) + "/fulfillment-history?warehouseId=" + uuid(warehouse) +
            "&search=" + search.encodeURLQueryComponent() + cursor,
            installationId, StockFulfillmentHistoryDto.serializer())
    }

    suspend fun issuedStock(id: String, work: String, installationId: String): List<IssuedStockContextDto> =
        get("/v1/stock-items/" + uuid(id) + "/issued-context?workOrderId=" + uuid(work), installationId,
            ListSerializer(IssuedStockContextDto.serializer()))

    suspend fun dueAssetReturns(warehouse: String, installationId: String, afterExpectedReturnAt: String? = null,
        afterAssetCode: String? = null, afterAssetId: String? = null): AssetDueReturnQueueDto {
        val supplied = listOf(afterExpectedReturnAt, afterAssetCode, afterAssetId).count { it != null }
        require(supplied == 0 || supplied == 3) { "Due-return cursor must be complete." }
        val cursor = if (supplied == 0) "" else {
            "&afterExpectedReturnAt=" + requireNotNull(afterExpectedReturnAt).encodeURLQueryComponent() +
                "&afterAssetCode=" + requireNotNull(afterAssetCode).encodeURLQueryComponent() +
                "&afterAssetId=" + uuid(requireNotNull(afterAssetId))
        }
        val path = "/v1/warehouses/" + uuid(warehouse) + "/due-asset-returns" +
            if (cursor.isEmpty()) "" else "?" + cursor.removePrefix("&")
        return get(path, installationId, AssetDueReturnQueueDto.serializer())
    }

    suspend fun checkoutReservedAsset(id: String, request: CheckoutReservedAssetDto, installationId: String): PhysicalAssetReceiptDto =
        post("/v1/assets/" + uuid(id) + "/checkout", request.operationId,
            json.encodeToString(CheckoutReservedAssetDto.serializer(), request), installationId, PhysicalAssetReceiptDto.serializer())

    suspend fun returnPhysicalAsset(id: String, request: ReturnPhysicalAssetDto, installationId: String): PhysicalAssetReceiptDto =
        post("/v1/assets/" + uuid(id) + "/return", request.operationId,
            json.encodeToString(ReturnPhysicalAssetDto.serializer(), request), installationId, PhysicalAssetReceiptDto.serializer())

    suspend fun transferPhysicalAsset(id: String, request: TransferPhysicalAssetDto, installationId: String): PhysicalAssetReceiptDto =
        post("/v1/assets/" + uuid(id) + "/transfer", request.operationId,
            json.encodeToString(TransferPhysicalAssetDto.serializer(), request), installationId, PhysicalAssetReceiptDto.serializer())

    suspend fun inspectPhysicalReturn(id: String, returned: String, request: InspectPhysicalReturnDto, installationId: String): PhysicalAssetReceiptDto =
        post("/v1/assets/" + uuid(id) + "/returns/" + uuid(returned) + "/inspect", request.operationId,
            json.encodeToString(InspectPhysicalReturnDto.serializer(), request), installationId, PhysicalAssetReceiptDto.serializer())

    suspend fun workResourceCatalog(work: String, installationId: String): WorkResourceCatalogDto =
        get("/v1/work-orders/" + uuid(work) + "/resource-catalog", installationId, WorkResourceCatalogDto.serializer())

    suspend fun workResourceCandidates(work: String, installationId: String): WorkResourceCandidatesDto =
        get("/v1/work-orders/" + uuid(work) + "/resource-candidates", installationId, WorkResourceCandidatesDto.serializer())

    suspend fun workReservations(work: String, installationId: String): List<ReservationDto> =
        get("/v1/work-orders/" + uuid(work) + "/resource-reservations", installationId, ListSerializer(ReservationDto.serializer()))

    suspend fun reservationQueue(warehouse: String, installationId: String): WarehouseReservationQueueDto =
        get("/v1/reservations?warehouseId=" + uuid(warehouse), installationId, WarehouseReservationQueueDto.serializer())

    suspend fun requestResource(work: String, requirement: String, request: RequestWorkResourceDto, installationId: String): WorkResourceDemandDto =
        post("/v1/work-orders/" + uuid(work) + "/resource-requirements/" + uuid(requirement) + "/request", request.operationId,
            json.encodeToString(RequestWorkResourceDto.serializer(), request), installationId, WorkResourceDemandDto.serializer())

    suspend fun reserveAsset(id: String, request: ReserveAssetDto, installationId: String): ReservationDto =
        post("/v1/assets/" + uuid(id) + "/reserve", request.operationId,
            json.encodeToString(ReserveAssetDto.serializer(), request), installationId, ReservationDto.serializer())

    suspend fun reserveStock(id: String, request: ReserveStockDto, installationId: String): ReservationDto =
        post("/v1/stock-items/" + uuid(id) + "/reserve", request.operationId,
            json.encodeToString(ReserveStockDto.serializer(), request), installationId, ReservationDto.serializer())

    suspend fun releaseReservation(kind: String, id: String, request: ReleaseReservationDto, installationId: String): ReservationDto {
        val route = when (kind) {
            "ASSET" -> "/v1/asset-reservations/"
            "STOCK" -> "/v1/stock-reservations/"
            else -> error("Unknown reservation kind")
        }
        return post(route + uuid(id) + "/release", request.operationId,
            json.encodeToString(ReleaseReservationDto.serializer(), request), installationId, ReservationDto.serializer())
    }

    suspend fun assetServiceQueue(warehouse: String, afterCode: String?, installationId: String): List<AssetServiceQueueEntryDto> =
        get("/v1/assets/service-queue?warehouseId=" + uuid(warehouse) +
            (afterCode?.let { "&afterCode=" + it.encodeURLQueryComponent() } ?: ""),
            installationId, ListSerializer(AssetServiceQueueEntryDto.serializer()))

    suspend fun assetAvailability(id: String, installationId: String): AssetAvailabilityDto =
        get("/v1/assets/" + uuid(id) + "/availability", installationId, AssetAvailabilityDto.serializer())

    suspend fun assetServiceDetail(id: String, installationId: String): AssetServiceDetailDto =
        get("/v1/assets/" + uuid(id) + "/service-history", installationId, AssetServiceDetailDto.serializer())

    suspend fun assetIncidents(id: String, installationId: String): List<AssetIncidentDto> =
        get("/v1/assets/" + uuid(id) + "/incidents", installationId, ListSerializer(AssetIncidentDto.serializer()))

    suspend fun reportAssetIncident(id: String, request: ReportAssetIncidentDto, installationId: String): AssetIncidentDto =
        post("/v1/assets/" + uuid(id) + "/incidents", request.operationId,
            json.encodeToString(ReportAssetIncidentDto.serializer(), request), installationId, AssetIncidentDto.serializer())

    suspend fun changeAssetIncident(
        id: String, incidentId: String, request: ChangeAssetIncidentDto, installationId: String,
    ): AssetIncidentDto = post("/v1/assets/" + uuid(id) + "/incidents/" + uuid(incidentId) + "/transition", request.operationId,
        json.encodeToString(ChangeAssetIncidentDto.serializer(), request), installationId, AssetIncidentDto.serializer())

    suspend fun recordAssetCalibration(id: String, request: RecordAssetCalibrationDto, installationId: String): AssetCalibrationDto =
        post("/v1/assets/" + uuid(id) + "/calibrations", request.operationId,
            json.encodeToString(RecordAssetCalibrationDto.serializer(), request), installationId, AssetCalibrationDto.serializer())

    suspend fun sendAssetMaintenance(id: String, request: SendAssetMaintenanceDto, installationId: String): AssetMaintenanceDto =
        post("/v1/assets/" + uuid(id) + "/maintenance/send", request.operationId,
            json.encodeToString(SendAssetMaintenanceDto.serializer(), request), installationId, AssetMaintenanceDto.serializer())

    suspend fun completeAssetMaintenance(id: String, request: CompleteAssetMaintenanceDto, installationId: String): AssetMaintenanceDto =
        post("/v1/assets/" + uuid(id) + "/maintenance/complete", request.operationId,
            json.encodeToString(CompleteAssetMaintenanceDto.serializer(), request), installationId, AssetMaintenanceDto.serializer())

    suspend fun assetCatalog(warehouseId: String, installationId: String): AssetCatalogDto =
        get("/v1/asset-types?warehouseId=" + uuid(warehouseId), installationId, AssetCatalogDto.serializer())

    suspend fun assets(warehouseId: String, search: String, afterCode: String?, installationId: String): List<AssetIdentityDto> =
        get("/v1/assets?warehouseId=" + uuid(warehouseId) + "&search=" + search.encodeURLQueryComponent() +
            (afterCode?.let { "&afterCode=" + it.encodeURLQueryComponent() } ?: ""),
            installationId, ListSerializer(AssetIdentityDto.serializer()))

    suspend fun assetPassport(id: String, installationId: String): AssetPassportDto =
        get("/v1/assets/" + uuid(id), installationId, AssetPassportDto.serializer())

    internal suspend fun retirement(asset: String, installationId: String): AssetRetirementPageDto =
        get("/v1/assets/" + uuid(asset) + "/retirement", installationId, AssetRetirementPageDto.serializer())

    internal suspend fun prepareRetirement(asset: String, input: PrepareRetirementDto, installationId: String): AssetRetirementDto =
        post("/v1/assets/" + uuid(asset) + "/retirement", input.operationId,
            json.encodeToString(PrepareRetirementDto.serializer(), input), installationId, AssetRetirementDto.serializer())

    internal suspend fun recordRetirement(asset: String, id: String, input: FinalizeRetirementDto, installationId: String): AssetRetirementDto =
        post("/v1/assets/" + uuid(asset) + "/retirement/" + uuid(id) + "/outcome", input.operationId,
            json.encodeToString(FinalizeRetirementDto.serializer(), input), installationId, AssetRetirementDto.serializer())

    suspend fun assetMovements(id: String, installationId: String): List<AssetMovementDto> =
        get("/v1/assets/" + uuid(id) + "/movements", installationId, ListSerializer(AssetMovementDto.serializer()))

    suspend fun lookupAssetTag(code: String, installationId: String): AssetTagLookupDto {
        val opaqueCode = code.trim()
        require(Regex("[A-Za-z0-9_-]{1,128}").matches(opaqueCode))
        return get("/v1/assets/by-tag/" + opaqueCode, installationId, AssetTagLookupDto.serializer())
    }

    suspend fun registerAsset(request: AssetRegistrationDto, installationId: String): AssetPassportDto =
        post("/v1/assets", request.operationId, json.encodeToString(AssetRegistrationDto.serializer(), request),
            installationId, AssetPassportDto.serializer())

    suspend fun tagAsset(id: String, request: AssetTagCommandDto, installationId: String): AssetTagDto {
        val action = if (request.previousTagId == null) "/tags" else "/replace-tag"
        return post("/v1/assets/" + uuid(id) + action, request.operationId,
            json.encodeToString(AssetTagCommandDto.serializer(), request), installationId, AssetTagDto.serializer())
    }

    suspend fun openAssetCustody(id: String, request: OpenAssetCustodyDto, installationId: String): AssetPassportDto =
        post("/v1/assets/" + uuid(id) + "/opening-custody", request.operationId,
            json.encodeToString(OpenAssetCustodyDto.serializer(), request), installationId, AssetPassportDto.serializer())

    suspend fun correctAssetCustody(id: String, request: CorrectAssetCustodyDto, installationId: String): AssetPassportDto =
        post("/v1/assets/" + uuid(id) + "/correct-custody", request.operationId,
            json.encodeToString(CorrectAssetCustodyDto.serializer(), request), installationId, AssetPassportDto.serializer())

    suspend fun approveAssetImport(
        batchId: String, rowId: String, request: ApproveAssetImportDto, installationId: String,
    ): AssetPassportDto =
        post("/v1/inventory-imports/" + uuid(batchId) + "/rows/" + uuid(rowId) + "/approve-asset",
            request.operationId, json.encodeToString(ApproveAssetImportDto.serializer(), request), installationId, AssetPassportDto.serializer())

    suspend fun stockCatalog(organizationId: String, installationId: String): StockCatalogDto =
        get("/v1/stock-catalog?organizationId=" + uuid(organizationId), installationId, StockCatalogDto.serializer())

    suspend fun stockItems(organizationId: String, installationId: String, afterCode: String? = null): List<StockItemDto> =
        get("/v1/stock-items?organizationId=" + uuid(organizationId) +
            (afterCode?.let { "&afterCode=" + it.encodeURLQueryComponent() } ?: ""),
            installationId, ListSerializer(StockItemDto.serializer()))

    suspend fun searchStockItems(
        organizationId: String,
        search: String,
        installationId: String,
    ): List<StockItemDto> {
        val query = search.trim()
        require(query.isNotEmpty() && query.length <= 160)
        return get(
            "/v1/stock-items?organizationId=" + uuid(organizationId) +
                "&search=" + query.encodeURLQueryComponent(),
            installationId,
            ListSerializer(StockItemDto.serializer()),
        )
    }

    suspend fun stockItem(id: String, installationId: String): StockItemDto =
        get("/v1/stock-items/" + uuid(id), installationId, StockItemDto.serializer())

    suspend fun stockBalances(id: String, installationId: String): List<StockBalanceDto> =
        get("/v1/stock-items/" + uuid(id) + "/balances", installationId, ListSerializer(StockBalanceDto.serializer()))

    suspend fun stockMovements(id: String, installationId: String): List<StockMovementDto> =
        get("/v1/stock-items/" + uuid(id) + "/movements", installationId, ListSerializer(StockMovementDto.serializer()))

    suspend fun registerStockUnit(request: RegisterStockUnitDto, installationId: String): StockUnitDto =
        post("/v1/stock-units", request.operationId, json.encodeToString(RegisterStockUnitDto.serializer(), request),
            installationId, StockUnitDto.serializer())

    suspend fun createStockItem(request: CreateStockItemDto, installationId: String): StockItemDto =
        post("/v1/stock-items", request.operationId, json.encodeToString(CreateStockItemDto.serializer(), request),
            installationId, StockItemDto.serializer())

    suspend fun approveStockItem(batchId: String, rowId: String, request: ApproveStockItemDto, installationId: String): StockItemDto =
        post("/v1/inventory-imports/" + uuid(batchId) + "/rows/" + uuid(rowId) + "/approve-stock-item",
            request.operationId, json.encodeToString(ApproveStockItemDto.serializer(), request),
            installationId, StockItemDto.serializer())

    suspend fun initializeStockOpening(id: String, request: InitializeStockOpeningDto, installationId: String): StockMovementReceiptDto =
        post("/v1/stock-items/" + uuid(id) + "/opening-balance", request.operationId,
            json.encodeToString(InitializeStockOpeningDto.serializer(), request), installationId, StockMovementReceiptDto.serializer())

    suspend fun transferStock(id: String, request: TransferStockDto, installationId: String): StockMovementReceiptDto =
        post("/v1/stock-items/" + uuid(id) + "/transfer", request.operationId,
            json.encodeToString(TransferStockDto.serializer(), request), installationId, StockMovementReceiptDto.serializer())

    suspend fun receivingDirectory(
        warehouseId: String, installationId: String, afterUpdatedAt: String? = null, afterId: String? = null,
    ): ReceivingDirectoryDto {
        val supplied = listOf(afterUpdatedAt, afterId).count { it != null }
        require(supplied == 0 || supplied == 2) { "Receiving cursor must be complete." }
        val cursor = if (supplied == 0) "" else
            "&afterUpdatedAt=" + requireNotNull(afterUpdatedAt).encodeURLQueryComponent() +
                "&afterId=" + uuid(requireNotNull(afterId))
        return get("/v1/receiving?warehouseId=" + uuid(warehouseId) + cursor,
            installationId, ReceivingDirectoryDto.serializer())
    }

    internal suspend fun supplierReturnClaims(record: String, installationId: String): SupplierReturnPageDto =
        get("/v1/receiving/" + uuid(record) + "/supplier-return-claims", installationId, SupplierReturnPageDto.serializer())

    internal suspend fun prepareSupplierReturn(record: String, input: PrepareSupplierReturnDto, installationId: String): SupplierReturnClaimDto =
        post("/v1/receiving/" + uuid(record) + "/supplier-return-claims", input.operationId,
            json.encodeToString(PrepareSupplierReturnDto.serializer(), input), installationId, SupplierReturnClaimDto.serializer())

    internal suspend fun dispatchSupplierReturn(record: String, claim: String, input: RecordSupplierReturnDispatchDto, installationId: String): SupplierReturnClaimDto =
        post("/v1/receiving/" + uuid(record) + "/supplier-return-claims/" + uuid(claim) + "/dispatch", input.operationId,
            json.encodeToString(RecordSupplierReturnDispatchDto.serializer(), input), installationId, SupplierReturnClaimDto.serializer())

    internal suspend fun recordSupplierReturnResponse(record: String, claim: String, input: RecordSupplierReturnResponseDto, installationId: String): SupplierReturnClaimDto =
        post("/v1/receiving/" + uuid(record) + "/supplier-return-claims/" + uuid(claim) + "/responses", input.operationId,
            json.encodeToString(RecordSupplierReturnResponseDto.serializer(), input), installationId, SupplierReturnClaimDto.serializer())

    internal suspend fun receiveSupplierReplacement(record: String, claim: String, input: RecordSupplierReplacementReceiptDto, installationId: String): SupplierReturnClaimDto =
        post("/v1/receiving/" + uuid(record) + "/supplier-return-claims/" + uuid(claim) + "/replacement-receipts", input.operationId,
            json.encodeToString(RecordSupplierReplacementReceiptDto.serializer(), input), installationId, SupplierReturnClaimDto.serializer())

    suspend fun receivingDetail(id: String, installationId: String): ReceivingDetailDto =
        get("/v1/receiving/" + uuid(id), installationId, ReceivingDetailDto.serializer())

    suspend fun createReceiving(request: CreateReceivingDto, installationId: String): ReceivingRecordResultDto =
        post("/v1/receiving", request.operationId, json.encodeToString(CreateReceivingDto.serializer(), request),
            installationId, ReceivingRecordResultDto.serializer())

    suspend fun addReceivingStockLine(
        id: String, request: AddReceivingStockLineDto, installationId: String,
    ): ReceivingLineResultDto =
        post("/v1/receiving/" + uuid(id) + "/lines", request.operationId,
            json.encodeToString(AddReceivingStockLineDto.serializer(), request),
            installationId, ReceivingLineResultDto.serializer())

    suspend fun receiveStockLine(
        id: String, request: ReceiveStockLineDto, installationId: String,
    ): ReceivingStockReceiptDto =
        post("/v1/receiving/" + uuid(id) + "/receive-line", request.operationId,
            json.encodeToString(ReceiveStockLineDto.serializer(), request),
            installationId, ReceivingStockReceiptDto.serializer())

    suspend fun addReceivingAssetLine(
        id: String, request: AddReceivingAssetLineDto, installationId: String,
    ): ReceivingLineResultDto =
        post("/v1/receiving/" + uuid(id) + "/asset-lines", request.operationId,
            json.encodeToString(AddReceivingAssetLineDto.serializer(), request),
            installationId, ReceivingLineResultDto.serializer())

    suspend fun receiveAssetLine(
        id: String, request: ReceiveAssetLineDto, installationId: String,
    ): ReceivingAssetReceiptDto =
        post("/v1/receiving/" + uuid(id) + "/receive-asset-line", request.operationId,
            json.encodeToString(ReceiveAssetLineDto.serializer(), request),
            installationId, ReceivingAssetReceiptDto.serializer())

    suspend fun addReceivingDiscrepancy(
        id: String, request: AddReceivingDiscrepancyDto, installationId: String,
    ): ReceivingDiscrepancyResultDto =
        post("/v1/receiving/" + uuid(id) + "/discrepancies", request.operationId,
            json.encodeToString(AddReceivingDiscrepancyDto.serializer(), request),
            installationId, ReceivingDiscrepancyResultDto.serializer())

    suspend fun rejectPoReceivingStockLine(
        id: String, request: RejectPoReceivingStockLineDto, installationId: String,
    ): ReceivingDiscrepancyResultDto =
        post("/v1/receiving/" + uuid(id) + "/reject-po-line", request.operationId,
            json.encodeToString(RejectPoReceivingStockLineDto.serializer(), request),
            installationId, ReceivingDiscrepancyResultDto.serializer())

    suspend fun completeReceiving(
        id: String, request: CompleteReceivingDto, installationId: String,
    ): ReceivingRecordResultDto =
        post("/v1/receiving/" + uuid(id) + "/complete", request.operationId,
            json.encodeToString(CompleteReceivingDto.serializer(), request),
            installationId, ReceivingRecordResultDto.serializer())

    suspend fun createStocktake(
        request: CreateStocktakeDto, installationId: String,
    ): StocktakeSessionResultDto =
        post("/v1/stocktakes", request.operationId,
            json.encodeToString(CreateStocktakeDto.serializer(), request),
            installationId, StocktakeSessionResultDto.serializer())

    suspend fun stocktake(id: String, installationId: String): StocktakeDetailDto =
        get("/v1/stocktakes/" + uuid(id), installationId, StocktakeDetailDto.serializer())

    suspend fun startStocktake(
        id: String, request: StartStocktakeDto, installationId: String,
    ): StocktakeSessionResultDto =
        post("/v1/stocktakes/" + uuid(id) + "/start", request.operationId,
            json.encodeToString(StartStocktakeDto.serializer(), request),
            installationId, StocktakeSessionResultDto.serializer())

    suspend fun recordStockCount(
        id: String, request: RecordStockCountDto, installationId: String,
    ): StockCountResultDto =
        post("/v1/stocktakes/" + uuid(id) + "/counts", request.operationId,
            json.encodeToString(RecordStockCountDto.serializer(), request),
            installationId, StockCountResultDto.serializer())

    suspend fun submitStocktake(
        id: String, request: SubmitStocktakeDto, installationId: String,
    ): StocktakeSubmitResultDto =
        post("/v1/stocktakes/" + uuid(id) + "/submit", request.operationId,
            json.encodeToString(SubmitStocktakeDto.serializer(), request),
            installationId, StocktakeSubmitResultDto.serializer())

    suspend fun stocktakeVariances(id: String, installationId: String): StocktakeVariancesDto =
        get("/v1/stocktakes/" + uuid(id) + "/variances", installationId, StocktakeVariancesDto.serializer())

    suspend fun requestInventoryAdjustment(
        discrepancyId: String, request: RequestInventoryAdjustmentDto, installationId: String,
    ): InventoryAdjustmentRequestResultDto =
        post("/v1/inventory-discrepancies/" + uuid(discrepancyId) + "/request-adjustment", request.operationId,
            json.encodeToString(RequestInventoryAdjustmentDto.serializer(), request),
            installationId, InventoryAdjustmentRequestResultDto.serializer())

    suspend fun applyInventoryAdjustment(
        requestId: String, request: ApplyInventoryAdjustmentDto, installationId: String,
    ): InventoryAdjustmentApplyResultDto =
        post("/v1/inventory-adjustments/" + uuid(requestId) + "/apply", request.operationId,
            json.encodeToString(ApplyInventoryAdjustmentDto.serializer(), request),
            installationId, InventoryAdjustmentApplyResultDto.serializer())

    suspend fun warehouseCommandCenter(
        warehouseId: String,
        installationId: String,
    ): WarehouseCommandCenterDto =
        get(
            "/v1/warehouses/" + uuid(warehouseId) + "/command-center",
            installationId,
            WarehouseCommandCenterDto.serializer(),
        )

    suspend fun warehouses(
        organizationId: String,
        installationId: String,
    ): WarehouseListDto =
        get(
            "/v1/warehouses?organizationId=" + uuid(organizationId),
            installationId,
            WarehouseListDto.serializer(),
        )

    suspend fun warehouse(
        warehouseId: String,
        installationId: String,
    ): WarehouseDto =
        get(
            "/v1/warehouses/" + uuid(warehouseId),
            installationId,
            WarehouseDto.serializer(),
        )

    suspend fun createWarehouse(
        request: WarehouseCreateRequestDto,
        installationId: String,
    ): WarehouseCreateResponseDto =
        post(
            "/v1/warehouses",
            request.operationId,
            json.encodeToString(WarehouseCreateRequestDto.serializer(), request),
            installationId,
            WarehouseCreateResponseDto.serializer(),
        )

    suspend fun storageLocations(
        organizationId: String,
        installationId: String,
    ): StorageLocationListDto =
        get(
            "/v1/storage-locations?organizationId=" + uuid(organizationId),
            installationId,
            StorageLocationListDto.serializer(),
        )

    suspend fun warehouseStorageLocations(
        warehouseId: String,
        installationId: String,
    ): StorageLocationListDto =
        get(
            "/v1/warehouses/" + uuid(warehouseId) + "/storage-locations",
            installationId,
            StorageLocationListDto.serializer(),
        )

    suspend fun storageLocation(
        storageLocationId: String,
        installationId: String,
    ): StorageLocationDto =
        get(
            "/v1/storage-locations/" + uuid(storageLocationId),
            installationId,
            StorageLocationDto.serializer(),
        )

    suspend fun createStorageLocation(
        request: StorageLocationCreateRequestDto,
        installationId: String,
        warehouseId: String? = null,
    ): StorageLocationCreateResponseDto {
        val path = if (warehouseId == null) {
            "/v1/storage-locations"
        } else {
            "/v1/warehouses/" + uuid(warehouseId) + "/storage-locations"
        }
        return post(
            path,
            request.operationId,
            json.encodeToString(StorageLocationCreateRequestDto.serializer(), request),
            installationId,
            StorageLocationCreateResponseDto.serializer(),
        )
    }

    suspend fun importBatches(
        organizationId: String,
        installationId: String,
    ): InventoryImportBatchDirectoryDto =
        get(
            "/v1/inventory-imports?organizationId=" + uuid(organizationId),
            installationId,
            InventoryImportBatchDirectoryDto.serializer(),
        )

    suspend fun importBatch(
        batchId: String,
        installationId: String,
    ): InventoryImportBatchDto =
        get(
            "/v1/inventory-imports/" + uuid(batchId),
            installationId,
            InventoryImportBatchDto.serializer(),
        )

    suspend fun createImportBatch(
        request: InventoryImportBatchCreateRequestDto,
        installationId: String,
    ): InventoryImportBatchCreateResponseDto =
        post(
            "/v1/inventory-imports",
            request.operationId,
            json.encodeToString(InventoryImportBatchCreateRequestDto.serializer(), request),
            installationId,
            InventoryImportBatchCreateResponseDto.serializer(),
        )

    suspend fun stageImportRow(
        batchId: String,
        request: InventoryImportRowCreateRequestDto,
        installationId: String,
    ): InventoryImportRowCommandResponseDto =
        post(
            "/v1/inventory-imports/" + uuid(batchId) + "/rows",
            request.operationId,
            json.encodeToString(InventoryImportRowCreateRequestDto.serializer(), request),
            installationId,
            InventoryImportRowCommandResponseDto.serializer(),
        )

    suspend fun reviewImportRow(
        batchId: String,
        rowId: String,
        request: InventoryImportRowReviewRequestDto,
        installationId: String,
    ): InventoryImportRowCommandResponseDto =
        post(
            "/v1/inventory-imports/" + uuid(batchId) +
                "/rows/" + uuid(rowId) + "/review",
            request.operationId,
            json.encodeToString(InventoryImportRowReviewRequestDto.serializer(), request),
            installationId,
            InventoryImportRowCommandResponseDto.serializer(),
        )

    suspend fun currentWarehouseAuthority(
        warehouseId: String,
        installationId: String,
    ): WarehouseAuthorityListDto =
        get(
            "/v1/warehouses/" + uuid(warehouseId) + "/authority",
            installationId,
            WarehouseAuthorityListDto.serializer(),
        )

    suspend fun grantWarehouseAuthority(
        warehouseId: String,
        request: WarehouseAuthorityGrantRequestDto,
        installationId: String,
    ): WarehouseAuthorityCommandResponseDto =
        post(
            "/v1/warehouses/" + uuid(warehouseId) + "/authority",
            request.operationId,
            json.encodeToString(WarehouseAuthorityGrantRequestDto.serializer(), request),
            installationId,
            WarehouseAuthorityCommandResponseDto.serializer(),
        )

    suspend fun endWarehouseAuthority(
        warehouseId: String,
        bindingId: String,
        request: AuthorityEndRequestDto,
        installationId: String,
    ): WarehouseAuthorityCommandResponseDto =
        post(
            "/v1/warehouses/" + uuid(warehouseId) +
                "/authority/" + uuid(bindingId) + "/end",
            request.operationId,
            json.encodeToString(AuthorityEndRequestDto.serializer(), request),
            installationId,
            WarehouseAuthorityCommandResponseDto.serializer(),
        )

    suspend fun currentStorageAuthority(
        storageLocationId: String,
        installationId: String,
    ): StorageAuthorityListDto =
        get(
            "/v1/storage-locations/" + uuid(storageLocationId) + "/authority",
            installationId,
            StorageAuthorityListDto.serializer(),
        )

    suspend fun grantStorageAuthority(
        storageLocationId: String,
        request: StorageAuthorityGrantRequestDto,
        installationId: String,
    ): StorageAuthorityCommandResponseDto =
        post(
            "/v1/storage-locations/" + uuid(storageLocationId) + "/authority",
            request.operationId,
            json.encodeToString(StorageAuthorityGrantRequestDto.serializer(), request),
            installationId,
            StorageAuthorityCommandResponseDto.serializer(),
        )

    suspend fun endStorageAuthority(
        storageLocationId: String,
        bindingId: String,
        request: AuthorityEndRequestDto,
        installationId: String,
    ): StorageAuthorityCommandResponseDto =
        post(
            "/v1/storage-locations/" + uuid(storageLocationId) +
                "/authority/" + uuid(bindingId) + "/end",
            request.operationId,
            json.encodeToString(AuthorityEndRequestDto.serializer(), request),
            installationId,
            StorageAuthorityCommandResponseDto.serializer(),
        )

    private suspend fun <T> get(
        path: String,
        installationId: String,
        responseSerializer: KSerializer<T>,
    ): T = api.request(
        method = HttpMethod.Get,
        path = path,
        options = HiltechRequestOptions(installationId = installationId),
        decode = { json.decodeFromString(responseSerializer, it) },
    )

    private suspend fun <T> post(
        path: String,
        operationId: String,
        body: String,
        installationId: String,
        responseSerializer: KSerializer<T>,
    ): T = api.request(
        method = HttpMethod.Post,
        path = path,
        options = HiltechRequestOptions(
            installationId = installationId,
            idempotencyKey = uuid(operationId),
        ),
        requestBody = body,
        decode = { json.decodeFromString(responseSerializer, it) },
    )

    private fun uuid(id: String): String {
        require(id.length == 36 &&
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$").matches(id)
        ) { "A valid UUID is required." }
        return id
    }
}
