package com.hiltech.android

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import java.time.Instant
import com.hiltech.android.sync.HiltechSyncScheduler
import com.hiltech.shared.core.field.FieldExecutionIntent
import com.hiltech.shared.core.field.FieldQueuedIntent
import java.util.UUID
import android.os.Bundle
import com.hiltech.android.field.PendingEvidenceCapture
import com.hiltech.android.field.PendingEvidenceCaptureState
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hiltech.android.identity.AndroidIdentityRuntime
import com.hiltech.shared.core.AssetLookupState
import com.hiltech.shared.core.FieldEngineeringTestDraft
import com.hiltech.shared.core.HiltechFieldState
import com.hiltech.shared.core.work.FieldEngineeringTestCaptureDto
import com.hiltech.shared.core.work.FieldPersonalIssuedStockLineDto
import com.hiltech.shared.core.HiltechOnboardingState
import com.hiltech.shared.core.HiltechPeopleState
import com.hiltech.shared.core.executive.executiveNativeWorkspace
import com.hiltech.shared.core.payroll.ownPayslipNativeWorkspace
import com.hiltech.shared.core.payroll.payrollAdminReadNativeWorkspace
import com.hiltech.shared.core.commercial.commercialReadNativeWorkspace
import com.hiltech.shared.core.service.serviceDeliveryNativeWorkspace
import com.hiltech.shared.core.service.serviceOperationsReadNativeWorkspace
import com.hiltech.shared.core.finance.financeEvidenceReadNativeWorkspace
import com.hiltech.shared.core.finance.financeBankCsvIntakeNativeWorkspace
import com.hiltech.shared.core.finance.financeCompletionOperatorWorkspace
import com.hiltech.shared.core.finance.financeCashboxOpeningWorkspace
import com.hiltech.shared.core.finance.FinanceBankCsvSelectedFile
import com.hiltech.shared.core.procurement.supplierInvoiceFinanceReadWorkspace
import com.hiltech.shared.core.NativeOperationalWorkspace
import com.hiltech.shared.core.NativeOperationArea
import com.hiltech.shared.core.design.HiltechLanguage
import com.hiltech.shared.core.NativeOperationAreas
import com.hiltech.shared.core.procurement.servicePurchaseAnyCurrentSourceVisible
import com.hiltech.shared.core.HiltechShell
import com.hiltech.shared.core.HiltechShellState
import com.hiltech.shared.core.WarehousePhysicalOperatorSection
import com.hiltech.shared.core.procurement.PurchaseRequirementOperatorSection
import com.hiltech.shared.core.procurement.WarehouseReplenishmentSection
import com.hiltech.shared.core.procurement.OfficeStockNeedSection
import com.hiltech.shared.core.procurement.AssetPurchaseNeedSection
import com.hiltech.shared.core.procurement.PoWarehouseIntakeSection
import com.hiltech.shared.core.procurement.SupplierInvoiceFinanceSection
import com.hiltech.shared.core.identity.IdentityApiException
import com.hiltech.shared.core.identity.ProductOperation
import com.hiltech.shared.core.identity.operationAvailable
import com.hiltech.shared.core.identity.IdentityBootstrapDto
import com.hiltech.shared.core.identity.auth.NativeOidcException
import com.hiltech.shared.core.inbox.InboxApprovalLink
import com.hiltech.shared.core.inbox.InboxWorkspace
import com.hiltech.shared.core.network.HiltechApiException

import com.hiltech.shared.core.people.ChangeWorkforceAssignmentRequestDto
import com.hiltech.shared.core.people.CompleteEmployeeOffboardingRequestDto
import com.hiltech.shared.core.people.EmployeeDetailDto
import com.hiltech.shared.core.people.OffboardingApiClient
import com.hiltech.shared.core.people.OffboardingCaseDto
import com.hiltech.shared.core.people.ResolveOffboardingClearanceRequestDto
import com.hiltech.shared.core.people.RevokeEmployeeOffboardingAccessRequestDto
import com.hiltech.shared.core.people.StartEmployeeOffboardingRequestDto
import com.hiltech.shared.core.people.EmployeeWarehouseResponsibilitiesWorkspace
import com.hiltech.shared.core.projects.projectPlanningNativeWorkspace
import com.hiltech.shared.core.PlanningFormOperation
import com.hiltech.shared.core.people.EmployeeAccountWorkspace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val scope =
        CoroutineScope(
            SupervisorJob() +
                Dispatchers.Main.immediate,
        )

    private val hiltechApplication:
        HiltechApplication
        get() =
            application as HiltechApplication

    private val identityRuntime:
        AndroidIdentityRuntime
        get() =
            hiltechApplication.identityRuntime

    private var pendingEvidenceCapture: PendingEvidenceCapture? = null

    private val chooseEvidenceDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val request = pendingEvidenceCapture
            pendingEvidenceCapture = null
            if (uri != null && request != null) captureEvidenceUri(request, uri)
        }

    private var pendingCommercialLogo: CompletableDeferred<ByteArray?>? = null
    private val chooseCommercialLogo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val pending = pendingCommercialLogo
        pendingCommercialLogo = null
        if (pending != null) {
            if (uri == null) pending.complete(null) else scope.launch(Dispatchers.IO) {
                try {
                    val bytes = contentResolver.openInputStream(uri)?.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            require(output.size() <= 1048576)
                        }
                        output.toByteArray()
                    }
                    pending.complete(bytes)
                } catch (e: Exception) { pending.completeExceptionally(e) }
            }
        }
    }
    private suspend fun selectCommercialLogo(): ByteArray? {
        if (pendingCommercialLogo != null) return null
        val pending = CompletableDeferred<ByteArray?>()
        pendingCommercialLogo = pending
        try {
            chooseCommercialLogo.launch(arrayOf("image/png", "image/jpeg"))
            return pending.await()
        } finally { if (pendingCommercialLogo === pending) pendingCommercialLogo = null }
    }

    // Separate bounded bank CSV picker, never routed through field-work Evidence.
    private var pendingBankCsvPicker: CompletableDeferred<FinanceBankCsvSelectedFile?>? = null
    private val chooseBankCsvFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val awaiting = pendingBankCsvPicker
            pendingBankCsvPicker = null
            if (awaiting != null) {
                if (uri == null) awaiting.complete(null) else scope.launch(Dispatchers.IO) {
                    try {
                        var fileName: String? = null
                        contentResolver.query(
                            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (column >= 0) fileName = cursor.getString(column)
                            }
                        }
                        val name = requireNotNull(fileName) { "Original bank CSV filename missing." }
                        require(name.endsWith(".csv", ignoreCase = true))
                        val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                            val out = ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val read = stream.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                require(out.size() <= 2 * 1024 * 1024) {
                                    "Bank CSV cannot exceed 2 MiB."
                                }
                            }
                            out.toByteArray()
                        } ?: throw IllegalArgumentException("Bank CSV URI is unavailable.")
                        require(bytes.isNotEmpty())
                        val sha = java.security.MessageDigest.getInstance("SHA-256")
                            .digest(bytes).joinToString("") { byte ->
                                "%02x".format(byte.toInt() and 0xff)
                            }
                        awaiting.complete(FinanceBankCsvSelectedFile(
                            bytes = bytes,
                            sha256 = sha,
                            originalFileName = name,
                            capturedAt = Instant.now().toString(),
                        ))
                    } catch (failure: Exception) {
                        awaiting.completeExceptionally(failure)
                    }
                }
            }
        }

    private suspend fun pickBankCsvFile(): FinanceBankCsvSelectedFile? {
        check(pendingBankCsvPicker == null) { "Bank file picker already open." }
        val awaiting = CompletableDeferred<FinanceBankCsvSelectedFile?>()
        pendingBankCsvPicker = awaiting
        try {
            chooseBankCsvFile.launch(arrayOf("text/*", "application/octet-stream"))
            return awaiting.await()
        } finally {
            if (pendingBankCsvPicker === awaiting) pendingBankCsvPicker = null
        }
    }

    private val takeEvidencePhoto =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
            val request = pendingEvidenceCapture
            pendingEvidenceCapture = null
            val photo = request?.cameraFile
            if (success && request != null && photo != null) {
                captureEvidenceCamera(request, photo)
            } else {
                photo?.delete()
            }
        }

    private var assetLookupSequence = 0
    private var personalIssuedStockSequence = 0
    private var assignedAssetLookupSequence = 0
    private var engineeringTestSequence = 0
    private var peopleRequestSequence = 0

    private var shellState:
        HiltechShellState by mutableStateOf(
            HiltechShellState.Working(
                "Checking your HILTECH session…",
            ),
        )

    private fun operationAvailable(operation: ProductOperation): Boolean =
        (shellState as? HiltechShellState.SignedIn)?.identity.operationAvailable(operation)

    private fun serviceOperationsAvailable(): Boolean = listOf(
        ProductOperation.SERVICE_SUPPORT, ProductOperation.SERVICE_MAINTENANCE,
        ProductOperation.SERVICE_WARRANTY,
    ).any(::operationAvailable)

    private fun financeOperationsAvailable(): Boolean = listOf(
        ProductOperation.FINANCE_PAYABLE_CANDIDATES, ProductOperation.FINANCE_AP_POSTING,
        ProductOperation.FINANCE_RECEIVABLES_INVOICE_ISSUANCE,
        ProductOperation.FINANCE_RECEIVABLES_AR_POSTING, ProductOperation.FINANCE_EMPLOYEE_FUNDING,
        ProductOperation.FINANCE_EMPLOYEE_SETTLEMENT, ProductOperation.FINANCE_EXPENSE_REIMBURSEMENT,
        ProductOperation.FINANCE_CASHBOX, ProductOperation.FINANCE_CASH_ALLOCATION,
        ProductOperation.FINANCE_CASH_ALLOCATION_VOID, ProductOperation.FINANCE_GL_PERIOD_CLOSE,
    ).any(::operationAvailable)

    private val assignedAssetLookupEnabled
        get() = operationAvailable(ProductOperation.FIELD_ASSIGNED_ASSET_LOOKUP)
    private val engineeringTestsEnabled
        get() = operationAvailable(ProductOperation.FIELD_ENGINEERING_TESTS)
    private val personalIssuedStockEnabled
        get() = operationAvailable(ProductOperation.FIELD_PERSONAL_ISSUED_STOCK)
    private val materialUsageReportingEnabled
        get() = operationAvailable(ProductOperation.FIELD_MATERIAL_USAGE_REPORT)

    override fun onCreate(
        savedInstanceState: Bundle?,
    ) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Android may destroy this Activity while the system picker or camera
        // is open. Recover its scoped request before ActivityResult delivery.
        pendingEvidenceCapture = PendingEvidenceCaptureState.restore(
            savedInstanceState,
            File(filesDir, "field-camera"),
        )

        setHiltechAndroidContent {
            var fieldFocused by remember { mutableStateOf(false) }
            var fieldBackRequest by remember { mutableStateOf(0) }
            var workspaceBackAvailable by remember { mutableStateOf(false) }
            var workspaceBackRequest by remember { mutableStateOf(0) }
            BackHandler(enabled = fieldFocused || workspaceBackAvailable) {
                if (fieldFocused) fieldBackRequest += 1 else workspaceBackRequest += 1
            }
            val languagePreferences = remember { getSharedPreferences("hiltech_ui", MODE_PRIVATE) }
            var appLanguage by remember { mutableStateOf(HiltechLanguage.fromCode(languagePreferences.getString("appLanguage", null))) }
            val employeeIdentity = (shellState as? HiltechShellState.SignedIn)?.identity
            val employeeOrg = employeeIdentity?.organizations?.firstOrNull { it.primary }
                ?: employeeIdentity?.organizations?.firstOrNull()
            val employeeSessionScope = "${employeeIdentity?.identityId}:${employeeIdentity?.identityVersion}:" +
                "${employeeOrg?.organizationId}:${employeeOrg?.membershipVersion}:$planningSessionEpoch"
            var companySettingsFocusRequest by remember(employeeSessionScope) { mutableStateOf(0) }
            val employeeDrafts = androidx.compose.runtime.key(employeeSessionScope) {
                androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            }
            val workspaceApi = remember(employeeSessionScope) {
                hiltechApplication.productApiForSession { activePlanningSessionScope() == employeeSessionScope }
            }
            val settlementLedger = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinanceSettlementLedgerApiClient(workspaceApi)
            }
            val accountingDesk = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinanceAccountingDeskApiClient(workspaceApi)
            }
            val projectFinance = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinanceProjectSourceApiClient(workspaceApi)
            }
            val servicePayableSession = remember(workspaceApi) {
                com.hiltech.shared.core.finance.ServicePayableCommandSession()
            }
            val sessionFinanceEvidence = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinanceEvidenceReadApis(workspaceApi)
            }
            val projectCostDistributionSession = remember(projectFinance) {
                com.hiltech.shared.core.finance.ProjectCostDistributionSession()
            }
            val periodCloseReviews = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinanceGlPeriodCloseApiClient(workspaceApi)
            }
            val sessionWorkforce = remember(workspaceApi) {
                com.hiltech.shared.core.people.WorkforceAssignmentApiClient(workspaceApi)
            }
            val sessionOnboarding = remember(workspaceApi) {
                com.hiltech.shared.core.people.OnboardingApiClient(workspaceApi)
            }
            val sessionInbox = remember(workspaceApi) {
                com.hiltech.shared.core.inbox.InboxApiClient(workspaceApi)
            }
            val sessionApprovals = remember(workspaceApi) {
                com.hiltech.shared.core.approval.ApprovalApiClient(workspaceApi)
            }
            val executiveProjectHealth = remember(workspaceApi) {
                com.hiltech.shared.core.work.ReviewProgressHealthApiClient(workspaceApi)
            }
            val purchaseReviews = remember(workspaceApi) {
                com.hiltech.shared.core.procurement.PurchaseOrderReviewApiClient(workspaceApi)
            }
            val serviceProjects = remember(workspaceApi) {
                com.hiltech.shared.core.projects.ProjectsApiClient(workspaceApi)
            }
            val supportDesk = remember(workspaceApi) {
                supportNoteContinuity.client(workspaceApi, employeeIdentity?.identityId, employeeOrg?.organizationId)
            }
            val supportWarranty = remember(workspaceApi) { com.hiltech.shared.core.service.WarrantyCoverageReadinessApiClient(workspaceApi) }
            val supportTime = remember(workspaceApi) { com.hiltech.shared.core.service.SupportTimeApiClient(workspaceApi) }
            val supportAgenda = remember(workspaceApi) { com.hiltech.shared.core.service.MaintenanceAgendaApiClient(workspaceApi) }
            val maintenanceSource = remember(workspaceApi) { com.hiltech.shared.core.service.MaintenanceApiClient(workspaceApi) }
            val serviceDelivery = remember(workspaceApi) {
                com.hiltech.shared.core.service.ServiceDeliveryApiClient(workspaceApi)
            }
            val serviceHandover = remember(workspaceApi) {
                com.hiltech.shared.core.service.HandoverApiClient(workspaceApi)
            }
            val serviceReviews = remember(workspaceApi) {
                com.hiltech.shared.core.service.HandoverReviewApiClient(workspaceApi)
            }
            val financingReviews = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinanceFinancingReviewApiClient(workspaceApi)
            }
            val serviceEvidence = remember(workspaceApi) {
                hiltechApplication.evidenceApiForSession(workspaceApi)
            }
            val sessionCash = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinancePhysicalCashApiClient(workspaceApi)
            }
            val stockPurchasing = remember(workspaceApi, serviceEvidence) {
                com.hiltech.shared.core.procurement.StockPurchasingNativeClients(workspaceApi, serviceEvidence)
            }
            val companyResponsibilities = remember(workspaceApi) {
                com.hiltech.shared.core.people.CompanyResponsibilitiesApiClient(workspaceApi)
            }
            val companyAdministration = remember(workspaceApi) {
                com.hiltech.shared.core.administration.CompanyAdministrationApiClient(workspaceApi)
            }
            val supplierRegistry = remember(workspaceApi) {
                com.hiltech.shared.core.procurement.SupplierMasterDataApiClient(workspaceApi)
            }
            val payrollAdministration = remember(workspaceApi) {
                com.hiltech.shared.core.payroll.Payroll9aApiClient(workspaceApi)
            }
            val payrollDisbursements = remember(workspaceApi) {
                com.hiltech.shared.core.finance.FinancePayrollDisbursementApiClient(workspaceApi)
            }
            val payrollRuns = remember(workspaceApi) {
                com.hiltech.shared.core.payroll.Payroll9b9cApiClient(workspaceApi)
            }
            val serviceDocuments = androidx.compose.runtime.key(employeeSessionScope) {
                rememberAndroidSourceDocuments(appLanguage) { activePlanningSessionScope() == employeeSessionScope }
            }
            val inboxContent: @androidx.compose.runtime.Composable (InboxApprovalLink?, () -> Unit) -> Unit = { link, back ->
                InboxWorkspace(
                    sessionScope = employeeSessionScope,
                    inbox = sessionInbox,
                    approvals = sessionApprovals,
                    purchaseReviews = purchaseReviews,
                    financingReviews = financingReviews,
                    stockConsumptionReviews = accountingDesk,
                    periodCloseReviews = periodCloseReviews,
                    exportFinancingDocument = { name, type, bytes, digest -> serviceDocuments.exportDocument(name,type,bytes,digest) },
                    onReauthenticate = ::startReauthentication,
                    installationId = hiltechApplication.installationId,
                    newOperationId = { UUID.randomUUID().toString() },
                    approvalLink = link,
                    onExitApproval = back,
                )
            }
            HiltechShell(
                state = shellState,
                operationalFocusRequest = com.hiltech.shared.core.NativeWorkspaceOpenRequest("company-administration", companySettingsFocusRequest),
                language = appLanguage,
                onLanguageChange = { choice ->
                    appLanguage = choice
                    languagePreferences.edit().putString("appLanguage", choice.code).apply()
                },
                inboxWorkspace = {
                    if (shellState is HiltechShellState.SignedIn) inboxContent(null) {}
                },
                compactNavigation = true,
                warehouseOperatorAvailable = true,
                desktopPurchasingAvailable = listOf(
                    ProductOperation.PROCUREMENT_REQUIREMENTS, ProductOperation.PROCUREMENT_SOURCING,
                    ProductOperation.PROCUREMENT_PO_ISSUE, ProductOperation.PROCUREMENT_SUPPLIER_INVOICES,
                ).any(::operationAvailable),
                compactBackRequest = workspaceBackRequest,
                onCompactNavigationChanged = { canGoBack, inWork ->
                    workspaceBackAvailable = canGoBack
                    if (!inWork) fieldFocused = false
                },
                operationalWorkspaces = (shellState as? HiltechShellState.SignedIn)?.let { signed ->
                    val org = signed.identity.organizations.firstOrNull { it.primary }
                        ?: signed.identity.organizations.firstOrNull()
                    if (org == null) emptyList() else buildList {
                        add(projectPlanningNativeWorkspace(
                            projects = hiltechApplication.readProjectsApi,
                            planning = hiltechApplication.planningApi,
                            sessionScope = employeeSessionScope,
                            organizationId = org.organizationId,
                            installationId = hiltechApplication.installationId,
                            newOperation = { PlanningFormOperation(UUID.randomUUID().toString(), java.time.Instant.now().toString()) },
                            submit = { request, routeCurrent ->
                                hiltechApplication.submitPlanningForm(request) {
                                    routeCurrent() && activePlanningSessionScope() == employeeSessionScope
                                }
                            },
                            employeeChoices = signed.people?.directory?.items.orEmpty()
                                .filter { it.employeeState == "ACTIVE" }
                                .map { com.hiltech.shared.core.design.HiltechRecordChoice(it.employeeId, it.displayName, it.employeeCode) },
                            teamChoices = signed.identity.teams.filter { it.organizationId == org.organizationId }
                                .map { com.hiltech.shared.core.design.HiltechRecordChoice(it.teamId, it.name, it.code) },
                        ))
                        if (operationAvailable(ProductOperation.EXECUTIVE_HOME)) {
                            add(executiveNativeWorkspace(
                                client = hiltechApplication.executiveApi,
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                authorityRevisionKey =
                                    signed.identity.identityVersion.toString() + ":" +
                                        org.membershipVersion.toString(),
                                warehouse = hiltechApplication.warehouseApi,
                                approvalDetail = { link, back -> inboxContent(link, back) },
                                projectDetails = hiltechApplication.readProjectsApi,
                                projectHealth = executiveProjectHealth,
                                projectFinance = projectFinance.takeIf { operationAvailable(ProductOperation.FINANCE_PROJECT_SOURCES) },
                                onReauthenticate = ::startReauthentication,
                            ))
                        }
                        if (operationAvailable(ProductOperation.PAYROLL_PAYSLIPS)) {
                            add(ownPayslipNativeWorkspace(
                                client = hiltechApplication.payrollOwnApi,
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                            ))
                        }
                        if (operationAvailable(ProductOperation.PAYROLL_PERIODS)) {
                            val payrollWorkspace = remember(employeeSessionScope, org.organizationId, payrollAdministration, payrollRuns) {
                                payrollAdminReadNativeWorkspace(
                                client = payrollAdministration,
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                newOperationId = { UUID.randomUUID().toString() },
                                runClient = payrollRuns,
                                onReauthenticate = ::startReauthentication,
                                )
                            }
                            add(payrollWorkspace.copy(content = { exit ->
                                employeeDrafts.SaveableStateProvider("payroll:$employeeSessionScope") {
                                    payrollWorkspace.content(exit)
                                }
                            }))
                        }
                        add(NativeOperationalWorkspace(
                            id = "company-administration",
                            label = "إدارة الشركة",
                            canReadSource = {
                                companyAdministration.capabilities(org.organizationId, hiltechApplication.installationId).available
                            },
                            hostOwnsScroll = true,
                            content = { _ ->
                                employeeDrafts.SaveableStateProvider("administration:$employeeSessionScope") {
                                    com.hiltech.shared.core.administration.CompanyAdministrationWorkspace(
                                        organizationId = org.organizationId,
                                        sessionScope = employeeSessionScope,
                                        client = companyAdministration,
                                        installationId = hiltechApplication.installationId,
                                        newOperationId = { UUID.randomUUID().toString() },
                                        onReauthenticate = ::startReauthentication,
                                        onOpenPeople = {
                                            if (activePlanningSessionScope() == employeeSessionScope) {
                                                refreshPeople()
                                                companyPeopleFocusRequest += 1
                                            }
                                        },
                                    )
                                }
                            },
                        ))
                        add(NativeOperationalWorkspace(
                            id = "finance-payroll-disbursement",
                            label = "صرف الرواتب",
                            canReadSource = {
                                val access = payrollDisbursements.capabilities(org.organizationId, hiltechApplication.installationId)
                                access.canPrepare || access.canReview
                            },
                            hostOwnsScroll = true,
                            content = { _ ->
                                employeeDrafts.SaveableStateProvider("payroll-disbursements:$employeeSessionScope") {
                                    com.hiltech.shared.core.finance.FinancePayrollDisbursementWorkspace(
                                        organizationId = org.organizationId,
                                        sessionScope = employeeSessionScope,
                                        client = payrollDisbursements,
                                        installationId = hiltechApplication.installationId,
                                        newOperationId = { UUID.randomUUID().toString() },
                                        onReauthenticate = ::startReauthentication,
                                    )
                                }
                            },
                        ))
                        if (operationAvailable(ProductOperation.PROCUREMENT_SUPPLIER_MASTER_DATA)) {
                            add(NativeOperationalWorkspace(
                                id = "supplier-registry",
                                label = "سجل الموردين",
                                canReadSource = {
                                    supplierRegistry.capabilities(org.organizationId, hiltechApplication.installationId).canMaintain
                                },
                                hostOwnsScroll = true,
                                content = { _ ->
                                    employeeDrafts.SaveableStateProvider("suppliers:$employeeSessionScope") {
                                        com.hiltech.shared.core.procurement.SupplierRegistryWorkspace(
                                            organizationId = org.organizationId,
                                            sessionScope = employeeSessionScope,
                                            client = supplierRegistry,
                                            installationId = hiltechApplication.installationId,
                                            newOperationId = { UUID.randomUUID().toString() },
                                            onReauthenticate = ::startReauthentication,
                                        )
                                    }
                                },
                            ))
                        }
                        if (operationAvailable(ProductOperation.PROCUREMENT_SOURCING)) {
                            add(com.hiltech.shared.core.procurement.supplierTechnicalReviewNativeWorkspace(
                                client = stockPurchasing.technical,
                                evidence = serviceEvidence,
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                newOperationId = { UUID.randomUUID().toString() },
                                pickDocument = { serviceDocuments.pickDocument() },
                                onReauthenticate = ::startReauthentication,
                            ))
                        }
                        if (operationAvailable(ProductOperation.COMMERCIAL)) {
                            add(commercialReadNativeWorkspace(
                                client = hiltechApplication.commercialApi,
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                newOperationId = { java.util.UUID.randomUUID().toString() },
                                projectFinance = projectFinance.takeIf { operationAvailable(ProductOperation.FINANCE_PROJECT_SOURCES) },
                                onReauthenticate = ::startReauthentication,
                                pickLogo = { selectCommercialLogo() },
                                exportPdf = { filename, bytes ->
                                    val safe = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
                                    val folder = File(cacheDir, "commercial-exports").apply { mkdirs() }
                                    val file = File(folder, safe)
                                    file.writeBytes(bytes)
                                    val uri = FileProvider.getUriForFile(this@MainActivity, packageName + ".field-evidence", file)
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "application/pdf"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    startActivity(Intent.createChooser(share, null))
                                    true
                                },
                            ))
                        }
                        if (operationAvailable(ProductOperation.SERVICE_HANDOVER)) {
                            add(serviceDeliveryNativeWorkspace(
                                projects = serviceProjects,
                                delivery = serviceDelivery,
                                handover = serviceHandover,
                                reviews = serviceReviews,
                                evidence = serviceEvidence,
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                newOperationId = { java.util.UUID.randomUUID().toString() },
                                pickDocument = { serviceDocuments.pickDocument() },
                                exportDocument = { name, type, bytes, digest -> serviceDocuments.exportDocument(name, type, bytes, digest) },
                                onReauthenticate = ::startReauthentication,
                            ))
                        }
                        if (serviceOperationsAvailable()) {
                            add(serviceOperationsReadNativeWorkspace(
                                projects = serviceProjects,
                                ticketsApi = supportDesk,
                                warrantyApi = supportWarranty,
                                timeApi = supportTime,
                                agendaApi = supportAgenda,
                                maintenanceApi = maintenanceSource,
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                newOperationId = { java.util.UUID.randomUUID().toString() },
                                onReauthenticate = ::startReauthentication,
                            ))
                        }
                        if (operationAvailable(ProductOperation.FINANCE_CASHBOX)) {
                            add(financeCashboxOpeningWorkspace(
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                api = sessionCash,
                                onOpenCompanySettings = { companySettingsFocusRequest += 1 },
                                newOperationId = { UUID.randomUUID().toString() },
                            ))
                        }
                        if (financeOperationsAvailable()) {
                            add(financeCompletionOperatorWorkspace(
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                apis = hiltechApplication.financeEvidenceReadApis,
                                newOperationId = { UUID.randomUUID().toString() },
                                settlementLedger = settlementLedger,
                                onReauthenticate = ::startReauthentication,
                            ))
                        }
                        if (operationAvailable(ProductOperation.FINANCE_BANK_STATEMENT_INTAKE)) {
                            add(financeBankCsvIntakeNativeWorkspace(
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                api = hiltechApplication.financeBankIntakeApi,
                                uploader = hiltechApplication.financeBankCsvUploader,
                                pickCsvFile = { pickBankCsvFile() },
                                newOperationId = { UUID.randomUUID().toString() },
                                deriveProposalId = { operation ->
                                    UUID.nameUUIDFromBytes(
                                        "hiltech:bank-statement-intake:$operation"
                                            .toByteArray(Charsets.UTF_8),
                                    ).toString()
                                },
                            ))
                        }
                        if (operationAvailable(ProductOperation.FINANCE_AP_AR_BALANCES)) {
                            add(com.hiltech.shared.core.finance.financeAccountingDeskWorkspace(
                                client = accountingDesk, identityId = signed.identity.identityId,
                                organizationId = org.organizationId, installationId = hiltechApplication.installationId,
                                ledgerEnabled = operationAvailable(ProductOperation.FINANCE_AP_REPORTING),
                                stockFlowOperator = operationAvailable(ProductOperation.FINANCE_AP_POSTING),
                                newOperationId = { UUID.randomUUID().toString() },
                                onReauthenticate = ::startReauthentication,
                                valuationEvidence = serviceEvidence,
                                pickValuationDocument = { serviceDocuments.pickDocument() },
                                supplierClaims = hiltechApplication.financeEvidenceReadApis.paymentReadiness,
                            ))
                        }
                        if (operationAvailable(ProductOperation.FINANCE_PROJECT_SOURCES)) {
                            add(com.hiltech.shared.core.finance.financeProjectSourcesWorkspace(
                                client = projectFinance,
                                org = org.organizationId,
                                installation = hiltechApplication.installationId,
                                onReauthenticate = ::startReauthentication,
                                newAllocationOperation = { java.util.UUID.randomUUID().toString() },
                                costDistributionSession = projectCostDistributionSession,
                            ))
                        }
                        if (financeOperationsAvailable()) {
                            add(financeEvidenceReadNativeWorkspace(
                                identityId = signed.identity.identityId,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                apis = sessionFinanceEvidence,
                                reviewPreparationEnabled = financeOperationsAvailable(),
                                newOperationId = { UUID.randomUUID().toString() },
                                financingEvidence = serviceEvidence,
                                servicePayableSession = servicePayableSession,
                                pickFinancingDocument = { serviceDocuments.pickDocument() },
                            ))
                        }
                        if (operationAvailable(ProductOperation.PROCUREMENT_SUPPLIER_INVOICES)) {
                            add(supplierInvoiceFinanceReadWorkspace(
                                client = hiltechApplication.supplierInvoiceFinanceApi,
                                organizationId = org.organizationId,
                                installationId = hiltechApplication.installationId,
                                newOperationId = { UUID.randomUUID().toString() },
                            ))
                        }
                        if (operationAvailable(ProductOperation.PROCUREMENT_SERVICE_NEEDS)) {
                            add(NativeOperationalWorkspace(
                                id = "service-purchasing",
                                label = "مشتريات الخدمات",
                                canReadSource = {
                                    servicePurchaseAnyCurrentSourceVisible(
                                        needs = hiltechApplication.servicePurchaseNeedApi,
                                        sourcing = hiltechApplication.serviceSupplierSourcingApi,
                                        orders = hiltechApplication.serviceOrderAndInvoiceApi,
                                        organizationId = org.organizationId,
                                        installationId = hiltechApplication.installationId,
                                    )
                                },
                                hostOwnsScroll = true,
                                content = { _ ->
                                    key(signed.identity.identityId, org.organizationId, "service-purchases") {
                                        AndroidServicePurchaseSections(
                                            application = hiltechApplication,
                                            organizationId = org.organizationId,
                                        )
                                    }
                                },
                            ))
                        }
                    }
                } ?: emptyList(),
                onSignIn = ::startSignIn,
                onSignOut = ::signOut,
                onRetry = ::restoreOrSignIn,
                onRefreshSecurity = ::refreshSecurity,
                onReauthenticate = ::startReauthentication,
                onRevokeSession = ::revokeSession,
                onRevokeDevice = ::revokeDevice,
                onRefreshPeople = ::refreshPeople,
                peopleFocusRequest = companyPeopleFocusRequest,
                onSelectEmployee = ::selectEmployee,
                onCreateEmployee = ::createEmployee,
                onChangeWorkforceAssignment = ::changeWorkforceAssignment,
                onStartOffboarding = ::startOffboarding,
                onRevokeOffboardingAccess = ::revokeOffboardingAccess,
                onResolveOffboardingClearance = ::resolveOffboardingClearance,
                onCompleteOffboarding = ::completeOffboarding,
                employeeInitialAssignmentWorkspace = { employee ->
                    employeeDrafts.SaveableStateProvider("initial-assignment:$employeeSessionScope:${employee.employeeId}") {
                        com.hiltech.shared.core.people.EmployeeInitialAssignmentWorkspace(
                            employee = employee, sessionScope = employeeSessionScope,
                            client = sessionWorkforce, installationId = hiltechApplication.installationId,
                            newOperationId = { java.util.UUID.randomUUID().toString() },
                            nowUtc = { java.time.Instant.now().toString() },
                            onAssignmentReady = { selectEmployee(employee.employeeId) },
                            onReauthenticate = ::startReauthentication,
                        )
                    }
                },
                employeeAccountWorkspace = { employee ->
                    (shellState as? HiltechShellState.SignedIn)?.let { signed ->
                        employeeDrafts.SaveableStateProvider("$employeeSessionScope:${employee.employeeId}") {
                        EmployeeAccountWorkspace(
                            employee = employee,
                            sessionScope = employeeSessionScope,
                            client = sessionOnboarding,
                            installationId = hiltechApplication.installationId,
                            newOperationId = { UUID.randomUUID().toString() },
                            onReauthenticate = ::startReauthentication,
                            onAccountReady = { selectEmployee(employee.employeeId) },
                            onCredentialVisibilityChanged = { visible ->
                                val secure = WindowManager.LayoutParams.FLAG_SECURE
                                if (visible) window.addFlags(secure) else window.clearFlags(secure)
                            },
                        )
                        com.hiltech.shared.core.people.EmployeeCompanyResponsibilitiesWorkspace(
                            employee = employee,
                            sessionScope = employeeSessionScope,
                            client = companyResponsibilities,
                            installationId = hiltechApplication.installationId,
                            newOperationId = { UUID.randomUUID().toString() },
                            onReauthenticate = ::startReauthentication,
                        )
                        EmployeeWarehouseResponsibilitiesWorkspace(
                            employee = employee,
                            sessionScope = employeeSessionScope,
                            client = hiltechApplication.warehouseApi,
                            installationId = hiltechApplication.installationId,
                            newOperationId = { UUID.randomUUID().toString() },
                            nowUtc = { java.time.Instant.now().toString() },
                        )
                        }
                    }
                },
                employeeOnboardingWorkspace = { employee ->
                    val expectedScope = employeeSessionScope
                    val expectedEmployeeId = employee.employeeId
                    val sessionCurrent = {
                        activePlanningSessionScope() == expectedScope &&
                            (shellState as? HiltechShellState.SignedIn)?.people?.selectedEmployee?.employeeId == expectedEmployeeId
                    }
                    employeeDrafts.SaveableStateProvider("onboarding:$expectedScope:$expectedEmployeeId") {
                        com.hiltech.shared.core.people.EmployeeOnboardingWorkspace(
                            employee = employee,
                            sessionScope = expectedScope,
                            client = sessionOnboarding,
                            installationId = hiltechApplication.installationId,
                            newOperationId = { UUID.randomUUID().toString() },
                            isSessionCurrent = sessionCurrent,
                            submitCommand = { intent, unknown, sending ->
                                hiltechApplication.submitEmployeeOnboarding(intent, unknown, sessionCurrent, sending)
                            },
                            onEmployeeChanged = {
                                if (sessionCurrent()) selectEmployee(expectedEmployeeId)
                            },
                        )
                    }
                },
                onRefreshOnboarding =
                    ::refreshOnboarding,
                onLookupAssetTag = ::lookupAssetTag,
                onRefreshFieldWork =
                    ::refreshFieldWork,
                onSelectFieldWork =
                    ::selectFieldWork,
                onFieldFocusChanged = { focused -> fieldFocused = focused },
                fieldBackRequest = fieldBackRequest,
                onRefreshPersonalIssuedStock =
                    ::refreshPersonalIssuedStockSelected,
                showPersonalIssuedStock = personalIssuedStockEnabled,
                onQueueMaterialUsage = ::queueMaterialUsage,
                showMaterialUsageReporting = materialUsageReportingEnabled,
                onLookupAssignedAssetTag = ::lookupAssignedAssetTag,
                showAssignedAssetLookup = assignedAssetLookupEnabled,
                onSubmitEngineeringTest = ::submitEngineeringTest,
                showEngineeringTests = engineeringTestsEnabled,
                captureFieldIntent = true,
                onQueueFieldIntent = ::queueFieldExecution,
                onQueueCompletion = ::queueFieldCompletion,
                captureEvidence = true,
                onSelectEvidenceFile = ::selectEvidenceFile,
                onTakeEvidencePhoto = ::startEvidencePhoto,
                warehouseOperator = {
                    val signed = shellState as? HiltechShellState.SignedIn
                    val identity = signed?.identity
                    val organization = identity?.organizations?.firstOrNull { it.primary }
                        ?: identity?.organizations?.firstOrNull()
                    if (identity != null && organization != null) {
                        key(identity.identityId, organization.organizationId) {
                            NativeOperationAreas(
                                title = "العمليات اليومية",
                                description = "اختر نوع الحركة أو الطلب الذي تريد تنفيذه.",
                                areas = buildList<NativeOperationArea> {
                                    add(NativeOperationArea("movements", "حركة المخزن", "التسليم والمرتجع والاستهلاك الفعلي.") {
                                        WarehousePhysicalOperatorSection(
                                            api = hiltechApplication.warehouseApi,
                                            organizationId = organization.organizationId,
                                            installationId = hiltechApplication.installationId,
                                            operatorScopeKey = identity.identityId,
                                            operationId = { fields ->
                                                val payload = (listOf(identity.identityId, hiltechApplication.installationId) + fields)
                                                    .joinToString("") { value -> value?.toString()?.let { "${it.length}:$it" } ?: "-1:" }
                                                java.util.UUID.nameUUIDFromBytes(payload.toByteArray(Charsets.UTF_8)).toString()
                                            },
                                        )
                                    })
                                    if (operationAvailable(ProductOperation.PROCUREMENT_ASSET_PARTS)) {
                                        add(NativeOperationArea("parts", "قطع غيار المعدات", "طلب احتياجات الصيانة والأصول.") {
                                            key(identity.identityId, organization.organizationId, "asset-parts-needs") {
                                                AssetPurchaseNeedSection(
                                                    api = hiltechApplication.assetPurchaseNeedApi,
                                                    warehouseApi = hiltechApplication.warehouseApi,
                                                    organizationId = organization.organizationId,
                                                    installationId = hiltechApplication.installationId,
                                                    newOperationId = { UUID.randomUUID().toString() },
                                                )
                                            }
                                        })
                                    }
                                    if (operationAvailable(ProductOperation.PROCUREMENT_OFFICE_STOCK)) {
                                        add(NativeOperationArea("office", "احتياجات المكتب", "طلب المستلزمات الداخلية.") {
                                            key(identity.identityId, organization.organizationId, "office-needs") {
                                                OfficeStockNeedSection(
                                                    api = hiltechApplication.officeStockNeedApi,
                                                    organizationId = organization.organizationId,
                                                    installationId = hiltechApplication.installationId,
                                                    newOperationId = { UUID.randomUUID().toString() },
                                                )
                                            }
                                        })
                                    }
                                    if (operationAvailable(ProductOperation.PROCUREMENT_WAREHOUSE_REPLENISHMENT)) {
                                        add(NativeOperationArea("replenishment", "إعادة التوريد", "طلبات تغطية احتياجات المخزون.") {
                                            key(identity.identityId, organization.organizationId, "warehouse-needs") {
                                                WarehouseReplenishmentSection(
                                                    api = hiltechApplication.warehouseReplenishmentApi,
                                                    warehouseApi = hiltechApplication.warehouseApi,
                                                    organizationId = organization.organizationId,
                                                    installationId = hiltechApplication.installationId,
                                                    newOperationId = { UUID.randomUUID().toString() },
                                                )
                                            }
                                        })
                                    }
                                    if (operationAvailable(ProductOperation.PROCUREMENT_PO_RECEIVING)) {
                                        add(NativeOperationArea("receiving", "استلام التوريدات", "مطابقة أمر الشراء ومستندات التسليم.") {
                                            AndroidPoWarehouseIntakeSection(
                                                api = hiltechApplication.poWarehouseIntakeApi,
                                                warehouseApi = hiltechApplication.warehouseApi,
                                                deliveryNoteUploader = hiltechApplication.poDeliveryNoteUploader,
                                                organizationId = organization.organizationId,
                                                installationId = hiltechApplication.installationId,
                                            )
                                        })
                                    }
                                },
                            )
                        }
                    }
                },
                procurementOperator = {
                    NativeOperationAreas(
                        title = "المشتريات",
                        description = "اختر العملية المطلوبة وتابعها في مساحتها المستقلة.",
                        areas = buildList<NativeOperationArea> {

                            if (operationAvailable(ProductOperation.PROCUREMENT_REQUIREMENTS)) {
                                add(NativeOperationArea("requirements", "احتياجات المشاريع", "طلبات الخامات المرتبطة بالأعمال والمشاريع") {
                                    val signed = shellState as? HiltechShellState.SignedIn
                                    val identity = signed?.identity
                                    val selectedWork = signed?.field?.selectedWorkOrderId
                                    if (identity != null && !selectedWork.isNullOrBlank()) {
                                        key(identity.identityId, selectedWork) {
                                            PurchaseRequirementOperatorSection(
                                                api = hiltechApplication.procurementApi,
                                                warehouseApi = hiltechApplication.warehouseApi,
                                                workApi = hiltechApplication.procurementWorkApi,
                                                installationId = hiltechApplication.installationId,
                                                selectedWorkOrderId = selectedWork,
                                                newOperationId = { UUID.randomUUID().toString() },
                                            )
                                        }
                                    }
                                })
                            }
                            if (operationAvailable(ProductOperation.PROCUREMENT_SOURCING)) {
                                add(NativeOperationArea("sourcing", "الموردون وعروض الأسعار", "مقارنة عروض الموردين وإعداد طلب الشراء") {
                                    employeeOrg?.let { organization ->
                                        key(employeeSessionScope, "stock-sourcing") {
                                            com.hiltech.shared.core.procurement.SupplierSourcingBuyerSection(
                                                api = stockPurchasing.sourcing,
                                                organizationId = organization.organizationId,
                                                installationId = hiltechApplication.installationId,
                                                newOperationId = { UUID.randomUUID().toString() },
                                                purchaseCandidateApi = stockPurchasing.candidates.takeIf {
                                                    operationAvailable(ProductOperation.PROCUREMENT_PO_CANDIDATES)
                                                },
                                                purchaseApprovalRequestEnabled = operationAvailable(ProductOperation.PROCUREMENT_APPROVAL_REQUEST),
                                                technicalPacketEditor = { quoteId, close, changed ->
                                                    com.hiltech.shared.core.procurement.SupplierTechnicalPacketEditor(
                                                        client = stockPurchasing.technical,
                                                        evidence = serviceEvidence,
                                                        quoteId = quoteId,
                                                        identityId = requireNotNull(employeeIdentity).identityId,
                                                        organizationId = organization.organizationId,
                                                        installationId = hiltechApplication.installationId,
                                                        newOperationId = { UUID.randomUUID().toString() },
                                                        pickDocument = { serviceDocuments.pickDocument() },
                                                        onReauthenticate = ::startReauthentication,
                                                        onClose = close,
                                                        onChanged = changed,
                                                    )
                                                },
                                                quoteDocumentUploader = stockPurchasing.quoteDocuments,
                                                pickQuoteFile = {
                                                    serviceDocuments.pickDocument()?.let { file ->
                                                        com.hiltech.shared.core.procurement.SupplierQuotePickedFile(
                                                            fileName = file.originalFileName, contentType = file.contentType,
                                                            sha256 = file.sha256, bytes = file.bytes, capturedAt = file.capturedAt,
                                                        )
                                                    }
                                                },
                                            )
                                        }
                                    }
                                })
                            }
                            if (operationAvailable(ProductOperation.PROCUREMENT_PO_ISSUE)) {
                                add(NativeOperationArea("orders", "أوامر الشراء", "إصدار الطلب المعتمد ومتابعة التسليم والتصحيح") {
                                    employeeOrg?.let { organization ->
                                        key(employeeSessionScope, "po-issuer") {
                                            com.hiltech.shared.core.procurement.PurchaseOrderIssuerSection(
                                                onOpenCompanySettings = { companySettingsFocusRequest += 1 },
                                                api = stockPurchasing.issue,
                                                organizationId = organization.organizationId,
                                                installationId = hiltechApplication.installationId,
                                                newOperationId = { UUID.randomUUID().toString() },
                                                cancellationEnabled = operationAvailable(ProductOperation.PROCUREMENT_PO_CANCELLATION),
                                                amendmentApi = stockPurchasing.amendments.takeIf {
                                                    operationAvailable(ProductOperation.PROCUREMENT_PO_DELIVERY_AMENDMENTS)
                                                },
                                            )
                                            if (operationAvailable(ProductOperation.PROCUREMENT_PO_SUPPLIER_COMMUNICATIONS)) {
                                                com.hiltech.shared.core.procurement.SupplierPoCommunicationSection(
                                                    issued = stockPurchasing.issue,
                                                    communications = stockPurchasing.communications,
                                                    organizationId = organization.organizationId,
                                                    installationId = hiltechApplication.installationId,
                                                    newOperationId = { UUID.randomUUID().toString() },
                                                    currentInstant = { java.time.Instant.now().toString() },
                                                )
                                            }
                                        }
                                    }
                                })
                            }
                            if (operationAvailable(ProductOperation.PROCUREMENT_SUPPLIER_INVOICES)) {
                                add(NativeOperationArea("invoices", "فواتير الموردين", "تسجيل الفواتير ومراجعتها") {
                                    val signed = shellState as? HiltechShellState.SignedIn
                                    val identity = signed?.identity
                                    val organization = identity?.organizations?.firstOrNull { it.primary }
                                        ?: identity?.organizations?.firstOrNull()
                                    if (identity != null && organization != null) {
                                        key(identity.identityId, organization.organizationId, "finance-invoice") {
                                            SupplierInvoiceFinanceSection(
                                                api = hiltechApplication.supplierInvoiceFinanceApi,
                                                organizationId = organization.organizationId,
                                                installationId = hiltechApplication.installationId,
                                                newOperationId = { UUID.randomUUID().toString() },
                                            )
                                        }
                                    }
                                })
                            }
                        },
                    )
                },
            )
        }

        // Activity recreation must restore identity too; mutable in-memory state does not survive process death.
        if (!handleCallbackIntent(intent)) {
            restoreOrSignIn()
        }
    }

    override fun onNewIntent(
        intent: Intent,
    ) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCallbackIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        PendingEvidenceCaptureState.save(outState, pendingEvidenceCapture)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun restoreOrSignIn() {
        if (!identityRuntime.configured) {
            shellState = HiltechShellState.ConfigurationRequired(
                "Set HILTECH API and OIDC issuer configuration before sign-in.",
            )
            return
        }

        shellState = HiltechShellState.Working("Checking your HILTECH session…")
        scope.launch {
            runCatching {
                identityRuntime.restoreIdentity()
            }.onSuccess { identity ->
                if (identity == null) {
                    shellState = HiltechShellState.SignedOut
                } else {
                    showSignedIn(identity)
                }
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) return@onFailure
                // An explicit denial makes all cached read leases unusable until next verified bootstrap.
                if (AndroidIdentityRuntime.isAccessDenied(failure) ||
                    (failure is HiltechApiException && failure.httpStatus in setOf(401, 403, 404))) {
                    val priorActor = runCatching {
                        identityRuntime.restoreOfflineReadIdentity()
                    }.getOrNull()
                    identityRuntime.invalidateOfflineReadIdentity()
                    if (priorActor != null) runCatching {
                        hiltechApplication.fieldOfflineReadCache.clearIdentity(priorActor)
                    }
                }
                if (failure is HiltechApiException && failure.code == "NETWORK_UNAVAILABLE") {
                    val local = runCatching {
                        identityRuntime.restoreOfflineReadIdentity()?.let { identityId ->
                            hiltechApplication.fieldOfflineReadCache
                                .cachedToday(identityId)?.let { snapshot ->
                                    HiltechShellState.OfflineFieldReadOnly(
                                        identityId = identityId,
                                        field = HiltechFieldState(
                                            today = snapshot.value,
                                            cachedTodayAt = snapshot.fetchedAtEpochMs,
                                        ),
                                    )
                                }
                        }
                    }.getOrNull()
                    if (local != null) {
                        shellState = local
                    } else {
                        showFailure(failure)
                    }
                } else {
                    showFailure(failure)
                }
            }
        }
    }

    private fun startSignIn() {
        supportNoteContinuity.clear()
        shellState =
            HiltechShellState.Working(
                "Opening secure HILTECH sign-in…",
            )

        scope.launch {
            runCatching {
                identityRuntime.beginSignIn()
            }.onSuccess { authorizationUrl ->
                startActivity(
                    identityRuntime.browserIntent(
                        authorizationUrl,
                    ),
                )
                shellState =
                    HiltechShellState.Working(
                        "Complete sign-in in your browser…",
                    )
            }.onFailure(::showFailure)
        }
    }

    private fun handleCallbackIntent(
        intent: Intent?,
    ): Boolean {
        val uri = intent?.data
        if (
            !AndroidIdentityRuntime
                .isCallbackUri(uri)
        ) {
            return false
        }

        shellState =
            HiltechShellState.Working(
                "Verifying HILTECH identity…",
            )

        scope.launch {
            runCatching {
                identityRuntime.completeSignIn(
                    uri.toString(),
                )
            }.onSuccess { identity ->
                showSignedIn(identity)
            }.onFailure(::showFailure)
        }
        return true
    }

    private val supportNoteContinuity = com.hiltech.shared.core.service.SupportNoteContinuity()
    private var planningSessionEpoch by mutableStateOf(0)
    private var companyPeopleFocusRequest by mutableStateOf(0)

    private fun activePlanningSessionScope(): String? {
        val identity = (shellState as? HiltechShellState.SignedIn)?.identity ?: return null
        val org = identity.organizations.firstOrNull { it.primary } ?: identity.organizations.firstOrNull()
        return "${identity.identityId}:${identity.identityVersion}:${org?.organizationId}:" +
            "${org?.membershipVersion}:$planningSessionEpoch"
    }

    private fun showSignedIn(
        identity: IdentityBootstrapDto,
    ) {
        val organization = identity.organizations.firstOrNull { it.primary } ?: identity.organizations.firstOrNull()
        supportNoteContinuity.bindVerifiedIdentity(identity.identityId, organization?.organizationId)
        companyPeopleFocusRequest = 0
        planningSessionEpoch += 1
        assetLookupSequence++
        // Drop any previous-session response even if the same actor signs in again.
        personalIssuedStockSequence++
        assignedAssetLookupSequence++
        shellState =
            HiltechShellState.SignedIn(
                identity = identity,
                assetLookup = AssetLookupState(),
                people =
                    HiltechPeopleState(
                        loading = true,
                    ),
                onboarding =
                    HiltechOnboardingState(
                        loading = true,
                    ),
                field =
                    HiltechFieldState(
                        loading = true,
                    ),
            )
        refreshSecurity()
        refreshPeople()
        refreshOnboarding()
        refreshFieldWork()
        scheduleFieldCommandReplay(identity.identityId)
    }

    private fun lookupAssetTag(code: String) {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val request = ++assetLookupSequence
        shellState = signed.copy(assetLookup = AssetLookupState(loading = true))
        scope.launch {
            val response = runCatching {
                hiltechApplication.warehouseApi.lookupAssetTag(code, hiltechApplication.installationId)
            }
            val current = shellState as? HiltechShellState.SignedIn ?: return@launch
            if (request != assetLookupSequence || current.identity.identityId != signed.identity.identityId) return@launch
            val lookup = response.fold(
                onSuccess = { AssetLookupState(result = it) },
                onFailure = {
                    val unavailable = (it as? HiltechApiException)?.code == "ASSET_UNAVAILABLE"
                    AssetLookupState(message = if (unavailable) "Asset tag unavailable." else "Lookup failed. Try again.")
                },
            )
            shellState = current.copy(assetLookup = lookup)
        }
    }

    private fun refreshFieldWork() {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val identityId = signed.identity.identityId
        val previous = signed.field ?: HiltechFieldState()
        shellState = signed.copy(field = previous.copy(loading = true, errorMessage = null))

        scope.launch {
            val result = runCatching {
                hiltechApplication.fieldAssignedWorkOfflineRepository.today(
                    identityId, hiltechApplication.installationId,
                )
            }
            val active = shellState as? HiltechShellState.SignedIn ?: return@launch
            if (active.identity.identityId != identityId) return@launch

            result.onSuccess { snapshot ->
                val today = snapshot.value
                val selectedId = active.field?.selectedWorkOrderId?.takeIf { id ->
                    today.any { it.workOrderId == id }
                }
                val selectedResult = selectedId?.let { id ->
                    runCatching {
                        hiltechApplication.fieldAssignedWorkOfflineRepository.jobBundle(
                            identityId, id, hiltechApplication.installationId,
                        )
                    }
                }
                val current = shellState as? HiltechShellState.SignedIn ?: return@onSuccess
                if (current.identity.identityId != identityId) return@onSuccess
                val bundleError = selectedResult?.exceptionOrNull() as? HiltechApiException
                if (bundleError?.httpStatus in setOf(401, 403, 404)) {
                    identityRuntime.invalidateOfflineReadIdentity()
                    runCatching { hiltechApplication.fieldOfflineReadCache.clearIdentity(identityId) }
                    shellState = current.copy(field = HiltechFieldState(
                        errorMessage = "تعذر تأكيد صلاحيتك الحالية. لا يمكن عرض تكليف محفوظ.",
                    ))
                    return@onSuccess
                }
                val notVisible = bundleError?.code == "OBJECT_NOT_VISIBLE"
                val pending = selectedId?.takeUnless { notVisible }?.let { id ->
                    runCatching {
                        hiltechApplication.fieldExecutionQueue.outstanding(
                            identityId, hiltechApplication.installationId, id,
                        )
                    }.getOrNull()
                }
                val localEvidence = selectedId?.let { id ->
                    runCatching {
                        hiltechApplication.fieldEvidenceQueue.list(
                            identityId, hiltechApplication.installationId, id,
                        )
                    }.getOrDefault(emptyList())
                } ?: emptyList()
                shellState = current.copy(
                    field = HiltechFieldState(
                        loading = false,
                        today = today,
                        selectedWorkOrderId = if (notVisible) null else selectedId,
                        selectedBundle = selectedResult?.getOrNull()?.value,
                        cachedTodayAt = snapshot.fetchedAtEpochMs,
                        cachedBundleAt = selectedResult?.getOrNull()?.fetchedAtEpochMs,
                        personalIssuedStock = null,
                        personalIssuedStockLoading = false,
                        personalIssuedStockError = null,
                        pendingFieldIntent = pending,
                        localEvidence = localEvidence,
                        errorMessage = selectedResult?.exceptionOrNull()
                            ?.takeUnless { notVisible }?.message,
                    ),
                )
                if (!notVisible && selectedId != null &&
                    selectedResult?.getOrNull()?.value != null &&
                    selectedResult?.getOrNull()?.fetchedAtEpochMs == null) {
                    refreshPersonalIssuedStock(selectedId, identityId)
                }
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) return@onFailure
                val current = shellState as? HiltechShellState.SignedIn ?: return@onFailure
                if (current.identity.identityId != identityId) return@onFailure
                val denied = failure is HiltechApiException &&
                    (failure.httpStatus == 401 || failure.httpStatus == 403 ||
                        failure.httpStatus == 404 || failure.code == "REAUTH_REQUIRED")
                if (denied) {
                    identityRuntime.invalidateOfflineReadIdentity()
                    runCatching { hiltechApplication.fieldOfflineReadCache.clearIdentity(identityId) }
                }
                shellState = current.copy(
                    field = if (denied) {
                        HiltechFieldState(
                            loading = false,
                            errorMessage = "تعذر تأكيد صلاحيتك الحالية. لا يمكن عرض تكليف محفوظ.",
                        )
                    } else {
                        (current.field ?: previous).copy(
                            loading = false,
                            errorMessage = failure.message ?: "Assigned Work could not be loaded.",
                        )
                    },
                )
            }
        }
    }

    private fun selectCachedFieldWork(workOrderId: String, offline: HiltechShellState.OfflineFieldReadOnly) {
        if (offline.field.today.none { it.workOrderId == workOrderId }) return
        shellState = offline.copy(
            field = offline.field.copy(
                loading = true,
                selectedWorkOrderId = workOrderId,
                selectedBundle = null,
                cachedBundleAt = null,
                pendingFieldIntent = null,
                fieldIntentMessage = null,
                errorMessage = null,
                personalIssuedStock = null,
                personalIssuedStockLoading = false,
                personalIssuedStockError = null,
                materialUsageIntents = emptyList(),
                materialUsageMessage = null,
            ),
        )
        scope.launch {
            val snapshot = runCatching {
                hiltechApplication.fieldOfflineReadCache
                    .cachedBundle(offline.identityId, workOrderId)
            }.getOrNull()
            val pending = snapshot?.let {
                runCatching {
                    hiltechApplication.fieldExecutionQueue.outstanding(
                        offline.identityId, hiltechApplication.installationId, workOrderId,
                    )
                }.getOrNull()
            }
            val materialIntents = runCatching {
                hiltechApplication.fieldMaterialUsageQueue.list(
                    offline.identityId,
                    hiltechApplication.installationId,
                    workOrderId,
                )
            }.getOrDefault(emptyList())
            val current = shellState as? HiltechShellState.OfflineFieldReadOnly ?: return@launch
            if (current.identityId != offline.identityId ||
                current.field.selectedWorkOrderId != workOrderId) return@launch
            shellState = current.copy(
                field = current.field.copy(
                    loading = false,
                    selectedBundle = snapshot?.value,
                    cachedBundleAt = snapshot?.fetchedAtEpochMs,
                    pendingFieldIntent = pending,
                    materialUsageIntents = materialIntents,
                    materialUsageMessage = null,
                    errorMessage = if (snapshot == null) {
                        "تفاصيل العمل دي مش متخزنة على الجهاز. يلزم اتصال بالإنترنت."
                    } else null,
                ),
            )
        }
    }

    private fun selectFieldWork(workOrderId: String) {
        val offline = shellState as? HiltechShellState.OfflineFieldReadOnly
        if (offline != null) {
            selectCachedFieldWork(workOrderId, offline)
            return
        }
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val identityId = signed.identity.identityId
        val field = signed.field ?: HiltechFieldState()
        if (field.today.none { it.workOrderId == workOrderId }) return
        shellState = signed.copy(
            field = field.copy(
                loading = true,
                selectedWorkOrderId = workOrderId,
                selectedBundle = null,
                cachedBundleAt = null,
                pendingFieldIntent = null,
                fieldIntentMessage = null,
                personalIssuedStock = null,
                personalIssuedStockLoading = false,
                personalIssuedStockError = null,
                materialUsageIntents = emptyList(),
                materialUsageMessage = null,
                assignedAssetLookup = AssetLookupState(),
                engineeringTestSubmitting = false,
                engineeringTestMessage = null,
                errorMessage = null,
            ),
        )
        scope.launch {
            runCatching {
                hiltechApplication.fieldAssignedWorkOfflineRepository.jobBundle(
                    identityId, workOrderId, hiltechApplication.installationId,
                )
            }.onSuccess { snapshot ->
                val pending = runCatching {
                    hiltechApplication.fieldExecutionQueue.outstanding(
                        identityId, hiltechApplication.installationId, workOrderId,
                    )
                }.getOrNull()
                val localEvidence = runCatching {
                    hiltechApplication.fieldEvidenceQueue.list(
                        identityId, hiltechApplication.installationId, workOrderId,
                    )
                }.getOrDefault(emptyList())
                val materialIntents = runCatching {
                    hiltechApplication.fieldMaterialUsageQueue.list(
                        identityId, hiltechApplication.installationId, workOrderId,
                    )
                }.getOrDefault(emptyList())
                val current = shellState as? HiltechShellState.SignedIn ?: return@onSuccess
                if (current.identity.identityId != identityId ||
                    current.field?.selectedWorkOrderId != workOrderId) return@onSuccess
                shellState = current.copy(
                    field = (current.field ?: HiltechFieldState()).copy(
                        loading = false,
                        selectedBundle = snapshot.value,
                        cachedBundleAt = snapshot.fetchedAtEpochMs,
                        pendingFieldIntent = pending,
                        fieldIntentMessage = null,
                        localEvidence = localEvidence,
                        materialUsageIntents = materialIntents,
                        materialUsageMessage = null,
                        personalIssuedStock = null,
                        personalIssuedStockLoading = false,
                        personalIssuedStockError = null,
                        assignedAssetLookup = AssetLookupState(),
                        engineeringTestSubmitting = false,
                        engineeringTestMessage = null,
                        errorMessage = null,
                    ),
                )
                if (snapshot.fetchedAtEpochMs == null) {
                    refreshPersonalIssuedStock(workOrderId, identityId)
                }
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) return@onFailure
                val current = shellState as? HiltechShellState.SignedIn ?: return@onFailure
                if (current.identity.identityId != identityId ||
                    current.field?.selectedWorkOrderId != workOrderId) return@onFailure
                val denied = failure is HiltechApiException &&
                    (failure.httpStatus == 401 || failure.httpStatus == 403 ||
                        failure.httpStatus == 404 || failure.code == "REAUTH_REQUIRED")
                if (denied) {
                    identityRuntime.invalidateOfflineReadIdentity()
                    runCatching { hiltechApplication.fieldOfflineReadCache.clearIdentity(identityId) }
                }
                if (denied) {
                    shellState = current.copy(
                        field = HiltechFieldState(
                            loading = false,
                            errorMessage = "تعذر تأكيد صلاحيتك الحالية. لا يمكن عرض تكليف محفوظ.",
                        ),
                    )
                } else if (failure is HiltechApiException && failure.code == "OBJECT_NOT_VISIBLE") {
                    shellState = current.copy(
                        field = (current.field ?: HiltechFieldState()).copy(
                            loading = false,
                            selectedWorkOrderId = null,
                            selectedBundle = null,
                            cachedBundleAt = null,
                            errorMessage = "التكليف لم يعد متاحًا لك.",
                        ),
                    )
                    refreshFieldWork()
                } else {
                    shellState = current.copy(
                        field = (current.field ?: HiltechFieldState()).copy(
                            loading = false,
                            errorMessage = failure.message ?: "Job bundle could not be loaded.",
                        ),
                    )
                }
            }
        }
    }


    private fun lookupAssignedAssetTag(workOrderId: String, code: String) {
        if (!assignedAssetLookupEnabled) return
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val field = signed.field ?: return
        val actorId = signed.identity.identityId
        if (field.selectedWorkOrderId != workOrderId ||
            field.selectedBundle?.workOrderId != workOrderId ||
            field.cachedBundleAt != null) return

        val request = ++assignedAssetLookupSequence
        shellState = signed.copy(
            field = field.copy(assignedAssetLookup = AssetLookupState(loading = true)),
        )
        scope.launch {
            val result = runCatching {
                hiltechApplication.fieldAssignedWorkApi.assignedAssetTag(
                    workOrderId, code, hiltechApplication.installationId,
                )
            }
            if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) return@launch
            val current = shellState as? HiltechShellState.SignedIn ?: return@launch
            val selected = current.field ?: return@launch
            if (request != assignedAssetLookupSequence ||
                current.identity.identityId != actorId ||
                selected.selectedWorkOrderId != workOrderId ||
                selected.selectedBundle?.workOrderId != workOrderId ||
                selected.cachedBundleAt != null) return@launch

            val failure = result.exceptionOrNull() as? HiltechApiException
            if (failure?.httpStatus in setOf(401, 403) || failure?.code == "REAUTH_REQUIRED") {
                identityRuntime.invalidateOfflineReadIdentity()
                runCatching { hiltechApplication.fieldOfflineReadCache.clearIdentity(actorId) }
                shellState = current.copy(
                    field = HiltechFieldState(
                        today = selected.today,
                        errorMessage = "صلاحية عرض التكليف اتغيرت. يلزم إعادة التأكد من السيرفر.",
                    ),
                )
                return@launch
            }

            val lookup = result.fold(
                onSuccess = { AssetLookupState(result = it) },
                onFailure = {
                    val unavailable = (it as? HiltechApiException)?.code ==
                        "FIELD_ASSET_LOOKUP_UNAVAILABLE"
                    AssetLookupState(
                        message = if (unavailable) {
                            "الأصل غير متاح داخل التكليف الحالي."
                        } else {
                            "تعذر قراءة AssetTag. حاول مرة تانية."
                        },
                    )
                },
            )
            shellState = current.copy(field = selected.copy(assignedAssetLookup = lookup))
        }
    }


    private fun submitEngineeringTest(
        workOrderId: String,
        draft: FieldEngineeringTestDraft,
    ) {
        if (!engineeringTestsEnabled) return
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val field = signed.field ?: return
        val bundle = field.selectedBundle ?: return
        if (field.selectedWorkOrderId != workOrderId ||
            bundle.workOrderId != workOrderId ||
            field.cachedBundleAt != null ||
            field.engineeringTestSubmitting) return

        val requirement = bundle.evidenceRequirements
            .singleOrNull { it.requirementKey == draft.requirementKey }
            ?: return
        val test = requirement.structuredTest ?: return
        val binding = bundle.binding ?: return
        val rawEvidenceId =
            bundle.existingEvidence.firstOrNull {
                it.requirementKey == draft.requirementKey &&
                    it.storageState == "READY"
            }?.evidenceId
        val actorId = signed.identity.identityId
        val requestSequence = ++engineeringTestSequence
        val operationId = UUID.randomUUID().toString()
        val capturedAtEpochMs = System.currentTimeMillis()
        val capturedAt = Instant.ofEpochMilli(capturedAtEpochMs).toString()
        shellState = signed.copy(
            field = field.copy(
                engineeringTestSubmitting = true,
                engineeringTestMessage = null,
            ),
        )
        scope.launch {
            if (test.rawEvidenceRequired && rawEvidenceId == null) {
                val queued =
                    runCatching {
                        hiltechApplication.fieldEngineeringTestOfflineQueue.queue(
                            actorId = actorId,
                            installationId = hiltechApplication.installationId,
                            bundle = bundle,
                            draft = draft,
                            operationId = operationId,
                            capturedAtEpochMs = capturedAtEpochMs,
                            verifiedOnlineThisSession = true,
                            serverReadyEvidenceId = null,
                        )
                    }
                if (queued.isSuccess) scheduleFieldCommandReplay(actorId)
                val current =
                    shellState as? HiltechShellState.SignedIn
                        ?: return@launch
                val selected =
                    current.field ?: return@launch
                if (
                    requestSequence != engineeringTestSequence ||
                    current.identity.identityId != actorId ||
                    selected.selectedWorkOrderId != workOrderId ||
                    selected.selectedBundle?.workOrderId != workOrderId ||
                    selected.cachedBundleAt != null
                ) {
                    return@launch
                }
                queued.fold(
                    onSuccess = {
                        shellState =
                            current.copy(
                                field =
                                    selected.copy(
                                        engineeringTestSubmitting = false,
                                        engineeringTestMessage =
                                            "تم حفظ نتيجة الاختبار محليًا. سيتم رفع الـEvidence ثم اعتماد النتيجة عند رجوع الاتصال.",
                                    ),
                            )
                    },
                    onFailure = { error ->
                        shellState =
                            current.copy(
                                field =
                                    selected.copy(
                                        engineeringTestSubmitting = false,
                                        engineeringTestMessage =
                                            error.message
                                                ?: "لازم تسجل الـEvidence المطلوب قبل حفظ الاختبار أوفلاين.",
                                    ),
                            )
                    },
                )
                return@launch
            }

            val result = runCatching {
                val instrumentAssetId =
                    if (test.instrumentAssetRequired) {
                        val tag = draft.instrumentTag?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: error("Instrument AssetTag is required.")
                        hiltechApplication.fieldAssignedWorkApi.assignedAssetTag(
                            workOrderId,
                            tag,
                            hiltechApplication.installationId,
                        ).assetId
                    } else {
                        null
                    }
                hiltechApplication.fieldAssignedWorkApi.captureEngineeringTest(
                    workOrderId = workOrderId,
                    request = FieldEngineeringTestCaptureDto(
                        operationId = operationId,
                        assignmentId = bundle.assignment.assignmentId,
                        assignmentVersion = bundle.assignment.version,
                        workOrderVersion = bundle.workOrderVersion,
                        evidencePolicyId = binding.evidencePolicy.id,
                        evidencePolicyRevision = binding.evidencePolicy.revision,
                        requirementKey = draft.requirementKey,
                        schemaTemplateId = test.templateId,
                        schemaTemplateRevision = test.templateRevision,
                        schemaVersion = test.schemaVersion,
                        testSubjectRef = draft.testSubjectRef,
                        values = draft.values,
                        instrumentAssetId = instrumentAssetId,
                        rawEvidenceId = rawEvidenceId,
                        deviceReportedStatus = draft.deviceReportedStatus,
                        capturedAt = capturedAt,
                        clientOccurredAt = capturedAt,
                    ),
                    installationId = hiltechApplication.installationId,
                )
            }
            if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) return@launch
            val current = shellState as? HiltechShellState.SignedIn ?: return@launch
            val selected = current.field ?: return@launch
            if (requestSequence != engineeringTestSequence ||
                current.identity.identityId != actorId ||
                selected.selectedWorkOrderId != workOrderId ||
                selected.selectedBundle?.workOrderId != workOrderId ||
                selected.cachedBundleAt != null) return@launch

            val failure = result.exceptionOrNull() as? HiltechApiException
            if (failure?.httpStatus in setOf(401, 403) ||
                failure?.code in setOf("REAUTH_REQUIRED", "OBJECT_NOT_VISIBLE", "ENGINEERING_TEST_UNAVAILABLE")) {
                if (failure?.httpStatus in setOf(401, 403) || failure?.code == "REAUTH_REQUIRED") {
                    identityRuntime.invalidateOfflineReadIdentity()
                    runCatching { hiltechApplication.fieldOfflineReadCache.clearIdentity(actorId) }
                }
                shellState = current.copy(
                    field = selected.copy(
                        engineeringTestSubmitting = false,
                        engineeringTestMessage =
                            "الاختبار لم يعد متاحًا بالصلاحية/الـconfig الحالي. أعد تحميل التكليف.",
                    ),
                )
                return@launch
            }

            val retryableNetworkFailure =
                failure != null &&
                    (
                        failure.retryable ||
                            failure.code == "NETWORK_UNAVAILABLE" ||
                            failure.httpStatus == 429 ||
                            (failure.httpStatus ?: 0) >= 500
                    )
            if (retryableNetworkFailure) {
                val queued =
                    runCatching {
                        hiltechApplication.fieldEngineeringTestOfflineQueue.queue(
                            actorId = actorId,
                            installationId = hiltechApplication.installationId,
                            bundle = bundle,
                            draft = draft,
                            operationId = operationId,
                            capturedAtEpochMs = capturedAtEpochMs,
                            verifiedOnlineThisSession = true,
                            serverReadyEvidenceId = rawEvidenceId,
                        )
                    }
                if (queued.isSuccess) {
                    shellState =
                        current.copy(
                            field =
                                selected.copy(
                                    engineeringTestSubmitting = false,
                                    engineeringTestMessage =
                                        "الاتصال انقطع؛ النتيجة محفوظة محليًا وستُراجع على السيرفر عند رجوع الشبكة.",
                                ),
                        )
                    scheduleFieldCommandReplay(actorId)
                    return@launch
                }
                shellState =
                    current.copy(
                        field =
                            selected.copy(
                                engineeringTestSubmitting = false,
                                engineeringTestMessage =
                                    queued.exceptionOrNull()?.message
                                        ?: "تعذر حفظ نتيجة الاختبار محليًا.",
                            ),
                    )
                return@launch
            }

            result.fold(
                onSuccess = { receipt ->
                    shellState = current.copy(
                        field = selected.copy(
                            engineeringTestSubmitting = false,
                            engineeringTestMessage =
                                "تم حفظ النتيجة: " + receipt.evaluatedStatus +
                                    " · " + receipt.testSubjectRef,
                        ),
                    )
                },
                onFailure = { error ->
                    val api = error as? HiltechApiException
                    val stale = api?.httpStatus == 409 ||
                        api?.code?.contains("CHANGED") == true ||
                        api?.code?.contains("CALIBRATION") == true
                    shellState = current.copy(
                        field = selected.copy(
                            engineeringTestSubmitting = false,
                            engineeringTestMessage =
                                if (stale) {
                                    "المصدر أو الـschema اتغير. أعد تحميل التكليف قبل المحاولة."
                                } else {
                                    api?.envelope?.message
                                        ?: error.message
                                        ?: "تعذر إرسال نتيجة الاختبار."
                                },
                        ),
                    )
                },
            )
        }
    }


    private fun refreshPersonalIssuedStockSelected(workOrderId: String) {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        if (signed.field?.selectedWorkOrderId != workOrderId) return
        refreshPersonalIssuedStock(workOrderId, signed.identity.identityId)
    }

    /** S04A: read-only, never cached, never shared across actor or WorkOrder. */
    private fun refreshPersonalIssuedStock(workOrderId: String, actorId: String) {
        if (!personalIssuedStockEnabled) return
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val field = signed.field ?: return
        if (signed.identity.identityId != actorId ||
            field.selectedWorkOrderId != workOrderId ||
            field.cachedBundleAt != null ||
            field.selectedBundle?.workOrderId != workOrderId) return
        val request = ++personalIssuedStockSequence
        shellState = signed.copy(field = field.copy(
            personalIssuedStock = null,
            personalIssuedStockLoading = true,
            personalIssuedStockError = null,
        ))
        scope.launch {
            val result = runCatching {
                hiltechApplication.fieldAssignedWorkApi.personalIssuedStock(
                    workOrderId, hiltechApplication.installationId,
                )
            }
            val materialIntents = runCatching {
                hiltechApplication.fieldMaterialUsageQueue.list(
                    actorId,
                    hiltechApplication.installationId,
                    workOrderId,
                )
            }.getOrDefault(emptyList())
            if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) return@launch
            val current = shellState as? HiltechShellState.SignedIn ?: return@launch
            val selected = current.field ?: return@launch
            if (request != personalIssuedStockSequence ||
                current.identity.identityId != actorId ||
                selected.selectedWorkOrderId != workOrderId ||
                selected.cachedBundleAt != null ||
                selected.selectedBundle?.workOrderId != workOrderId) return@launch

            val denied = result.exceptionOrNull() as? HiltechApiException
            if (denied?.httpStatus in setOf(401, 403) ||
                denied?.code in setOf("REAUTH_REQUIRED", "OBJECT_NOT_VISIBLE")) {
                identityRuntime.invalidateOfflineReadIdentity()
                runCatching { hiltechApplication.fieldOfflineReadCache.clearIdentity(actorId) }
                shellState = current.copy(field = HiltechFieldState(
                    today = selected.today,
                    errorMessage = "صلاحية عرض التكليف اتغيرت. يلزم إعادة التأكد من السيرفر.",
                ))
                return@launch
            }
            result.onSuccess { projection ->
                if (projection.workOrderId != workOrderId ||
                    projection.workOrderVersion != selected.selectedBundle?.workOrderVersion) {
                    shellState = current.copy(field = selected.copy(
                        personalIssuedStock = null,
                        personalIssuedStockLoading = false,
                        personalIssuedStockError = "مصدر الخامات اتغير؛ حدّث التكليف قبل القراءة.",
                        materialUsageIntents = materialIntents,
                    ))
                } else {
                    shellState = current.copy(field = selected.copy(
                        personalIssuedStock = projection,
                        personalIssuedStockLoading = false,
                        personalIssuedStockError = null,
                        materialUsageIntents = materialIntents,
                    ))
                }
            }.onFailure { failure ->
                shellState = current.copy(field = selected.copy(
                    personalIssuedStock = null,
                    personalIssuedStockLoading = false,
                    personalIssuedStockError = failure.message ?: "تعذر قراءة الرصيد الحالي.",
                    materialUsageIntents = materialIntents,
                ))
            }
        }
    }

    private fun scheduleFieldCommandReplay(identityId: String) =
        HiltechSyncScheduler.enqueueWhenConnected(this, identityId)

    private fun queueFieldCompletion() {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val actorId = signed.identity.identityId
        val field = signed.field ?: return
        val bundle = field.selectedBundle ?: return
        if (
            field.cachedBundleAt != null ||
            field.selectedWorkOrderId != bundle.workOrderId ||
            field.pendingFieldIntent != null
        ) {
            return
        }

        val operationId = UUID.randomUUID().toString()
        scope.launch {
            runCatching {
                hiltechApplication.fieldCompletionQueue.queue(
                    identityId = actorId,
                    installationId = hiltechApplication.installationId,
                    bundle = bundle,
                    operationId = operationId,
                    nowEpochMs = System.currentTimeMillis(),
                    verifiedOnlineThisSession = true,
                )
            }.onSuccess { queued ->
                scheduleFieldCommandReplay(actorId)
                val current = shellState as? HiltechShellState.SignedIn ?: return@onSuccess
                val selected = current.field ?: return@onSuccess
                if (
                    current.identity.identityId != actorId ||
                    selected.selectedWorkOrderId != bundle.workOrderId ||
                    selected.selectedBundle?.workOrderVersion != bundle.workOrderVersion ||
                    selected.cachedBundleAt != null
                ) {
                    return@onSuccess
                }
                shellState = current.copy(
                    field = selected.copy(
                        pendingFieldIntent = FieldQueuedIntent(
                            operationId = queued.operationId,
                            commandType = "SubmitWorkCompletion",
                            state = queued.state,
                            targetId = queued.workOrderId,
                        ),
                        fieldIntentMessage =
                            "طلب التسليم محفوظ محليًا، وليس موافقة نهائية. المزامنة ستراجع الشروط على السيرفر.",
                    ),
                )
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) return@onFailure
                val current = shellState as? HiltechShellState.SignedIn ?: return@onFailure
                val selected = current.field ?: return@onFailure
                if (
                    current.identity.identityId != actorId ||
                    selected.selectedWorkOrderId != bundle.workOrderId
                ) {
                    return@onFailure
                }
                shellState = current.copy(
                    field = selected.copy(
                        fieldIntentMessage =
                            failure.message ?: "تعذر حفظ طلب تسليم العمل للمراجعة.",
                    ),
                )
            }
        }
    }

    private fun queueMaterialUsage(
        item: FieldPersonalIssuedStockLineDto,
        quantity: String,
    ) {
        if (!materialUsageReportingEnabled) return
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val identityId = signed.identity.identityId
        val field = signed.field ?: return
        val bundle = field.selectedBundle ?: return
        val issued = field.personalIssuedStock ?: return
        if (field.cachedBundleAt != null ||
            field.selectedWorkOrderId != bundle.workOrderId ||
            issued.workOrderId != bundle.workOrderId ||
            issued.workOrderVersion != bundle.workOrderVersion ||
            issued.status != "SOURCE_CURRENT") return

        scope.launch {
            runCatching {
                hiltechApplication.fieldMaterialUsageQueue.queue(
                    identityId = identityId,
                    installationId = hiltechApplication.installationId,
                    bundle = bundle,
                    issued = issued,
                    item = item,
                    quantity = quantity,
                    operationId = UUID.randomUUID().toString(),
                    nowEpochMs = System.currentTimeMillis(),
                    verifiedOnlineThisSession = true,
                )
            }.onSuccess {
                scheduleFieldCommandReplay(identityId)
                val intents = runCatching {
                    hiltechApplication.fieldMaterialUsageQueue.list(
                        identityId,
                        hiltechApplication.installationId,
                        bundle.workOrderId,
                    )
                }.getOrDefault(emptyList())
                val current = shellState as? HiltechShellState.SignedIn ?: return@onSuccess
                if (current.identity.identityId != identityId ||
                    current.field?.selectedWorkOrderId != bundle.workOrderId) return@onSuccess
                val latest = current.field ?: return@onSuccess
                shellState = current.copy(
                    field = latest.copy(
                        materialUsageIntents = intents,
                        materialUsageMessage =
                            "اتحفظ بلاغ الاستخدام محليًا. الرصيد مش هيتغير إلا بعد قبول السيرفر ومراجعة المخزن.",
                    ),
                )
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) return@onFailure
                val current = shellState as? HiltechShellState.SignedIn ?: return@onFailure
                if (current.identity.identityId != identityId ||
                    current.field?.selectedWorkOrderId != bundle.workOrderId) return@onFailure
                shellState = current.copy(
                    field = (current.field ?: HiltechFieldState()).copy(
                        materialUsageMessage =
                            failure.message ?: "تعذر حفظ بلاغ استخدام الخامة.",
                    ),
                )
            }
        }
    }

    private fun queueFieldExecution(action: FieldExecutionIntent, reason: String?) {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val identityId = signed.identity.identityId
        val field = signed.field ?: return
        val bundle = field.selectedBundle ?: return
        if (field.cachedBundleAt != null || field.selectedWorkOrderId != bundle.workOrderId) return
        if (field.pendingFieldIntent != null) return

        scope.launch {
            runCatching {
                hiltechApplication.fieldExecutionQueue.queue(
                    identityId = identityId,
                    installationId = hiltechApplication.installationId,
                    bundle = bundle,
                    action = action,
                    operationId = UUID.randomUUID().toString(),
                    nowEpochMs = System.currentTimeMillis(),
                    verifiedOnlineThisSession = true,
                    explanation = reason,
                )
            }.onSuccess { pending ->
                scheduleFieldCommandReplay(identityId)
                val current = shellState as? HiltechShellState.SignedIn ?: return@onSuccess
                if (current.identity.identityId != identityId ||
                    current.field?.selectedWorkOrderId != bundle.workOrderId) return@onSuccess
                val latestField = current.field ?: return@onSuccess
                shellState = current.copy(
                    field = latestField.copy(
                        pendingFieldIntent = pending,
                        fieldIntentMessage = "الأمر محفوظ على الجهاز. لم يتم تأكيد تطبيقه من السيرفر.",
                    ),
                )
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) return@onFailure
                val current = shellState as? HiltechShellState.SignedIn ?: return@onFailure
                if (current.identity.identityId != identityId ||
                    current.field?.selectedWorkOrderId != bundle.workOrderId) return@onFailure
                shellState = current.copy(field = (current.field ?: HiltechFieldState()).copy(
                    fieldIntentMessage = failure.message ?: "تعذر حفظ أمر العمل محليًا.",
                ))
            }
        }
    }

    private fun eligibleEvidenceRequirement(key: String): PendingEvidenceCapture? {
        val signed = shellState as? HiltechShellState.SignedIn ?: return null
        val field = signed.field ?: return null
        val bundle = field.selectedBundle ?: return null
        if (field.cachedBundleAt != null || field.selectedWorkOrderId != bundle.workOrderId ||
            !bundle.executionCapabilities.evidenceCaptureOffline) return null
        val requirement = bundle.evidenceRequirements.singleOrNull { it.requirementKey == key }
            ?: return null
        if (!requirement.offlineCaptureAllowedByPolicy ||
            requirement.allowedContentTypes.isEmpty()) return null
        val binding = bundle.binding ?: return null
        return PendingEvidenceCapture(
            actorId = signed.identity.identityId,
            workOrderId = bundle.workOrderId,
            requirementKey = key,
            assignmentId = bundle.assignment.assignmentId,
            assignmentVersion = bundle.assignment.version,
            workOrderVersion = bundle.workOrderVersion,
            bindingRevision = binding.bindingRevision,
            evidencePolicyId = binding.evidencePolicy.id,
            evidencePolicyRevision = binding.evidencePolicy.revision,
        )
    }

    private fun selectEvidenceFile(key: String) {
        val request = eligibleEvidenceRequirement(key) ?: return
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val bundle = signed.field?.selectedBundle ?: return
        val types = bundle.evidenceRequirements.singleOrNull { it.requirementKey == key }
            ?.allowedContentTypes?.toTypedArray() ?: return
        pendingEvidenceCapture = request
        chooseEvidenceDocument.launch(types)
    }

    private fun startEvidencePhoto(key: String) {
        val request = eligibleEvidenceRequirement(key) ?: return
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val bundle = signed.field?.selectedBundle ?: return
        if (bundle.evidenceRequirements.none {
                it.requirementKey == key && "image/jpeg" in it.allowedContentTypes
            }) return
        val dir = File(filesDir, "field-camera")
        if (!dir.exists() && !dir.mkdirs()) return
        val photo = File(dir, UUID.randomUUID().toString() + ".jpg")
        val uri = FileProvider.getUriForFile(
            this, packageName + ".field-evidence", photo,
        )
        pendingEvidenceCapture = request.copy(cameraFile = photo)
        takeEvidencePhoto.launch(uri)
    }

    private fun captureEvidenceUri(request: PendingEvidenceCapture, uri: Uri) {
        saveFieldEvidence(request) { evidenceId ->
            hiltechApplication.fieldEvidenceFiles.importFromUri(evidenceId, uri)
        }
    }

    private fun captureEvidenceCamera(request: PendingEvidenceCapture, photo: File) {
        saveFieldEvidence(request) { evidenceId ->
            hiltechApplication.fieldEvidenceFiles.saveFromFile(evidenceId, "image/jpeg", photo)
        }
    }

    private fun saveFieldEvidence(
        request: PendingEvidenceCapture,
        read: suspend (String) -> com.hiltech.android.field.PrivateFieldEvidenceFile,
    ) {
        val evidenceId = UUID.randomUUID().toString()
        scope.launch {
            var staged = false
            runCatching {
                val file = read(evidenceId)
                val signed = shellState as? HiltechShellState.SignedIn
                if (signed != null && signed.identity.identityId != request.actorId) {
                    throw IllegalStateException("Evidence belongs to a different technician.")
                }
                val selected = signed?.field
                // Normal path: the originally verified, non-cached JobBundle
                // still exists even when the network drops during camera capture.
                val inSessionBundle = selected?.takeIf {
                    it.selectedWorkOrderId == request.workOrderId &&
                        it.cachedBundleAt == null
                }?.selectedBundle
                val bundle = inSessionBundle ?: run {
                    if (selected?.selectedWorkOrderId != null &&
                        selected.selectedWorkOrderId != request.workOrderId) {
                        throw IllegalStateException("Selected WorkOrder changed during capture.")
                    }
                    // Activity recreation can deliver camera/picker results before
                    // MainActivity's asynchronous login and Today refresh completes.
                    // Restore current online identity and request a fresh server
                    // JobBundle; a stale offline cache is never capture authority.
                    val verified = identityRuntime.restoreIdentity()
                        ?: throw IllegalStateException("Technician must sign in again before Evidence capture.")
                    if (verified.identityId != request.actorId) {
                        throw IllegalStateException("Technician identity changed during Evidence capture.")
                    }
                    val source = hiltechApplication.fieldAssignedWorkOfflineRepository.jobBundle(
                        request.actorId, request.workOrderId,
                        hiltechApplication.installationId,
                    )
                    if (source.cached || source.fetchedAtEpochMs != null) {
                        throw IllegalStateException("Current online JobBundle is required to recover camera capture.")
                    }
                    source.value
                }
                if (!request.matches(bundle)) {
                    throw IllegalStateException("WorkOrder, assignment or EvidencePolicy changed during capture.")
                }
                val row = hiltechApplication.fieldEvidenceQueue.capture(
                    actorId = request.actorId,
                    installationId = hiltechApplication.installationId,
                    bundle = bundle,
                    requirementKey = request.requirementKey,
                    contentType = file.contentType,
                    sizeBytes = file.sizeBytes,
                    sha256 = file.sha256,
                    localFileRef = file.fileRef,
                    evidenceId = evidenceId,
                    capturedAtEpochMs = System.currentTimeMillis(),
                    verifiedOnlineThisSession = true,
                )
                staged = true
                scheduleFieldCommandReplay(request.actorId)
                val records = hiltechApplication.fieldEvidenceQueue.list(
                    request.actorId, hiltechApplication.installationId, request.workOrderId,
                )
                val active = shellState as? HiltechShellState.SignedIn
                val visibleField = active?.field
                if (active?.identity?.identityId == request.actorId &&
                    visibleField != null &&
                    visibleField.selectedWorkOrderId == request.workOrderId) {
                    shellState = active.copy(
                        field = visibleField.copy(
                            localEvidence = records,
                            evidenceMessage = "الدليل محفوظ محليًا (LOCAL_READY)، ولم يُعتمد على السيرفر.",
                        ),
                    )
                }
                row
            }.onFailure { failure ->
                if (failure is kotlinx.coroutines.CancellationException) return@onFailure
                if (!staged) {
                    hiltechApplication.fieldEvidenceFiles.removeAfterFailedCapture(evidenceId)
                }
                val active = shellState as? HiltechShellState.SignedIn
                val visibleField = active?.field
                if (active?.identity?.identityId == request.actorId &&
                    visibleField != null &&
                    visibleField.selectedWorkOrderId == request.workOrderId) {
                    shellState = active.copy(field = visibleField.copy(
                        evidenceMessage = failure.message ?: "تعذر حفظ الدليل، ولم يتم رفعه.",
                    ))
                }
            }
            if (staged) request.cameraFile?.delete()
        }
    }

    private fun refreshSecurity() {
        val signed =
            shellState as? HiltechShellState.SignedIn
                ?: return

        scope.launch {
            runCatching {
                identityRuntime.loadSecuritySnapshot()
            }.onSuccess { security ->
                val current =
                    shellState as? HiltechShellState.SignedIn
                if (
                    current != null &&
                    current.identity.identityId ==
                    signed.identity.identityId
                ) {
                    shellState =
                        current.copy(
                            security = security,
                        )
                }
            }.onFailure(::showFailure)
        }
    }

    private fun HiltechShellState.SignedIn.peopleScope() =
        identity.organizations.let { organizations ->
            organizations.firstOrNull { it.primary } ?: organizations.firstOrNull()
        }?.let { identity.identityId to it.organizationId }

    private fun updatePeople(
        expectedScope: Pair<String, String>,
        requestSequence: Int,
        update: (HiltechPeopleState) -> HiltechPeopleState,
    ) {
        val current = shellState as? HiltechShellState.SignedIn ?: return
        if (current.peopleScope() == expectedScope && requestSequence == peopleRequestSequence) {
            shellState = current.copy(people = update(current.people ?: HiltechPeopleState()))
        }
    }

    private fun refreshPeople() {
        val signed =
            shellState as?
                HiltechShellState.SignedIn
                ?: return
        val peopleScope = signed.peopleScope() ?: return
        val organizationId = peopleScope.second
        val requestSequence = ++peopleRequestSequence

        shellState =
            signed.copy(
                people =
                    (signed.people
                        ?: HiltechPeopleState())
                        .copy(
                            loading = true,
                            errorMessage = null,
                        ),
            )

        scope.launch {
            val ownProfileResult =
                runCatching {
                    hiltechApplication.peopleApi
                        .own(
                            organizationId =
                                organizationId,
                            installationId =
                                hiltechApplication
                                    .installationId,
                        )
                }
            val ownAssignmentResult =
                runCatching {
                    hiltechApplication
                        .workforceAssignmentApi
                        .own(
                            organizationId =
                                organizationId,
                            installationId =
                                hiltechApplication
                                    .installationId,
                        )
                }
            val directory = runCatching {
                hiltechApplication.peopleApi.directory(organizationId, hiltechApplication.installationId)
            }.getOrNull()
            val structure = if (directory?.canManagePeople == true) {
                runCatching {
                    hiltechApplication.workforceAssignmentApi.structure(organizationId, hiltechApplication.installationId)
                }.getOrNull()
            } else null

            updatePeople(peopleScope, requestSequence) { people ->
                val profileFailure =
                    ownProfileResult
                        .exceptionOrNull()
                val assignmentFailure =
                    ownAssignmentResult
                        .exceptionOrNull()

                val profileMessage =
                    when {
                        profileFailure == null ->
                            null

                        profileFailure is HiltechApiException &&
                            profileFailure.code ==
                            "EMPLOYEE_PROFILE_NOT_FOUND" ->
                            "No employee profile is linked to this identity yet."

                        else ->
                            profileFailure.message
                                ?: "People profile could not be loaded."
                    }

                val assignmentMessage =
                    when {
                        assignmentFailure == null ->
                            null

                        ownProfileResult.isFailure ->
                            null

                        assignmentFailure is HiltechApiException &&
                            assignmentFailure.code ==
                            "WORKFORCE_ASSIGNMENT_NOT_FOUND" ->
                            "No current workforce assignment yet."

                        else ->
                            assignmentFailure.message
                                ?: "Workforce assignment could not be loaded."
                    }

                HiltechPeopleState(
                    directory = directory,
                    selectedEmployee = people.selectedEmployee.takeIf { directory?.canManagePeople == true },
                    selectedWorkforceAssignment = people.selectedWorkforceAssignment.takeIf { directory?.canManagePeople == true },
                    selectedWorkforceHistory = people.selectedWorkforceHistory.takeIf { directory?.canManagePeople == true },
                    selectedOffboarding = people.selectedOffboarding.takeIf { directory?.canManagePeople == true },
                    workforceStructure = structure,
                    ownProfile = ownProfileResult.getOrNull(),
                    ownWorkforceAssignment = ownAssignmentResult.getOrNull(),
                    errorMessage = listOfNotNull(profileMessage, assignmentMessage)
                        .joinToString(" ").ifBlank { null },
                )
            }
        }
    }

    private fun selectEmployee(employeeId: String) {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val directory = signed.people?.directory ?: return
        if (!directory.canManagePeople || directory.items.none { it.employeeId == employeeId }) return

        loadPeopleEmployee(keepSelection = signed.people?.selectedEmployee?.employeeId == employeeId,
            expectedEmployeeId = employeeId) { _, _ ->
            hiltechApplication.peopleApi.detail(employeeId, hiltechApplication.installationId)
        }
    }

    private fun createEmployee(draft: com.hiltech.shared.core.people.EmployeeCreationDraft) {
        if (!draft.isValid()) return
        val expectedSession = activePlanningSessionScope() ?: return
        val client = com.hiltech.shared.core.people.PeopleApiClient(
            hiltechApplication.productApiForSession { activePlanningSessionScope() == expectedSession },
        )
        loadPeopleEmployee(refreshDirectory = true, createdRecord = true) { identityId, organizationId ->
            val operationId = UUID.nameUUIDFromBytes(draft.operationSeed(identityId, organizationId).encodeToByteArray()).toString()
            client.create(
                request = draft.request(operationId, organizationId),
                installationId = hiltechApplication.installationId,
            ).employee.also { check(draft.matches(it, organizationId)) { "Employee receipt scope mismatch" } }
        }
    }

    private fun loadPeopleEmployee(
        refreshDirectory: Boolean = false,
        keepSelection: Boolean = false,
        expectedEmployeeId: String? = null,
        createdRecord: Boolean = false,
        command: suspend (String, String) -> EmployeeDetailDto,
    ) {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val people = signed.people ?: return
        if (people.loading || people.directory?.canManagePeople != true) return
        val peopleScope = signed.peopleScope() ?: return
        val expectedSessionScope = activePlanningSessionScope() ?: return
        val (identityId, organizationId) = peopleScope
        val requestSequence = ++peopleRequestSequence
        shellState = signed.copy(people = people.copy(
            loading = true,
            errorMessage = null,
            selectedEmployee = people.selectedEmployee.takeIf { keepSelection },
            lastCreatedEmployeeId = null,
            selectedWorkforceAssignment = null,
            selectedWorkforceHistory = null,
            selectedOffboarding = people.selectedOffboarding.takeIf { keepSelection },
        ))
        scope.launch {
            val result = runCatching { command(identityId, organizationId) }
            val employee = result.getOrNull()?.takeIf {
                it.organizationId == organizationId && (expectedEmployeeId == null || it.employeeId == expectedEmployeeId)
            }
            val responseMismatch = result.isSuccess && employee == null
            val assignment = employee?.let {
                runCatching {
                    hiltechApplication.workforceAssignmentApi.currentForEmployee(it.employeeId, hiltechApplication.installationId)
                }.getOrNull()?.takeIf { row -> row.organizationId == organizationId && row.employeeId == it.employeeId }
            }
            val history = employee?.let {
                runCatching { hiltechApplication.workforceAssignmentApi.history(it.employeeId, hiltechApplication.installationId) }
                    .getOrNull()?.takeIf { history ->
                        history.items.all { row -> row.organizationId == organizationId && row.employeeId == it.employeeId }
                    }
            }
            val offboarding = employee?.let {
                try {
                    val client = OffboardingApiClient(hiltechApplication.productApiForSession {
                        activePlanningSessionScope() == expectedSessionScope
                    })
                    client.read(it.employeeId, hiltechApplication.installationId).takeIf { case ->
                        case.employeeId == it.employeeId && case.organizationId == organizationId
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
            val structure = if (employee != null && keepSelection) {
                runCatching {
                    hiltechApplication.workforceAssignmentApi.structure(organizationId, hiltechApplication.installationId)
                }.getOrNull()
            } else null
            val refreshedDirectory = if (refreshDirectory && result.isSuccess) {
                runCatching {
                    hiltechApplication.peopleApi.directory(organizationId, hiltechApplication.installationId)
                }
            } else null
            if (activePlanningSessionScope() != expectedSessionScope) return@launch
            updatePeople(peopleScope, requestSequence) { current ->
                val directory = if (refreshedDirectory == null) current.directory else refreshedDirectory.getOrNull()
                val transientRefresh = keepSelection && result.exceptionOrNull()?.let {
                    com.hiltech.shared.core.people.canRetainEmployeeAfterRefreshFailure(it)
                } == true
                val retainedEmployee = current.selectedEmployee?.takeIf {
                    transientRefresh && it.employeeId == people.selectedEmployee?.employeeId &&
                        it.organizationId == organizationId
                }
                current.copy(
                    loading = false,
                    directory = directory,
                    selectedEmployee = (employee ?: retainedEmployee).takeIf { directory?.canManagePeople == true },
                    lastCreatedEmployeeId = employee?.employeeId?.takeIf { createdRecord && directory?.canManagePeople == true },
                    selectedWorkforceAssignment = assignment.takeIf { directory?.canManagePeople == true },
                    selectedWorkforceHistory = history.takeIf { directory?.canManagePeople == true },
                    selectedOffboarding = offboarding.takeIf { directory?.canManagePeople == true },
                    workforceStructure = (structure ?: current.workforceStructure).takeIf { directory?.canManagePeople == true },
                    errorMessage = if (responseMismatch) "Employee details could not be verified. Refresh the record."
                        else result.exceptionOrNull()?.let { it.message ?: "Employee details are unavailable." }
                            ?: refreshedDirectory?.exceptionOrNull()?.let { "Refresh People to load the current employee directory." },
                )
            }
        }
    }

    private fun changeWorkforceAssignment(
        employeeId: String,
        assignmentId: String,
        baseVersion: Long,
        teamId: String?,
        roleCode: String,
        roleLabel: String?,
        reportsToEmployeeId: String?,
    ) {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val employee = signed.people?.selectedEmployee?.takeIf { it.employeeId == employeeId } ?: return
        val current = signed.people?.selectedWorkforceAssignment ?: return
        if (current.assignmentId != assignmentId || current.version != baseVersion) return

        loadPeopleEmployee(refreshDirectory = true, keepSelection = true) { identityId, organizationId ->
            val fields = listOf(
                "android-workforce-change", identityId, organizationId, employeeId, assignmentId,
                baseVersion.toString(), teamId, roleCode, roleLabel, reportsToEmployeeId,
            ).joinToString("") { value -> value?.let { "${it.length}:$it" } ?: "-1:" }
            hiltechApplication.workforceAssignmentApi.change(
                employeeId = employeeId,
                request = ChangeWorkforceAssignmentRequestDto(
                    operationId = UUID.nameUUIDFromBytes(fields.encodeToByteArray()).toString(),
                    currentAssignmentId = assignmentId,
                    baseAssignmentVersion = baseVersion,
                    teamId = teamId,
                    roleCode = roleCode,
                    roleLabel = roleLabel,
                    reportsToEmployeeId = reportsToEmployeeId,
                ),
                installationId = hiltechApplication.installationId,
            )
            runCatching {
                hiltechApplication.peopleApi.detail(employeeId, hiltechApplication.installationId)
            }.getOrDefault(employee)
        }
    }

    private fun startOffboarding(
        employeeId: String, version: Long, lastWorkingDate: String, reason: String, note: String?,
    ) {
        val employee = (shellState as? HiltechShellState.SignedIn)?.people?.selectedEmployee ?: return
        if (employee.employeeId != employeeId || employee.version != version) return
        commandOffboarding(null, null, listOf("start", version.toString(), lastWorkingDate, reason, note)) { client, operation, device ->
            client.start(employeeId,
                StartEmployeeOffboardingRequestDto(operation, version, lastWorkingDate, reason, note), device).offboarding
        }
    }

    private fun revokeOffboardingAccess(caseId: String, version: Long) {
        commandOffboarding(caseId, version, listOf("revoke", version.toString())) { client, operation, device ->
            client.revokeAccess(caseId, RevokeEmployeeOffboardingAccessRequestDto(operation, version), device).offboarding
        }
    }

    private fun resolveOffboardingClearance(
        caseId: String, version: Long, type: String, resolution: String, reason: String?,
    ) {
        commandOffboarding(caseId, version, listOf("clearance", version.toString(), type, resolution, reason)) { client, operation, device ->
            val request = ResolveOffboardingClearanceRequestDto(operation, version, resolution, reason)
            val receipt = if (type == "HR") client.resolveHr(caseId, request, device)
                else client.resolveExternal(caseId, type, request, device)
            receipt.offboarding
        }
    }

    private fun completeOffboarding(caseId: String, version: Long, employeeVersion: Long, employmentVersion: Long) {
        commandOffboarding(caseId, version, listOf("complete", version.toString(), employeeVersion.toString(),
            employmentVersion.toString())) { client, operation, device ->
            client.complete(caseId, CompleteEmployeeOffboardingRequestDto(operation, version, employeeVersion, employmentVersion),
                device).offboarding
        }
    }

    private fun commandOffboarding(
        caseId: String?, caseVersion: Long?, fields: List<String?>,
        send: suspend (OffboardingApiClient, String, String) -> OffboardingCaseDto,
    ) {
        val signed = shellState as? HiltechShellState.SignedIn ?: return
        val people = signed.people ?: return
        val employee = people.selectedEmployee ?: return
        if (caseId != null) {
            val current = people.selectedOffboarding ?: return
            if (current.caseId != caseId || current.caseVersion != caseVersion || current.employeeId != employee.employeeId) return
        }
        val expectedSession = activePlanningSessionScope() ?: return
        val client = OffboardingApiClient(hiltechApplication.productApiForSession {
            activePlanningSessionScope() == expectedSession
        })
        loadPeopleEmployee(refreshDirectory = true, keepSelection = true, expectedEmployeeId = employee.employeeId) { identityId, organizationId ->
            val seed = (listOf("hiltech:android-offboarding", identityId, organizationId, employee.employeeId, caseId) + fields)
                .joinToString("") { value -> value?.let { "${it.length}:$it" } ?: "-1:" }
            val operation = UUID.nameUUIDFromBytes(seed.encodeToByteArray()).toString()
            val device = hiltechApplication.installationId
            val receipt = send(client, operation, device)
            check(receipt.organizationId == organizationId && receipt.employeeId == employee.employeeId &&
                (caseId == null || receipt.caseId == caseId)) { "Offboarding receipt scope mismatch" }
            hiltechApplication.peopleApi.detail(employee.employeeId, device)
        }
    }

    private fun refreshOnboarding() {
        val signed =
            shellState as?
                HiltechShellState.SignedIn
                ?: return
        val organizationId =
            signed.identity.organizations
                .firstOrNull {
                    it.primary
                }
                ?.organizationId
                ?: signed.identity
                    .organizations
                    .firstOrNull()
                    ?.organizationId
                ?: return

        shellState =
            signed.copy(
                onboarding =
                    (signed.onboarding
                        ?: HiltechOnboardingState())
                        .copy(
                            loading = true,
                            errorMessage = null,
                        ),
            )

        scope.launch {
            val onboardingResult =
                runCatching {
                    hiltechApplication
                        .onboardingApi
                        .own(
                            organizationId =
                                organizationId,
                            installationId =
                                hiltechApplication
                                    .installationId,
                        )
                }
            val documentsResult =
                runCatching {
                    hiltechApplication
                        .hrDocumentsApi
                        .ownDocuments(
                            organizationId =
                                organizationId,
                            installationId =
                                hiltechApplication
                                    .installationId,
                        )
                }
            val certificationsResult =
                runCatching {
                    hiltechApplication
                        .hrDocumentsApi
                        .ownCertifications(
                            organizationId =
                                organizationId,
                            installationId =
                                hiltechApplication
                                    .installationId,
                        )
                }

            val current =
                shellState as?
                    HiltechShellState.SignedIn
            if (
                current != null &&
                current.identity.identityId ==
                    signed.identity.identityId
            ) {
                val onboardingFailure =
                    onboardingResult
                        .exceptionOrNull()
                val onboardingMessage =
                    when {
                        onboardingFailure ==
                            null -> null
                        onboardingFailure is
                            HiltechApiException &&
                            onboardingFailure.code ==
                            "ONBOARDING_CASE_NOT_FOUND" ->
                            null
                        onboardingFailure is
                            HiltechApiException &&
                            onboardingFailure.code ==
                            "OWN_EMPLOYEE_NOT_FOUND" ->
                            null
                        else ->
                            onboardingFailure
                                ?.message
                                ?: "Onboarding could not be loaded."
                    }

                shellState =
                    current.copy(
                        onboarding =
                            HiltechOnboardingState(
                                ownCase =
                                    onboardingResult
                                        .getOrNull(),
                                ownDocuments =
                                    documentsResult
                                        .getOrNull(),
                                ownCertifications =
                                    certificationsResult
                                        .getOrNull(),
                                selectedEmployeeCase =
                                    current.onboarding
                                        ?.selectedEmployeeCase,
                                errorMessage =
                                    onboardingMessage,
                            ),
                    )
            }
        }
    }

    private fun startReauthentication() {
        shellState =
            HiltechShellState.Working(
                "Confirm your HILTECH identity in the browser…",
            )

        scope.launch {
            runCatching {
                identityRuntime.beginSignIn(
                    forceReauthentication = true,
                )
            }.onSuccess { authorizationUrl ->
                startActivity(
                    identityRuntime.browserIntent(
                        authorizationUrl,
                    ),
                )
                shellState =
                    HiltechShellState.Working(
                        "Complete re-authentication in your browser…",
                    )
            }.onFailure(::showFailure)
        }
    }

    private fun revokeSession(
        sessionId: String,
    ) {
        val signed =
            shellState as? HiltechShellState.SignedIn
                ?: return

        scope.launch {
            runCatching {
                identityRuntime.revokeSession(
                    sessionId,
                )
                identityRuntime.loadSecuritySnapshot()
            }.onSuccess { security ->
                shellState =
                    signed.copy(
                        security = security,
                    )
            }.onFailure(::showFailure)
        }
    }

    private fun revokeDevice(
        deviceId: String,
    ) {
        val signed =
            shellState as? HiltechShellState.SignedIn
                ?: return

        scope.launch {
            runCatching {
                identityRuntime.revokeDevice(
                    deviceId,
                )
                identityRuntime.loadSecuritySnapshot()
            }.onSuccess { security ->
                shellState =
                    signed.copy(
                        security = security,
                    )
            }.onFailure(::showFailure)
        }
    }

    private fun signOut() {
        supportNoteContinuity.clear()
        personalIssuedStockSequence++
        val actor = when (val state = shellState) {
            is HiltechShellState.SignedIn -> state.identity.identityId
            is HiltechShellState.OfflineFieldReadOnly -> state.identityId
            else -> null
        }
        shellState = HiltechShellState.Working("Signing out…")
        scope.launch {
            runCatching { identityRuntime.logout() }
            if (actor != null) {
                runCatching { hiltechApplication.fieldOfflineReadCache.clearIdentity(actor) }
            }
            shellState = HiltechShellState.SignedOut
        }
    }

    private fun showFailure(
        failure: Throwable,
    ) {
        shellState =
            when {
                AndroidIdentityRuntime
                    .isAccessDenied(failure) -> {
                    val api =
                        failure as IdentityApiException
                    HiltechShellState.AccessDenied(
                        code = api.code,
                        message =
                            api.message
                                ?: "HILTECH access is unavailable.",
                    )
                }

                failure is IdentityApiException ->
                    HiltechShellState.Failure(
                        code = failure.code,
                        message =
                            failure.message
                                ?: "HILTECH security request failed.",
                    )

                failure is NativeOidcException ->
                    HiltechShellState.Failure(
                        code = failure.code,
                        message =
                            failure.message
                                ?: "HILTECH sign-in failed.",
                    )

                else ->
                    HiltechShellState.Failure(
                        code = "IDENTITY_RUNTIME_FAILURE",
                        message =
                            failure.message
                                ?: "HILTECH identity runtime failed.",
                    )
            }
    }
}
