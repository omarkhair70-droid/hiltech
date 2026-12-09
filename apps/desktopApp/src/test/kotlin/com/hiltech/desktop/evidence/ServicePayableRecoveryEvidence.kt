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
import com.hiltech.shared.core.finance.FinanceAccountingDeskApiClient
import com.hiltech.shared.core.finance.FinancePaymentPreflightApiClient
import com.hiltech.shared.core.finance.FinancePaymentPreflightSection
import com.hiltech.shared.core.finance.ServicePayableCommandSession
import com.hiltech.shared.core.finance.financeAccountingDeskWorkspace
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
private const val period = "55555555-5555-4555-8555-555555555555"
private const val invoiceId = "66666666-6666-4666-8666-666666666666"
private const val invoice = "SRV-2026-018"

private fun record(posted: Boolean) = """{
    "id":"$proposal", "organizationId":"$organization", "action":"RECOGNIZE",
    "document":{"id":"$invoiceId","supplier":"Workshop service","invoiceNumber":"$invoice",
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
    val sourceStatus = AtomicInteger(404)
    val expenseCoverageStatus = AtomicInteger(404)
    val writes = CopyOnWriteArrayList<Pair<String?, String>>()
    val path = "/v1/finance/organizations/$organization/service-payables"
    val deskPath = "/v1/finance/organizations/$organization/accounting-desk"
    val seenSourceStatuses = CopyOnWriteArrayList<Int>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(path) { exchange ->
        val (status, response) = when {
            exchange.requestMethod == "GET" && exchange.requestURI.path == "$path/journals/$journal" -> {
                val status = sourceStatus.get()
                seenSourceStatuses.add(status)
                status to if (status == 200) record(posted = true) else "{}"
            }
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
    server.createContext(deskPath) { exchange ->
        val payload = when (exchange.requestURI.path) {
            "$deskPath/periods" -> """{"organizationId":"$organization","records":[
                {"id":"$period","dateStart":"2026-12-01","dateEnd":"2026-12-31","state":"OPEN"}],"hasMore":false}"""
            "$deskPath/exposure/AP" -> """{"organizationId":"$organization","kind":"AP","asOfDate":"2026-12-06",
                "offset":0,"hasMore":false,"totals":[],"records":[],"isBankBalance":false}"""
            "$deskPath/balances" -> """{"organizationId":"$organization","periodId":"$period","dateStart":"2026-12-01",
                "dateEnd":"2026-12-31","includedSources":["AP","AR","AP_REVERSAL","BANK_ALLOCATION","CASH_VOUCHER",
                "BANK_VOID","FINANCING_RECEIPT","FINANCING_REPAYMENT","STOCK_CONSUMPTION","STOCKTAKE_ADJUSTMENT",
                "EMPLOYEE_FUNDING","EMPLOYEE_RETURN","IMPREST_EXPENSE","EXPENSE_REIMBURSEMENT","PAYROLL_RECOVERY",
                "PAYROLL_OPENING_PAYMENT","PAYROLL_ACCRUAL","PAYROLL_PAYMENT","PAYROLL_RETURN","PAYROLL_VOID"],
                "priorPeriodCount":0,"firstIncludedDate":"2026-12-01","priorCoverageHasGaps":false,
                "openingBasis":"PRIOR_POSTED_MOVEMENTS_ONLY","isCompanyWideTrialBalance":false,"isCompleteIncomeStatement":false,
                "rows":[],"totals":[]}"""
            "$deskPath/project-expense-coverage" -> if (expenseCoverageStatus.get() == 200) """{
                "organizationId":"$organization","periodId":"$period","offset":0,"hasMore":false,"rows":[{
                "accountId":"$invoiceId","accountCode":"6100","accountName":"Synthetic operating expenses","currency":"EGP",
                "postedDebit":"100.00","postedCredit":"100.00","directCost":"0.00","distributedCost":"0.00",
                "unassignedDebit":"30.00","unassignedCredit":"30.00","linesNeedingAttribution":2,"attributionExceptions":0}]}""" else null
            "$deskPath/ledger" -> """{"organizationId":"$organization","periodId":"$period","offset":0,"hasMore":false,
                "movements":[],"currencyTotals":[],"isCompanyWideTrialBalance":false,
                "includedSources":["AP","AR","AP_REVERSAL","SERVICE_AP"],"journals":[{"id":"$journal","kind":"SERVICE_AP",
                "postedAt":"2026-12-06T12:00:00Z","currency":"EGP","sourceId":"$invoiceId","lines":[
                {"number":1,"accountCode":"6100","accountName":"Service expense","side":"DEBIT","amount":"100.00"},
                {"number":2,"accountCode":"1420","accountName":"Recoverable tax","side":"DEBIT","amount":"14.00"},
                {"number":3,"accountCode":"2100","accountName":"Service payable","side":"CREDIT","amount":"114.00"}]}]}"""
            else -> null
        }
        val body = (payload ?: "{}").encodeToByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(if (payload != null) 200 else 404, body.size.toLong())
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
                sourceStatus.set(404)
                expenseCoverageStatus.set(404)
                val requestsBefore = seenSourceStatuses.size
                val ledger = financeAccountingDeskWorkspace(FinanceAccountingDeskApiClient(transport), "synthetic-reader", organization,
                    "synthetic", ledgerEnabled = true, supplierClaims = api)
                check(ledger.canReadSource())
                val sourceScene = ImageComposeScene(width, 1100, coroutineContext = coroutineContext) {
                    HiltechLanguageProvider(language) {
                        HiltechOperationalTheme(dark = false) { ledger.content {} }
                    }
                }
                try {
                    sourceScene.activate(label("القيود", "Journal entries"))
                    sourceScene.activate(label("عرض تفاصيل القيد", "View journal"))
                    sourceScene.activate(label("فتح مصدر قيد الخدمة", "Open service journal source"))
                    sourceScene.awaitRecoveryNode(label("تعذّر فتح مصدر قيد الخدمة لهذا الحساب.", "The service journal source is unavailable for this account."))
                    check(404 in seenSourceStatuses.toList().drop(requestsBefore)) { "Source refusal was not observed" }
                    check(sourceScene.findRecoveryNode("TEST-SVC-01") == null)
                    sourceStatus.set(200)
                    sourceScene.activate(label("إعادة المحاولة", "Retry"))
                    sourceScene.awaitRecoveryNode("TEST-SVC-01")
                    sourceScene.activate(label("إخفاء مصدر الخدمة", "Hide service source"))
                    sourceScene.awaitRecoveryNode(label("فتح مصدر قيد الخدمة", "Open service journal source"), action = true)
                    sourceScene.awaitRecoveryNode(label("إخفاء القيد", "Hide journal"), action = true)
                    sourceScene.awaitRecoveryNode(journal)
                    check(sourceScene.findRecoveryNode("TEST-SVC-01") == null) { "Closed service source still exposes its policy reference" }
                    // A repeated GET is safe. Prove the ordered denial and successful re-read,
                    // while the command scenario above still requires the exact operation replay.
                    val sourceStatuses = seenSourceStatuses.toList().drop(requestsBefore)
                    check(200 in sourceStatuses.dropWhile { it != 404 }.drop(1)) {
                        "Expected a successful source read after a denial, got $sourceStatuses"
                    }
                    println("HILTECH_SERVICE_PAYABLE_SOURCE_PASS language=${language.code} width=$width")
                    sourceScene.activate(label("أرصدة الحسابات", "Account balances"))
                    sourceScene.activate(label("مطابقة مصروفات المشاريع", "Reconcile project expenses"))
                    sourceScene.awaitRecoveryNode(label("تعذّر تحميل المطابقة لهذه الفترة.", "Reconciliation could not be loaded for this period."))
                    check(sourceScene.findRecoveryNode("6100 · Synthetic operating expenses · EGP") == null)
                    expenseCoverageStatus.set(200)
                    sourceScene.activate(label("إعادة المحاولة", "Retry"))
                    sourceScene.awaitRecoveryNode("6100 · Synthetic operating expenses · EGP")
                    sourceScene.awaitRecoveryNode(label("مدين غير مسند", "Unassigned debit"))
                    sourceScene.awaitRecoveryNode(label("دائن غير مسند", "Unassigned credit"))
                    sourceScene.awaitRecoveryNode(label("سطور تحتاج إسنادًا: ", "Lines needing attribution: ") + 2)
                    println("HILTECH_PROJECT_EXPENSE_COVERAGE_PASS language=${language.code} width=$width")
                } finally {
                    sourceScene.close()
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
