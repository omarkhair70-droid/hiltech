package com.hiltech.desktop.evidence

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.hiltech.shared.core.design.HiltechLanguage
import com.hiltech.shared.core.design.HiltechLanguageProvider
import com.hiltech.shared.core.design.HiltechOperationalTheme
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient
import com.hiltech.shared.core.finance.financeProjectSourcesWorkspace
import com.hiltech.shared.core.network.HiltechApiClient
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val organization = "11111111-1111-4111-8111-111111111111"
private const val project = "22222222-2222-4222-8222-222222222222"
private const val journal = "33333333-3333-4333-8333-333333333333"
private const val movement = "44444444-4444-4444-8444-444444444444"

@OptIn(ExperimentalComposeUiApi::class)
fun main() = runBlocking {
    val output = Path.of(System.getenv("HILTECH_PROJECT_FINANCE_EVIDENCE_DIR") ?: "build/reports/project-finance")
    Files.createDirectories(output)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val path = "/v1/finance/organizations/$organization"
    val canReadBilling = AtomicBoolean(true)
    val billingRequests = AtomicInteger(0)
    server.createContext("$path/project-source-choices") { call ->
        val body = """{"organizationId":"$organization","projects":[{"id":"$project","code":"HT-QA-04","name":"Site north / الموقع الشمالي"}],
            "offset":0,"hasMore":false}""".encodeToByteArray()
        call.responseHeaders.set("Content-Type", "application/json")
        call.sendResponseHeaders(200, body.size.toLong())
        call.responseBody.use { it.write(body) }
    }
    server.createContext("$path/projects/$project/source-events") { call ->
        val body = """{"organizationId":"$organization","projectId":"$project","records":[
            {"sourceKind":"STOCK_CONSUMPTION","sourceId":"$journal","currency":"EGP","originalAmount":"4825.00",
            "sourceRecordedAt":"2026-12-04T08:10:00Z","glRecognized":true,"observedBankAllocation":false,"reversed":false,
            "status":"GL_STOCK_COST_POSTED","journalId":"$journal","sourceRecordId":"$movement",
            "fiscalPeriodStart":"2026-12-01","fiscalPeriodEnd":"2026-12-31"}],
            "hasMore":false,"offset":0,"observedAt":"2026-12-04T11:00:00Z",
            "isAProfitAndLossStatement":false,"isBankReconciliation":false,"mixesDifferentCurrencies":false,"canReadBilling":${canReadBilling.get()},
            "postedContribution":[{"periodId":"55555555-5555-4555-8555-555555555555",
               "periodStart":"2026-12-01","periodEnd":"2026-12-31","currency":"EGP",
               "revenue":"12000.00","directCost":"4825.00","contribution":"7175.00","journalCount":2,"journalsNeedingReview":0}]}""".encodeToByteArray()
        call.responseHeaders.set("Content-Type", "application/json")
        call.sendResponseHeaders(200, body.size.toLong())
        call.responseBody.use { it.write(body) }
    }
    server.createContext("$path/projects/$project/billing") { call ->
        billingRequests.incrementAndGet()
        val body = """{"organizationId":"$organization","projectId":"$project","offset":0,
            "contractsHaveMore":false,"certificatesHaveMore":false,
            "contracts":[{"contractId":"$project","contractCode":"SERVICE-024","contractState":"SIGNED","currency":"EGP",
              "effectiveDate":"2026-12-01","endDate":"2027-12-01","priorContractCode":"SERVICE-023","priorEndDate":"2026-12-04",
              "renewalDates":"OVERLAP","awardedAmount":"45000.00","signedVariations":"1250.00","certifiedAmount":"8000.00",
              "invoiceCount":1,"issuedAmount":"8000.00","postedAmount":"8000.00","allocatedAmount":"3250.00",
              "outstandingAmount":"4750.00","invoiceExceptions":0}],
            "certificates":[{"id":"$journal","reference":"CERT-024","currency":"EGP","publishedOn":"2026-12-03",
              "grossValue":"8200.00","deduction":"200.00","tax":"0","billableAmount":"8000.00",
              "billingState":"RECEIVABLE_POSTED","invoiceNumber":"INV-024","issuedAmount":"8000.00",
              "journalId":"$movement","allocatedAmount":"3250.00","outstandingAmount":"4750.00"}]}""".encodeToByteArray()
        call.responseHeaders.set("Content-Type","application/json")
        call.sendResponseHeaders(200,body.size.toLong())
        call.responseBody.use { it.write(body) }
    }
    server.start()
    try {
        HttpClient().use { http ->
            val api = FinanceProjectSourceApiClient(
                HiltechApiClient(http, "http://127.0.0.1:${server.address.port}", { "synthetic" }, { "render" }),
            )
            val workspace = financeProjectSourcesWorkspace(api, organization, "project-finance-render") {}
            check(workspace.canReadSource())
            for (width in listOf(420, 1080)) {
                for (language in HiltechLanguage.entries) {
                    val scene = ImageComposeScene(width, 1280, coroutineContext = coroutineContext) {
                        HiltechLanguageProvider(language) {
                            HiltechOperationalTheme(dark = false) { workspace.content {} }
                        }
                    }
                    try {
                        scene.awaitNode("Site north / الموقع الشمالي", clickable = true)
                            .config[SemanticsActions.OnClick].action!!.invoke()
                        scene.awaitNode(language.text("مساهمة المشروع المرحّلة", "Posted project contribution"))
                        scene.awaitNode("7175.00")
                        val action = language.text("عرض المراجع", "View references")
                        scene.awaitNode(action, clickable = true).config[SemanticsActions.OnClick].action!!.invoke()
                        scene.awaitNode(journal)
                        val file = output.resolve("project-finance-${language.code}-$width.png")
                        scene.render().use { image ->
                            requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { png -> Files.write(file, png.bytes) }
                        }
                        scene.awaitNode(language.text("العقود والفوترة","Contracts and billing"),clickable=true)
                            .config[SemanticsActions.OnClick].action!!.invoke()
                        scene.awaitNode("SERVICE-024")
                        scene.awaitNode(language.text("مدد العقود متداخلة","Contract dates overlap"))
                        scene.awaitNode("4750.00 EGP")
                        scene.render().use { image ->
                            requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { png ->
                                Files.write(output.resolve("project-billing-${language.code}-$width.png"),png.bytes)
                            }
                        }
                        scene.awaitNode(language.text("الرجوع إلى السجلات المالية","Back to finance records"),clickable=true)
                            .config[SemanticsActions.OnClick].action!!.invoke()
                        scene.awaitNode("Site north / الموقع الشمالي")
                        scene.awaitNode("7175.00")
                    } finally {
                        scene.close()
                    }
                }
            }
            val beforeDenied = billingRequests.get()
            canReadBilling.set(false)
            val denied = ImageComposeScene(420, 1280, coroutineContext = coroutineContext) {
                HiltechLanguageProvider(HiltechLanguage.English) {
                    HiltechOperationalTheme(dark = false) { workspace.content {} }
                }
            }
            try {
                denied.awaitNode("Site north / الموقع الشمالي", clickable = true)
                    .config[SemanticsActions.OnClick].action!!.invoke()
                denied.awaitNode("Posted project contribution")
                check(denied.findNode("Contracts and billing", clickable = true) == null)
                check(beforeDenied == billingRequests.get())
            } finally {
                denied.close()
            }
        }
    } finally {
        server.stop(0)
    }
    println("HILTECH_PROJECT_FINANCE_RENDER_PASS")
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun ImageComposeScene.awaitNode(label: String, clickable: Boolean = false): SemanticsNode {
    repeat(40) {
        render().close()
        findNode(label, clickable)?.let { return it }
        delay(50)
    }
    error("Missing rendered text: $label")
}

@OptIn(ExperimentalComposeUiApi::class)
private fun ImageComposeScene.findNode(label: String, clickable: Boolean): SemanticsNode? {
    fun find(node: SemanticsNode): SemanticsNode? =
        node.takeIf {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true &&
                (!clickable || it.config.getOrNull(SemanticsActions.OnClick) != null)
        }
            ?: node.children.firstNotNullOfOrNull(::find)
    return semanticsOwners.firstNotNullOfOrNull { find(it.rootSemanticsNode) }
}
