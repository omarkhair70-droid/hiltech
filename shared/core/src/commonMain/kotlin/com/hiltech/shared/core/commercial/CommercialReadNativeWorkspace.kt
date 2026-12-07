package com.hiltech.shared.core.commercial

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.hiltech.shared.core.CommercialDealAction
import com.hiltech.shared.core.design.hiltechText
import com.hiltech.shared.core.design.HiltechRecordChoice
import kotlinx.coroutines.launch
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.CommercialDealWorkspaceSection
import com.hiltech.shared.core.CommercialDealWorkspaceState
import com.hiltech.shared.core.CommercialOpportunityTile
import com.hiltech.shared.core.CommercialWorkbenchSection
import com.hiltech.shared.core.CommercialWorkbenchState
import com.hiltech.shared.core.NativeOperationalWorkspace
import com.hiltech.shared.core.finance.FinanceProjectChoiceDto
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient
import com.hiltech.shared.core.finance.ProjectFinanceEntry
import com.hiltech.shared.core.finance.ProjectFinancePane
import com.hiltech.shared.core.finance.ProjectFinanceSources
import kotlinx.coroutines.CancellationException

/**
 * Phase 10 native workbench. Capabilities come from current company authority;
 * every mutation is still independently authorized by the server.
 */
@OptIn(ExperimentalEncodingApi::class)
fun commercialReadNativeWorkspace(
    client: CommercialApiClient,
    identityId: String,
    organizationId: String,
    installationId: String,
    newOperationId: (() -> String)? = null,
    exportPdf: (suspend (String, ByteArray) -> Boolean)? = null,
    pickLogo: (suspend () -> ByteArray?)? = null,
    projectFinance: FinanceProjectSourceApiClient? = null,
    onReauthenticate: () -> Unit = {},
): NativeOperationalWorkspace = NativeOperationalWorkspace(
    id = "commercial-read",
    label = "المبيعات والمناقصات",
    canReadSource = {
        client.opportunities(organizationId, installationId)
        true
    },
    hostOwnsScroll = false,
    content = { _ ->
        val jobs = rememberCoroutineScope()
        val focus = LocalFocusManager.current
        val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
        val coordinator = remember(client, installationId) { CommercialDealCoordinator(client, installationId) }
        var capabilities by remember(identityId, organizationId, installationId) { mutableStateOf<CommercialCapabilitiesDto?>(null) }
        var metaAvailable by remember(identityId,organizationId,installationId) { mutableStateOf(false) }
        var metaPendingId by remember(identityId,organizationId,installationId) { mutableStateOf<String?>(null) }
        var metaPending by remember(identityId,organizationId,installationId) { mutableStateOf<CommercialMetaPendingDto?>(null) }
        var whatsappConnection by remember(identityId, organizationId, installationId) { mutableStateOf<CommercialWhatsappConnectionDto?>(null) }
        var oauthStatus by remember(identityId,organizationId,installationId) { mutableStateOf<CommercialOAuthStatusDto?>(null) }
        var oauthPendingId by remember(identityId,organizationId,installationId) { mutableStateOf<String?>(null) }
        var oauthPending by remember(identityId,organizationId,installationId) { mutableStateOf<CommercialOAuthPendingDto?>(null) }
        var mailConnection by remember(identityId, organizationId, installationId) { mutableStateOf<CommercialMailConnectionDto?>(null) }
        var settings by remember(identityId, organizationId, installationId) { mutableStateOf<CommercialDocumentSettingsDto?>(null) }
        var showSettings by remember(identityId, organizationId, installationId) { mutableStateOf(false) }
        var clients by remember(identityId, organizationId, installationId) { mutableStateOf<List<CommercialClientRefDto>>(emptyList()) }
        var costs by remember(identityId, organizationId, installationId) { mutableStateOf<List<CommercialPrivateCostLineDto>>(emptyList()) }
        var summaries by remember(identityId, organizationId, installationId) { mutableStateOf<List<CommercialPrivateCostSummaryDto>>(emptyList()) }
        var saving by remember(identityId, organizationId, installationId) { mutableStateOf(false) }
        val retryIds = remember(identityId, organizationId, installationId) { mutableMapOf<Any, String>() }
        var customerQuote by remember(identityId, organizationId, installationId) { mutableStateOf<ClientQuoteDto?>(null) }
        var dispatchHistory by remember(identityId, organizationId, installationId) { mutableStateOf<List<CommercialQuoteDispatchDto>>(emptyList()) }
        var emailHistory by remember(identityId, organizationId, installationId) { mutableStateOf<List<CommercialQuoteEmailStatusDto>>(emptyList()) }
        var whatsappHistory by remember(identityId, organizationId, installationId) { mutableStateOf<List<CommercialWhatsappStatusDto>>(emptyList()) }
        var historyUnavailable by remember(identityId,organizationId,installationId) { mutableStateOf(false) }
        var deliveryCapabilities by remember(identityId,organizationId,installationId) { mutableStateOf<CommercialDeliveryCapabilitiesDto?>(null) }
        var quoteBusy by remember(identityId, organizationId, installationId) { mutableStateOf(false) }
        var feedback by remember(identityId, organizationId, installationId) { mutableStateOf<String?>(null) }
        var items by remember(identityId, organizationId, installationId) {
            mutableStateOf<List<CommercialOpportunityDto>>(emptyList())
        }
        var selectedId by remember(identityId, organizationId, installationId) {
            mutableStateOf<String?>(null)
        }
        var detail by remember(identityId, organizationId, installationId) {
            mutableStateOf<CommercialDealDetailDto?>(null)
        }
        val renewalProject = detail?.let { signedRenewalProject(it, selectedId) }
        var openFinance by remember(projectFinance, identityId, organizationId, installationId, selectedId, renewalProject?.id) {
            mutableStateOf(false)
        }
        var refreshVersion by remember(identityId, organizationId, installationId) {
            mutableIntStateOf(0)
        }
        var listLoading by remember(identityId, organizationId, installationId) {
            mutableStateOf(true)
        }
        var detailLoading by remember(identityId, organizationId, installationId) {
            mutableStateOf(false)
        }
        var error by remember(identityId, organizationId, installationId) {
            mutableStateOf<String?>(null)
        }

        fun perform(key: Any, command: suspend (String) -> CommercialCommandResultDto) {
            val generator = newOperationId ?: return
            if (saving || listLoading || detailLoading || quoteBusy) return
            saving = true
            feedback = null
            jobs.launch {
                try {
                    val operation = retryIds.getOrPut(key) { generator() }
                    val result = command(operation)
                    retryIds.remove(key)
                    feedback = result.state
                    refreshVersion++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    feedback = "COMMAND_NOT_CONFIRMED"
                } finally {
                    saving = false
                }
            }
        }
        LaunchedEffect(client, identityId, organizationId, installationId, refreshVersion) {
            listLoading = true
            items = emptyList()
            capabilities = null
            settings = null
            mailConnection = null
            oauthStatus = null
            metaAvailable = false
            whatsappConnection = null
            clients = emptyList()
            detail = null
            error = null
            try {
                items = client.opportunities(organizationId, installationId)
                if (newOperationId != null) capabilities = client.capabilities(organizationId, installationId)
                if (capabilities?.canWrite == true) clients = client.clients(organizationId, installationId)
                if (capabilities?.canWrite == true || capabilities?.canRelease == true) settings = client.documentSettings(organizationId, installationId)
                if (capabilities?.canRelease == true) {
                    try { mailConnection = client.mailConnection(organizationId,installationId) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { mailConnection = null }
                    try { oauthStatus = client.oauthStatus(organizationId,installationId) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { oauthStatus = null }
                    try { metaAvailable = client.metaStatus(organizationId,installationId).available }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { metaAvailable = false }
                    try { whatsappConnection = client.whatsappConnection(organizationId,installationId) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { whatsappConnection = null }
                } else showSettings = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                selectedId = null
                error = "COMMERCIAL_SOURCE_DENIED_OR_UNAVAILABLE"
            } finally {
                listLoading = false
            }
        }

        LaunchedEffect(client, identityId, organizationId, installationId, selectedId, refreshVersion, items, capabilities) {
            val id = selectedId ?: return@LaunchedEffect
            detailLoading = true
            detail = null
            customerQuote = null
            deliveryCapabilities = null
            historyUnavailable = false
            dispatchHistory = emptyList()
            emailHistory = emptyList()
            whatsappHistory = emptyList()
            costs = emptyList()
            summaries = emptyList()
            try {
                detail = client.detail(id, installationId)
                    .takeIf { it.opportunity.id == id }
                if (detail == null) error = "COMMERCIAL_DETAIL_SCOPE_CHANGED"
                else if (capabilities?.canCost == true) {
                    costs = coordinator.loadPrivateCosting(id)
                    summaries = coordinator.loadPrivateCostSummary(id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "COMMERCIAL_DETAIL_DENIED_OR_UNAVAILABLE"
            } finally {
                detailLoading = false
            }
        }

        val canWrite = !saving && capabilities?.canWrite == true
        val canRelease = !saving && capabilities?.canRelease == true
        val canAward = !saving && capabilities?.canAward == true
        val message = feedback?.let { if (it in setOf("MAIL_CONNECTED","WHATSAPP_CONNECTED")) hiltechText("تم حفظ الاتصال بعد التحقق.", "Connection saved after verification.") else if (it in setOf("MAIL_DISCONNECTED","WHATSAPP_DISCONNECTED")) hiltechText("تم فصل الاتصال المحفوظ.", "Saved connection removed.") else if (it in setOf("MAIL_CONNECTION_NOT_CONFIRMED","WHATSAPP_CONNECTION_NOT_CONFIRMED","MAIL_DISCONNECT_NOT_CONFIRMED","WHATSAPP_DISCONNECT_NOT_CONFIRMED")) hiltechText("لم يتم تأكيد تغيير الاتصال. تحقق من الإعدادات.", "Connection change not confirmed. Check settings.") else if (it == "COMMAND_NOT_CONFIRMED") hiltechText("لم يتم تأكيد العملية. أعد المحاولة بنفس البيانات.", "Action not confirmed. Retry with the same values.") else if (it == "PDF_EXPORT_HANDOFF") hiltechText("تم تسليم ملف PDF لنافذة الحفظ أو المشاركة. لم يُسجّل إرسال تلقائي.", "PDF handed to save/share. No automatic dispatch was recorded.") else hiltechText("حالة العملية: ", "Operation state: ") + it }
        val documentSettings = settings
        if (showSettings && capabilities?.canRelease == true && documentSettings != null) {
            Column(Modifier.fillMaxSize()) {
                message?.let { Text(it) }
                CommercialSettingsPanel(documentSettings, saving, pickLogo,
                    onSave = { profile -> perform(listOf("settings",documentSettings.version,profile)) { id ->
                        client.saveDocumentSettings(SaveCommercialDocumentSettingsDto(id,organizationId,documentSettings.version,profile),installationId)
                    } }, onBack = { showSettings = false },
                    mail = mailConnection,
                    oauth = oauthStatus,
                    pendingOAuth = oauthPending,
                    oauthStarted = oauthPendingId != null,
                    onStartOAuth = { provider ->
                        if (!saving && capabilities?.canRelease == true && oauthStatus?.providers?.contains(provider) == true) {
                            saving = true; oauthPending = null; oauthPendingId = null
                            jobs.launch {
                                try {
                                    val started = client.oauthStart(CommercialOAuthStartRequestDto(organizationId,provider),installationId)
                                    val expected = if(provider == "GOOGLE") "https://accounts.google.com/" else "https://login.microsoftonline.com/"
                                    require(started.authorizationUrl.startsWith(expected))
                                    oauthPendingId = started.id
                                    uriHandler.openUri(started.authorizationUrl)
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "MAIL_CONNECTION_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    },
                    onCheckOAuth = {
                        val id = oauthPendingId
                        if (!saving && id != null && capabilities?.canRelease == true) {
                            saving = true
                            jobs.launch {
                                try { oauthPending = client.oauthPending(organizationId,id,installationId) }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "MAIL_CONNECTION_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    },
                    onFinishOAuth = {
                        val id = oauthPendingId
                        if (!saving && id != null && oauthPending?.status == "READY" && capabilities?.canRelease == true) {
                            saving = true
                            jobs.launch {
                                try {
                                    oauthStatus = client.oauthFinish(CommercialOAuthFinishRequestDto(organizationId,id),installationId)
                                    oauthPendingId = null; oauthPending = null; feedback = "MAIL_CONNECTED"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "MAIL_CONNECTION_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    },
                    onDisconnectOAuth = {
                        val connection = oauthStatus
                        if (!saving && connection?.email != null && capabilities?.canRelease == true) {
                            saving = true
                            jobs.launch {
                                try {
                                    oauthStatus = client.oauthDisconnect(CommercialOAuthDisconnectRequestDto(organizationId,connection.version),installationId)
                                    oauthPendingId = null; oauthPending = null; feedback = "MAIL_DISCONNECTED"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "MAIL_DISCONNECT_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    },
                    onConnectMail = { host,username,secret ->
                        val connection = mailConnection
                        if (!saving && capabilities?.canRelease == true && connection?.setupAvailable == true) {
                            saving = true
                            jobs.launch {
                                try {
                                    mailConnection = client.connectMail(ConnectCommercialMailDto(organizationId,host,username,secret,connection.version),installationId)
                                    feedback = "MAIL_CONNECTED"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "MAIL_CONNECTION_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    },
                    whatsapp = whatsappConnection,
                    metaAvailable = metaAvailable,
                    metaStarted = metaPendingId != null,
                    metaPending = metaPending,
                    onStartMeta = { template,language ->
                        if(!saving && metaAvailable && capabilities?.canRelease == true) {
                            saving=true;metaPendingId=null;metaPending=null
                            jobs.launch {
                                try {
                                    val started=client.metaStart(CommercialMetaStartRequestDto(organizationId,template,language),installationId)
                                    require(started.url.startsWith("https://") && started.url.contains("/v1/commercial/meta/launch#"))
                                    metaPendingId=started.id
                                    uriHandler.openUri(started.url)
                                } catch(e:CancellationException) { throw e }
                                catch(_:Exception) { feedback="WHATSAPP_CONNECTION_NOT_CONFIRMED" }
                                finally { saving=false }
                            }
                        }
                    },
                    onCheckMeta = {
                        val id=metaPendingId
                        if(!saving && id!=null && capabilities?.canRelease == true) {
                            saving=true
                            jobs.launch {
                                try { metaPending=client.metaPending(organizationId,id,installationId) }
                                catch(e:CancellationException) { throw e }
                                catch(_:Exception) { feedback="WHATSAPP_CONNECTION_NOT_CONFIRMED" }
                                finally { saving=false }
                            }
                        }
                    },
                    onFinishMeta = {
                        val id=metaPendingId
                        if(!saving && id!=null && metaPending?.status=="READY" && capabilities?.canRelease == true) {
                            saving=true
                            jobs.launch {
                                try {
                                    whatsappConnection=client.metaFinish(CommercialMetaFinishRequestDto(organizationId,id),installationId)
                                    metaPendingId=null;metaPending=null;feedback="WHATSAPP_CONNECTED"
                                } catch(e:CancellationException) { throw e }
                                catch(_:Exception) { feedback="WHATSAPP_CONNECTION_NOT_CONFIRMED" }
                                finally { saving=false }
                            }
                        }
                    },
                    onConnectWhatsapp = { phoneId,token,template,language,apiVersion ->
                        val connection = whatsappConnection
                        if (!saving && capabilities?.canRelease == true && connection?.setupAvailable == true) {
                            saving = true
                            jobs.launch {
                                try {
                                    whatsappConnection = client.connectWhatsapp(ConnectCommercialWhatsappDto(organizationId,phoneId,token,template,language,apiVersion,connection.version),installationId)
                                    feedback = "WHATSAPP_CONNECTED"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "WHATSAPP_CONNECTION_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    },
                    onDisconnectWhatsapp = {
                        val connection = whatsappConnection
                        if (!saving && capabilities?.canRelease == true && connection?.configured == true) {
                            saving = true
                            jobs.launch {
                                try {
                                    whatsappConnection = client.disconnectWhatsapp(DisconnectCommercialWhatsappDto(organizationId,connection.version),installationId)
                                    feedback = "WHATSAPP_DISCONNECTED"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "WHATSAPP_DISCONNECT_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    },
                    onDisconnectMail = {
                        val connection = mailConnection
                        if (!saving && capabilities?.canRelease == true && connection?.configured == true) {
                            saving = true
                            jobs.launch {
                                try {
                                    mailConnection = client.disconnectMail(DisconnectCommercialMailDto(organizationId,connection.version),installationId)
                                    feedback = "MAIL_DISCONNECTED"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { feedback = "MAIL_DISCONNECT_NOT_CONFIRMED" }
                                finally { saving = false }
                            }
                        }
                    })
            }
        } else if (selectedId == null) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                message?.let { Text(it) }
                if (canRelease && settings != null) OutlinedButton(onClick = { showSettings = true }) { Text(hiltechText("إعدادات الشركة والمستندات","Company & document settings")) }
                CommercialWorkbenchSection(
                    state = CommercialWorkbenchState(
                        enabled = true,
                        loading = listLoading || saving,
                        canWrite = canWrite,
                        canRelease = canRelease,
                        opportunities = items.map { item ->
                            CommercialOpportunityTile(
                                id = item.id,
                                title = item.title,
                                state = item.state,
                                source = item.source,
                                clientOrganizationId = item.clientOrganizationId,
                                deadline = item.expectedDecisionDate,
                                clientDisplayName = item.clientDisplayName,
                            )
                        },
                        errorCode = error,
                        clientChoices = clients.map { HiltechRecordChoice(it.id, it.displayName, it.organizationCode) },
                    ),
                    onRefresh = { refreshVersion++ },
                    onSelect = { requested ->
                        if (!listLoading && items.any { it.id == requested }) {
                            selectedId = requested
                        }
                    },
                    onCreateClient = { legal, display ->
                        if (canWrite) perform(listOf("client", legal, display)) { id ->
                            client.createClient(CreateCommercialClientDto(id, organizationId, legal, display), installationId)
                        }
                    },
                    onCreate = { title, customer, source ->
                        if (canWrite) perform(listOf("create", title, customer, source)) { id ->
                            coordinator.createOpportunity(CreateCommercialOpportunityDto(id, organizationId, customer, title, source))
                        }
                    },
                    onPlanVisit = { opportunity, purpose, date ->
                        if (canWrite) perform(listOf("visit", opportunity, purpose, date)) { id ->
                            client.visit(opportunity, PlanCommercialVisitDto(id, date, purpose), installationId)
                        }
                    },
                    onRequestQuoteApproval = { quote -> if (canWrite) perform("approval:$quote") { client.requestApproval(quote, it, installationId) } },
                    onReleaseApprovedQuote = { quote -> if (canRelease) perform("release:$quote") { client.releaseApprovedQuote(quote, it, installationId) } },
                )
            }
        } else {
            val destination: (@Composable () -> Unit)? = if (openFinance && projectFinance != null && renewalProject != null) {
                {
                    ProjectFinanceSources(
                        projectFinance, organizationId, installationId, onReauthenticate,
                        initialProject = renewalProject, onBackToProject = { openFinance = false },
                        linkedBackLabel = hiltechText("الرجوع إلى فرصة التجديد", "Back to renewal opportunity"),
                    )
                }
            } else null
            ProjectFinancePane(destination) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    message?.let { Text(it) }
                    OutlinedButton(enabled = !saving, onClick = { selectedId = null; detail = null }) {
                        Text(hiltechText("الرجوع إلى الفرص", "Back to opportunities"))
                    }
                    if (projectFinance != null && renewalProject != null) {
                        ProjectFinanceEntry(
                            projectFinance, organizationId, installationId, renewalProject.id, identityId,
                            label = hiltechText("فتح السجل المالي لمشروع التجديد", "Open renewal project finance"),
                            enabled = !saving && !detailLoading && !quoteBusy, signIn = onReauthenticate,
                            open = { focus.clearFocus(force = true); openFinance = true },
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CommercialDealWorkspaceSection(
                            state = CommercialDealWorkspaceState(
                                enabled = true,
                                loading = detailLoading || saving,
                                canWrite = canWrite,
                                canCost = capabilities?.canCost == true,
                                canRelease = canRelease,
                                canAward = canAward,
                                canCreateProject = canAward,
                                privateCostLines = costs,
                                privateCostSummaries = summaries,
                                deal = detail,
                                errorCode = error,
                                customerQuote = customerQuote,
                                quoteBusy = quoteBusy,
                                deliveryCapabilities = deliveryCapabilities,
                                historyUnavailable = historyUnavailable,
                                dispatchHistory = dispatchHistory,
                                emailHistory = emailHistory,
                                whatsappHistory = whatsappHistory,
                                defaultPaymentTerms = settings?.profile?.paymentTerms.orEmpty(),
                                defaultDeliveryTerms = settings?.profile?.deliveryTerms.orEmpty(),
                            ),
                            onOpenLinkedOpportunity = { requested ->
                                detail = null
                                selectedId = requested
                            },
                            onCreateRenewal = { contract, title, date ->
                                val opportunity = selectedId
                                if (canWrite && opportunity != null) perform(listOf("renew", opportunity, contract, title, date)) { id ->
                                    client.createServiceRenewal(opportunity, CreateCommercialServiceRenewalDto(id, contract, title, date), installationId)
                                }
                            },
                            onRefresh = { refreshVersion++ },
                            onAction = { action -> perform(action) { coordinator.dispatch(action, it) } },
                            onPreviewQuote = { quoteId ->
                                if (!quoteBusy && detail?.quotes?.any { it.id == quoteId && it.state == "RELEASED" } == true) {
                                    quoteBusy = true
                                    customerQuote = null
                                    deliveryCapabilities = null
                                    historyUnavailable = false
                                    dispatchHistory = emptyList()
                                    emailHistory = emptyList()
                                    whatsappHistory = emptyList()
                                    jobs.launch {
                                        try {
                                            val loaded = client.customerQuote(quoteId, installationId)
                                            suspend fun <T> optionalHistory(load: suspend () -> List<T>): List<T> = try { load() }
                                            catch (e: CancellationException) { throw e }
                                            catch (_: Exception) { historyUnavailable = true; emptyList() }
                                            val history = optionalHistory { client.dispatchHistory(quoteId, installationId) }
                                            val emails = optionalHistory { client.emailHistory(quoteId, installationId) }
                                            val whatsapp = optionalHistory { client.whatsappHistory(quoteId, installationId) }
                                            val channels = try { client.deliveryCapabilities(quoteId,installationId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                                            if (loaded.quoteId == quoteId && detail?.quotes?.any { it.id == quoteId && it.state == "RELEASED" } == true) {
                                                deliveryCapabilities = channels
                                                customerQuote = loaded
                                                dispatchHistory = history
                                                emailHistory = emails
                                                whatsappHistory = whatsapp
                                            }
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { error = "QUOTE_PREVIEW_UNAVAILABLE" }
                                        finally { quoteBusy = false }
                                    }
                                }
                            },
                            onSendWhatsapp = { quoteId, recipient ->
                                if (deliveryCapabilities?.whatsapp == true && (canWrite || canRelease) && !quoteBusy && customerQuote?.quoteId == quoteId && newOperationId != null) {
                                    quoteBusy = true
                                    jobs.launch {
                                        try {
                                            val key = listOf("whatsapp", quoteId, recipient.removePrefix("+"))
                                            val id = retryIds.getOrPut(key) { newOperationId() }
                                            val status = client.sendWhatsapp(quoteId,CommercialWhatsappDto(id,recipient,true),installationId)
                                            if (customerQuote?.quoteId == quoteId) {
                                                whatsappHistory = client.whatsappHistory(quoteId,installationId)
                                                feedback = status.state
                                            }
                                        } catch (e: CancellationException) { throw e }
                                        catch (_: Exception) { error = "WHATSAPP_UNAVAILABLE_OR_UNCONFIRMED" }
                                        finally { quoteBusy = false }
                                    }
                                }
                            },
                            onSendEmail = { quoteId, recipient ->
                                if (deliveryCapabilities?.email == true && (canWrite || canRelease) && !quoteBusy && customerQuote?.quoteId == quoteId && newOperationId != null) {
                                    quoteBusy = true
                                    jobs.launch {
                                        try {
                                            val key = listOf("email", quoteId, recipient)
                                            val id = retryIds.getOrPut(key) { newOperationId() }
                                            val status = client.sendEmail(quoteId, CommercialQuoteEmailDto(id, recipient), installationId)
                                            if (customerQuote?.quoteId == quoteId) {
                                                emailHistory = client.emailHistory(quoteId, installationId)
                                                feedback = status.state
                                            }
                                            // Retain the operation ID after ambiguous results to prevent blind repeats.
                                            if (status.state == "SMTP_ACCEPTED") retryIds.remove(key)
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { error = "QUOTE_EMAIL_UNAVAILABLE_OR_UNCONFIRMED" }
                                        finally { quoteBusy = false }
                                    }
                                }
                            },
                            onRecordDispatch = { quoteId, channel, recipient ->
                                if ((canWrite || canRelease) && customerQuote?.quoteId == quoteId) {
                                    perform(listOf("dispatch", quoteId, channel, recipient)) { operation ->
                                        client.recordDispatch(quoteId, RecordCommercialQuoteDispatchDto(operation, channel, recipient), installationId)
                                    }
                                }
                            },
                            onExportQuote = exportPdf?.let { exporter -> { quoteId: String ->
                                if (!quoteBusy && customerQuote?.quoteId == quoteId &&
                                    detail?.quotes?.any { it.id == quoteId && it.state == "RELEASED" } == true) {
                                    quoteBusy = true
                                    jobs.launch {
                                        try {
                                            val pdf = client.customerPdf(quoteId, installationId)
                                            val bytes = Base64.decode(pdf.base64)
                                            require(bytes.size > 5 && bytes.copyOfRange(0, 5).decodeToString() == "%PDF-")
                                            if (customerQuote?.quoteId == quoteId && detail?.quotes?.any { it.id == quoteId && it.state == "RELEASED" } == true) {
                                                if (exporter(pdf.filename, bytes)) feedback = "PDF_EXPORT_HANDOFF"
                                            }
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { error = "QUOTE_EXPORT_UNAVAILABLE" }
                                        finally { quoteBusy = false }
                                    }
                                }
                            } },
                        )
                    }
                }
            }
        }
    },
)


internal fun signedRenewalProject(deal: CommercialDealDetailDto, selectedId: String?): FinanceProjectChoiceDto? {
    if (deal.opportunity.id != selectedId || deal.opportunity.state != "AWARDED" || deal.renewedFrom.size != 1) return null
    val handoff = deal.handoff.singleOrNull() ?: return null
    val code = handoff.projectCode?.takeIf { it.isNotBlank() } ?: return null
    val name = handoff.projectName?.takeIf { it.isNotBlank() } ?: return null
    return if (handoff.contractState == "SIGNED") FinanceProjectChoiceDto(handoff.projectId, code, name) else null
}
