package com.hiltech.desktop.evidence

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.hiltech.shared.core.design.HiltechLanguage
import com.hiltech.shared.core.design.HiltechLanguageProvider
import com.hiltech.shared.core.design.HiltechOperationalTheme
import com.hiltech.shared.core.finance.FinancePaymentPreflightApiClient
import com.hiltech.shared.core.finance.FinancePaymentPreflightSection
import com.hiltech.shared.core.finance.ServicePayableCommandSession
import com.hiltech.shared.core.network.HiltechApiClient
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private const val organization = "11111111-1111-4111-8111-111111111111"
private const val proposal = "22222222-2222-4222-8222-222222222222"
private const val operation = "33333333-3333-4333-8333-333333333333"
private const val journal = "44444444-4444-4444-8444-444444444444"
private const val invoice = "SRV-2026-018"

private fun record(posted: Boolean) = """{
    "id":"$proposal", "organizationId":"$organization", "action":"RECOGNIZE",
    "document":{"id":"$proposal","supplier":"Workshop service","invoiceNumber":"$invoice",
        "invoiceDate":"2026-12-06","currency":"EGP","gross":"114.00","tax":"14.00"},
    "period":"December 2026","expenseAccount":"6100","payableAccount":"2100","taxAccount":"1420",
    "taxTreatment":"RECOVERABLE","expenseAmount":"100.00","recoverableTax":"14.00",
    "policyReference":"TEST-SVC-01","reason":"Synthetic service posting","state":"${if (posted) "POSTED" else "APPROVED"}",
    "canPost":${!posted}${if (posted) ",\"journalId\":\"$journal\"" else ""}
}""".trimIndent()

private fun page(posted: Boolean) = """{
    "organizationId":"$organization", "canPrepare":false, "documents":[], "reversible":[],
    "accounts":[], "periods":[], "records":[${record(posted)}], "hasMore":false
}""".trimIndent()

@OptIn(ExperimentalComposeUiApi::class)
fun main() = runBlocking {
    val registerStatus = AtomicInteger(200)
    val writes = CopyOnWriteArrayList<Pair<String?, String>>()
    val path = "/v1/finance/organizations/$organization/service-payables"
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(path) { exchange ->
        val (status, response) = when {
            exchange.requestMethod == "GET" && exchange.requestURI.path == path -> {
                val status = registerStatus.get()
                status to if (status == 200) page(writes.size == 2) else "{}"
            }
            exchange.requestMethod == "POST" && exchange.requestURI.path == "$path/$proposal/post" -> {
                writes.add(exchange.requestHeaders.getFirst("Idempotency-Key") to exchange.requestBody.bufferedReader().use { it.readText() })
                if (writes.size == 1) 503 to "{}" else 200 to record(posted = true)
            }
            else -> 404 to "{}"
        }
        val body = response.encodeToByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
        HttpClient().use { http ->
            val transport = HiltechApiClient(http, "http://127.0.0.1:${server.address.port}", { "synthetic" }, { "recovery-test" })
            val api = FinancePaymentPreflightApiClient(transport)
            for ((language, width) in listOf(HiltechLanguage.entries.first() to 420, HiltechLanguage.entries.last() to 1080)) {
                val session = ServicePayableCommandSession()
                registerStatus.set(200)
                writes.clear()
                val visible = mutableStateOf(true)
                val generatedOperations = AtomicInteger(0)
                val scene = ImageComposeScene(width, 1050, coroutineContext = coroutineContext) {
                    HiltechLanguageProvider(language) {
                        HiltechOperationalTheme(dark = false) {
                            if (visible.value) Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                FinancePaymentPreflightSection(api, organization, "synthetic", newOperationId = {
                                    generatedOperations.incrementAndGet()
                                    operation
                                }, servicePayableSession = session)
                            }
                        }
                    }
                }
                fun label(ar: String, en: String) = language.text(ar, en)
                val retry = label("إعادة نفس الطلب", "Retry same request")
                val refresh = label("تحديث سجل الخدمات", "Refresh service register")
                try {
                    scene.activate(label("حسابات الخدمات المشتراة", "Purchased service accounting"))
                    scene.activate(label("اختر سجلًا", "Choose a record"))
                    scene.activate(invoice)
                    scene.activate(label("ترحيل القيد المعتمد", "Post approved journal"))
                    scene.activate(label("تأكيد الترحيل", "Confirm posting"))
                    scene.awaitRecoveryNode(label("تعذر تأكيد العملية. أعد نفس الطلب.", "The outcome could not be confirmed. Retry the same request."))
                    check(writes.size == 1)

                    // Route remount drops the register view and keeps the scoped command session.
                    registerStatus.set(503)
                    visible.value = false
                    scene.render().close()
                    visible.value = true
                    scene.awaitRecoveryNode(refresh)
                    check(scene.findRecoveryNode(retry, action = true) != null)
                    check(scene.findRecoveryNode(invoice) == null)

                    registerStatus.set(403)
                    scene.activate(refresh)
                    scene.awaitRecoveryNode(label("تعذّر تأكيد صلاحية حسابات الخدمات. أعد التحقق من الوصول.",
                        "Purchased service accounting access could not be verified. Recheck access."))
                    check(scene.findRecoveryNode(retry, action = true) == null)
                    check(scene.findRecoveryNode(invoice) == null && writes.size == 1)

                    registerStatus.set(200)
                    scene.activate(refresh)
                    scene.activate(retry)
                    scene.awaitRecoveryNode(journal)
                    check(generatedOperations.get() == 1 && writes.size == 2 && writes[0] == writes[1])
                    check(writes[1].first == operation && writes[1].second.contains(operation))
                    println("HILTECH_SERVICE_PAYABLE_RECOVERY_PASS language=${language.code} width=$width")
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
private fun ImageComposeScene.findRecoveryNode(label: String, action: Boolean = false): SemanticsNode? {
    fun search(node: SemanticsNode): SemanticsNode? = node.takeIf {
        it.config.getOrNull(SemanticsProperties.Text)?.any { annotated -> annotated.text == label } == true &&
            (!action || (it.config.getOrNull(SemanticsProperties.Disabled) == null &&
                it.config.getOrNull(SemanticsActions.OnClick) != null))
    } ?: node.children.firstNotNullOfOrNull(::search)
    return semanticsOwners.firstNotNullOfOrNull { search(it.rootSemanticsNode) }
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun ImageComposeScene.awaitRecoveryNode(label: String, action: Boolean = false): SemanticsNode {
    repeat(80) {
        render().close()
        findRecoveryNode(label, action)?.let { return it }
        delay(40)
    }
    error("Missing rendered control or text: $label")
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun ImageComposeScene.activate(label: String) {
    check(awaitRecoveryNode(label, action = true).config[SemanticsActions.OnClick].action?.invoke() == true)
}
