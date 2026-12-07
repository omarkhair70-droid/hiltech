package com.hiltech.desktop.evidence

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.AnnotatedString
import com.hiltech.shared.core.CommercialDealWorkspaceSection
import com.hiltech.shared.core.CommercialDealWorkspaceState
import com.hiltech.shared.core.commercial.CommercialDealDetailDto
import com.hiltech.shared.core.commercial.CommercialOpportunityDetailDto
import com.hiltech.shared.core.commercial.CommercialRenewalLinkDto
import com.hiltech.shared.core.commercial.CommercialRenewalSourceDto
import com.hiltech.shared.core.commercial.CommercialApiClient
import com.hiltech.shared.core.commercial.commercialReadNativeWorkspace
import com.hiltech.shared.core.design.HiltechLanguage
import com.hiltech.shared.core.design.HiltechLanguageProvider
import com.hiltech.shared.core.design.HiltechOperationalTheme
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient
import com.hiltech.shared.core.network.HiltechApiClient
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.nio.file.Files
import java.nio.file.Path
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalComposeUiApi::class)
fun main() = runBlocking {
    val output = Path.of(System.getenv("HILTECH_COMMERCIAL_RENEWAL_EVIDENCE_DIR") ?: "build/reports/commercial-renewal")
    Files.createDirectories(output)
    for (width in listOf(420, 1080)) {
        for (language in HiltechLanguage.entries) {
            val arabic = language == HiltechLanguage.Arabic
            val title = if (arabic) "صيانة أنظمة الموقع" else "Site systems maintenance"
            val earlierTitle = if (arabic) "محاولة تجديد سابقة" else "Earlier renewal"
            val deal = CommercialDealDetailDto(
                opportunity = CommercialOpportunityDetailDto("source", title, "AWARDED", 4, "DIRECT", "client"),
                renewalSources = listOf(CommercialRenewalSourceDto("contract", "SV-041", "2027-02-28", true)),
                renewals = listOf(CommercialRenewalLinkDto("earlier", earlierTitle, "WITHDRAWN", "SV-041")),
            )
            var opened: String? = null
            var created: Triple<String, String, String?>? = null
            val scene = ImageComposeScene(width, 980, coroutineContext = coroutineContext) {
                HiltechLanguageProvider(language) {
                    HiltechOperationalTheme(dark = false) {
                        Surface(Modifier.fillMaxSize().padding(16.dp)) {
                            CommercialDealWorkspaceSection(
                                state = CommercialDealWorkspaceState(enabled = true, canWrite = true, deal = deal),
                                onRefresh = {},
                                onAction = { error("Unexpected commercial command") },
                                onOpenLinkedOpportunity = { opened = it },
                                onCreateRenewal = { contract, name, date -> created = Triple(contract, name, date) },
                            )
                        }
                    }
                }
            }
            try {
                scene.render().close()
                scene.node(if (arabic) "العقود" else "Contracts").config[SemanticsActions.OnClick].action!!.invoke()
                scene.render().close()
                scene.node(earlierTitle).config[SemanticsActions.OnClick].action!!.invoke()
                check(opened == "earlier")
                scene.node(if (arabic) "فتح فرصة تجديد" else "Start a renewal").config[SemanticsActions.OnClick].action!!.invoke()
                scene.render().close()
                scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                    .config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(title))
                val path = output.resolve("renewal-${language.code}-$width.png")
                scene.render().use { image ->
                    requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { png -> Files.write(path, png.bytes) }
                }
                check(Files.size(path) > 0)
                scene.node(if (arabic) "حفظ فرصة التجديد" else "Create renewal opportunity")
                    .config[SemanticsActions.OnClick].action!!.invoke()
                check(created == Triple("contract", title, null))
            } finally {
                scene.close()
            }
        }
    }
    println("HILTECH_COMMERCIAL_RENEWAL_RENDER_PASS")
    verifyProjectFinanceHandoff(output)
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun verifyProjectFinanceHandoff(output: Path) {
    val org = "11111111-1111-4111-8111-111111111111"
    val project = "22222222-2222-4222-8222-222222222222"
    val opportunity = "33333333-3333-4333-8333-333333333333"
    val projectTitle = "Renewed site systems"
    val opportunityTitle = "Service contract renewal"
    val access = AtomicInteger()
    val financeReads = AtomicInteger()
    val parentReads = AtomicInteger()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/") { request ->
        val path = request.requestURI.path
        val (status, body) = when (path) {
            "/v1/commercial/opportunities" -> 200 to """[{"id":"$opportunity","title":"$opportunityTitle","source":"DIRECT","state":"AWARDED","client_organization_id":"$org"}]"""
            "/v1/commercial/opportunities/$opportunity" -> {
                parentReads.incrementAndGet()
                200 to """{
                    "opportunity":{"id":"$opportunity","title":"$opportunityTitle","version":1,"source":"DIRECT","state":"AWARDED","client_organization_id":"$org"},
                    "handoff":[{"project_id":"$project","quote_version_id":"quote","contract_id":"contract","client_po_id":"po","project_code":"SYN-R-041","project_name":"$projectTitle","contract_state":"SIGNED"}],
                    "renewedFrom":[{"id":"earlier","title":"Earlier contract","state":"AWARDED","contract_code":"SV-040"}],
                    "renewalSources":[{"contract_id":"contract","contract_code":"SV-041","can_start":true}]
                }"""
            }
            "/v1/commercial/capabilities" -> 200 to """{"canWrite":true,"canCost":false,"canRelease":false,"canAward":false}"""
            "/v1/commercial/clients" -> 200 to "[]"
            "/v1/commercial/document-settings" -> 200 to """{"version":0,"profile":{}}"""
            "/v1/finance/organizations/$org/projects/$project/source-events" -> {
                financeReads.incrementAndGet()
                access.get() to """{"organizationId":"$org","projectId":"$project","records":[],"hasMore":false,
                    "observedAt":"2026-12-06T12:00:00Z","offset":0,"isAProfitAndLossStatement":false,
                    "isBankReconciliation":false,"mixesDifferentCurrencies":false}"""
            }
            else -> 404 to "{}"
        }
        val bytes = (if (status == 200) body else "{}").encodeToByteArray()
        request.responseHeaders.set("Content-Type", "application/json")
        request.sendResponseHeaders(status, bytes.size.toLong())
        request.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
        HttpClient().use { http ->
            val transport = HiltechApiClient(http, "http://127.0.0.1:${server.address.port}", { "fixture" }, { "renewal-render" })
            val commercial = CommercialApiClient(transport)
            val finance = FinanceProjectSourceApiClient(transport)
            val context = coroutineContext
            for ((language, width) in listOf(HiltechLanguage.Arabic to 420, HiltechLanguage.English to 1080)) {
                fun label(ar: String, en: String) = language.text(ar, en)
                val sourceLink = label("فتح السجل المالي لمشروع التجديد", "Open renewal project finance")
                val back = label("الرجوع إلى فرصة التجديد", "Back to renewal opportunity")
                val form = label("اسم فرصة التجديد", "Renewal opportunity title")
                val draft = "Follow-up draft"
                financeReads.set(0)
                parentReads.set(0)
                access.set(503)
                val workspace = commercialReadNativeWorkspace(
                    commercial, "fixture-actor", org, "fixture-installation", newOperationId = { opportunity },
                    projectFinance = finance,
                )
                val scene = ImageComposeScene(width, 1050, coroutineContext = context) {
                    HiltechLanguageProvider(language) {
                        HiltechOperationalTheme(dark = false) { workspace.content({}) }
                    }
                }
                try {
                    suspend fun until(description: String, condition: () -> Boolean) {
                        repeat(100) {
                            scene.render().close()
                            if (condition()) return
                            delay(20)
                        }
                        val text = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().asSequence() }
                            .map { it.text }.take(16).joinToString()
                        error("Missing ${language.code} $description (commercial=${parentReads.get()}, finance=${financeReads.get()}, visible=$text)")
                    }
                    fun has(value: String) = scene.nodes().any { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
                    }
                    suspend fun click(label: String) {
                        until(label) { runCatching { scene.node(label) }.isSuccess }
                        check(scene.node(label).config[SemanticsActions.OnClick].action!!.invoke())
                    }
                    fun field() = scene.nodes().firstOrNull { node ->
                        node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(form) == true &&
                            node.config.getOrNull(SemanticsActions.SetText) != null
                    }
                    click(opportunityTitle)
                    until("unavailable finance probe") { has(label("إعادة التحقق", "Check access again")) }
                    check(!has(sourceLink))
                    access.set(200)
                    click(label("إعادة التحقق", "Check access again"))
                    click(label("العقود", "Contracts"))
                    click(label("فتح فرصة تجديد", "Start a renewal"))
                    until("renewal draft") { field() != null }
                    check(field()!!.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(draft)))
                    click(sourceLink)
                    until("finance heading") { has(projectTitle) && has(back) }
                    check(!has(opportunityTitle) && field() == null)
                    until("loaded finance records") {
                        has(label("تحديث السجلات", "Refresh records"))
                    }
                    scene.render().use { image ->
                        requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { png ->
                            Files.write(output.resolve("renewal-finance-${language.code}-$width.png"), png.bytes)
                        }
                    }
                    val beforeBack = parentReads.get()
                    click(back)
                    until("retained draft") { field()?.config?.getOrNull(SemanticsProperties.EditableText)?.text == draft }
                    check(parentReads.get() == beforeBack)

                    access.set(403)
                    click(sourceLink)
                    until("permission changed on entry") {
                        has(label("المصدر غير متاح للصلاحية الحالية.", "The source is unavailable with your current access."))
                    }
                    check(!has(label("العقود والفوترة", "Contracts and billing")))
                    click(back)
                    until("draft after denied entry") { field()?.config?.getOrNull(SemanticsProperties.EditableText)?.text == draft }
                    click(label("الرجوع إلى الفرص", "Back to opportunities"))
                    val beforeDenied = financeReads.get()
                    click(opportunityTitle)
                    until("denied finance probe") { financeReads.get() > beforeDenied && has(label("العقود", "Contracts")) }
                    check(!has(sourceLink))
                    println("HILTECH_RENEWAL_FINANCE_HANDOFF_PASS ${language.code} $width")
                } finally {
                    scene.close()
                }
            }
        }
    } finally {
        server.stop(0)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun ImageComposeScene.node(label: String): SemanticsNode =
    nodes().first { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true &&
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
            !node.config.contains(SemanticsProperties.Disabled)
    }

@OptIn(ExperimentalComposeUiApi::class)
private fun ImageComposeScene.nodes(): Sequence<SemanticsNode> {
    fun descendants(node: SemanticsNode): Sequence<SemanticsNode> =
        sequenceOf(node) + node.children.asSequence().flatMap(::descendants)
    return semanticsOwners.asSequence().flatMap { descendants(it.rootSemanticsNode) }
}
