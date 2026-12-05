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
import com.hiltech.shared.core.finance.FinanceAccountingDeskApiClient
import com.hiltech.shared.core.finance.FinancePaymentPreflightApiClient
import com.hiltech.shared.core.finance.financeAccountingDeskWorkspace
import com.hiltech.shared.core.network.HiltechApiClient
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

@OptIn(ExperimentalComposeUiApi::class)
fun main() = runBlocking {
    val org = "11111111-1111-4111-8111-111111111111"
    val period = "22222222-2222-4222-8222-222222222222"
    val output = Path.of(System.getenv("HILTECH_FIXED_ASSET_EVIDENCE_DIR") ?: "build/reports/fixed-assets")
    Files.createDirectories(output)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    fun respond(route: String, json: String) = server.createContext("/v1/finance/organizations/$org$route") { exchange ->
        val body = json.encodeToByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    respond("/accounting-desk/periods","""{"organizationId":"$org","records":[
        {"id":"$period","dateStart":"2026-12-01","dateEnd":"2026-12-31","state":"OPEN"}],"hasMore":false}""")
    respond("/accounting-desk/exposure/AP","""{"organizationId":"$org","kind":"AP","asOfDate":"2026-12-04","offset":0,
        "hasMore":false,"totals":[],"records":[],"isBankBalance":false}""")
    respond("/fixed-asset-accounting","""{"canPrepare":false,"assets":[],"costSources":[],"accounts":[],"periods":[],"rows":[
        {"id":"33333333-3333-4333-8333-333333333333","assetCode":"HT-AS-24","assetName":"Workshop drill / مثقاب الورشة",
         "ownership":"COMPANY","action":"SALE_RETIREMENT","effectiveOn":"2026-12-04",
         "documentReference":"DISP-024","reason":"Sale confirmed by the approved disposal handoff.",
         "currency":"EGP","gross":"6000.00","accumulated":"4000.00","cost":"1500",
         "contra":"1510","expense":"5700","retirementExpense":"5790","state":"POSTED","canPost":false,
         "sale":{"journalId":"44444444-4444-4444-8444-444444444444","invoiceNumber":"SALE-024","currency":"EGP",
                 "netProceeds":"3000.00","receivable":"3420.00","allocated":"1200.00","outstanding":"2220.00"},
         "saleGainAccount":"7400","saleNetResult":"1000.00"},
        {"id":"55555555-5555-4555-8555-555555555555","assetCode":"HT-AS-25","assetName":"Test bench / منصة الاختبار",
         "ownership":"COMPANY","action":"CAPITALIZE","effectiveOn":"2026-12-03",
         "documentReference":"OPEN-AS-025","reason":"Balances allocated from the approved opening schedule.",
         "currency":"EGP","gross":"4500.00","accumulated":"500.00","openingContraLine":2,"openingAccumulated":"500.00",
         "source":"OPENING CUTOVER-2026 / 1","cost":"1500","contra":"1510","expense":"5700",
         "retirementExpense":"5790","state":"POSTED","canPost":false}]}""")
    server.start()
    try {
        HttpClient().use { http ->
            val api = HiltechApiClient(http, "http://127.0.0.1:${server.address.port}", { "synthetic" }, { "render" })
            val workspace = financeAccountingDeskWorkspace(FinanceAccountingDeskApiClient(api), "sample-reader", org,
                "fixture", ledgerEnabled = true, newOperationId = { UUID.randomUUID().toString() },
                supplierClaims = FinancePaymentPreflightApiClient(api))
            check(workspace.canReadSource())
            for (width in listOf(420,1080)) {
                for (language in HiltechLanguage.entries) {
                    val scene = ImageComposeScene(width,1500,coroutineContext=coroutineContext) {
                        HiltechLanguageProvider(language) {
                            HiltechOperationalTheme(dark=false) { workspace.content {} }
                        }
                    }
                    try {
                        val tab = language.text("الأصول الثابتة","Fixed assets")
                        scene.findRendered(tab,clickable=true).config[SemanticsActions.OnClick].action!!.invoke()
                        scene.findRendered(language.text("فاتورة بيع الأصل","Asset sale invoice"))
                        scene.findRendered("SALE-024")
                        scene.findRendered("2220.00 EGP")
                        scene.findRendered("1000.00 EGP")
                        scene.findRendered(language.text("مجمع إهلاك الافتتاح","Opening accumulated depreciation"))
                        val file = output.resolve("fixed-assets-${language.code}-$width.png")
                        scene.render().use { image ->
                            requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { Files.write(file,it.bytes) }
                        }
                    } finally {
                        scene.close()
                    }
                }
            }
        }
    } finally {
        server.stop(0)
    }
    println("HILTECH_FIXED_ASSET_RENDER_PASS")
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun ImageComposeScene.findRendered(label: String, clickable: Boolean = false): SemanticsNode {
    fun find(node: SemanticsNode): SemanticsNode? =
        node.takeIf {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true &&
                (!clickable || it.config.getOrNull(SemanticsActions.OnClick)!=null)
        } ?: node.children.firstNotNullOfOrNull(::find)
    repeat(40) {
        render().close()
        semanticsOwners.firstNotNullOfOrNull { find(it.rootSemanticsNode) }?.let { return it }
        delay(50)
    }
    error("Missing rendered text: $label")
}
