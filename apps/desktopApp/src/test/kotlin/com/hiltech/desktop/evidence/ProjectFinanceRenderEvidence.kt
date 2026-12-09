package com.hiltech.desktop.evidence

import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.hiltech.shared.core.design.HiltechLanguage
import com.hiltech.shared.core.design.HiltechLanguageProvider
import com.hiltech.shared.core.design.HiltechOperationalTheme
import com.hiltech.shared.core.design.LocalHiltechOperationalColors
import com.hiltech.shared.core.finance.FinanceAccountingDeskApiClient
import com.hiltech.shared.core.finance.FinanceEvidenceReadApis
import com.hiltech.shared.core.finance.financeAccountingDeskWorkspace
import com.hiltech.shared.core.finance.FinanceInvoiceCandidateSection
import com.hiltech.shared.core.finance.FinanceProjectSourceApiClient
import com.hiltech.shared.core.finance.financeProjectSourcesWorkspace
import com.hiltech.shared.core.finance.ProjectCostDistributionSession
import com.hiltech.shared.core.network.HiltechApiClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import kotlinx.coroutines.currentCoroutineContext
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
private const val renewal = "66666666-6666-4666-8666-666666666666"
private const val termination = "77777777-7777-4777-8777-777777777777"
private const val period = "55555555-5555-4555-8555-555555555555"
private const val certificate = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val distribution = "99999999-9999-4999-8999-999999999999"
private const val operation = "88888888-8888-4888-8888-888888888888"

@OptIn(ExperimentalComposeUiApi::class)
fun main() = runBlocking {
    val output = Path.of(System.getenv("HILTECH_PROJECT_FINANCE_EVIDENCE_DIR") ?: "build/reports/project-finance")
    Files.createDirectories(output)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val path = "/v1/finance/organizations/$organization"
    val canReadBilling = AtomicBoolean(true)
    val billingRequests = AtomicInteger(0)
    val fiscalRecordCount=AtomicInteger(0)
    val fiscalRecorded=AtomicBoolean(false)
    val fiscalReadinessAllowed=AtomicBoolean(true)
    val fiscalUnrecognizedServices=AtomicBoolean(false)
    val fiscalChecks=listOf("POSTED_JOURNAL_INTEGRITY","RECORDED_ACTIVITY","PRIOR_JOURNAL_INTEGRITY",
        "PRIOR_PERIOD_CLOSURES","POSTED_TRIAL_BALANCE","RECORDED_OPENING_BASIS","RECORDED_POSITION_EQUATION",
        "RECORDED_CASH_CLASSIFICATION").map { code -> """{"code":"$code","state":"PASS","count":${if(code=="RECORDED_ACTIVITY") 4 else 0}}""" }+
        listOf("PERIOD_ENDED","PERIOD_CONTINUITY").map {code->"""{"code":"$code","state":"PASS"}"""}+
        listOf("""{"code":"PERIOD_END_INVENTORY","state":"PASS","count":0}""",
            """{"code":"SUBLEDGER_COMPLETENESS","state":"NOT_VERIFIED"}""",
            """{"code":"COMPANY_CLOSE_CERTIFICATION","state":"NOT_VERIFIED"}""")
    server.createContext("$path/accounting-desk/exposure/AP") { call ->
        call.json("""{"organizationId":"$organization","kind":"AP","asOfDate":"2026-12-05","offset":0,
            "hasMore":false,"totals":[],"records":[]}""")
    }
    server.createContext("$path/accounting-desk/periods") { call ->
        call.json("""{"organizationId":"$organization","records":[{"id":"$period","dateStart":"2026-11-01",
            "dateEnd":"2026-11-30","state":"OPEN"}],"hasMore":false}""")
    }
    server.createContext("$path/accounting-desk/period-readiness") { call ->
        val checks=if(fiscalReadinessAllowed.get()) fiscalChecks.joinToString(",")
            else """{"code":"FULL_POSTED_SCOPE","state":"NOT_VERIFIED"}"""
        val ledgerDigest="b".repeat(64)
        val withLedger=if(fiscalReadinessAllowed.get()) ",\"journalCount\":4,\"snapshotSha256\":\"$ledgerDigest\"" else ""
        call.json("""{"organizationId":"$organization","periodId":"$period","dateStart":"2026-11-01",
            "dateEnd":"2026-11-30","periodState":"OPEN","observedAt":"2026-12-05T12:00:00Z",
            "fullPostedScope":${fiscalReadinessAllowed.get()},"canCertifyCompleteClose":false,"checks":[$checks]$withLedger}""")
    }
    server.createContext("$path/periods/$period/company-certification") { call ->
        fun receipt(): String {
            if(fiscalUnrecognizedServices.get()) return """{"organizationId":"$organization","periodId":"$period",
                "dateStart":"2026-11-01","dateEnd":"2026-11-30","checks":[
                  {"code":"PERIOD_END_ACCEPTED_SERVICES","state":"BLOCKED","count":1}],
                "snapshot":null,"state":"REVIEW_REQUIRED"}"""
            val recordedId=if(fiscalRecorded.get()) '"'.toString()+certificate+'"' else "null"
            return """{"organizationId":"$organization","periodId":"$period","dateStart":"2026-11-01",
            "dateEnd":"2026-11-30","checks":[],"snapshot":"${"b".repeat(64)}","proposalId":"$certificate",
            "state":"${if(fiscalRecorded.get()) "CERTIFIED" else "APPROVED"}",
            "canRecord":${!fiscalRecorded.get()},"recordedId":$recordedId,
            "reviewReference":"CLOSE-PROOF-024"}"""
        }
        if(call.requestMethod=="POST" && call.requestURI.path.endsWith("/$certificate/record")) {
            check(call.requestHeaders.getFirst("Idempotency-Key")==operation)
            fiscalRecordCount.incrementAndGet()
            fiscalRecorded.set(true)
        }
        call.json(receipt())
    }
    val distributionAllowed = AtomicBoolean(false)
    val distributionPosted = AtomicBoolean(false)
    val distributionWrites = AtomicInteger(0)
    val distributionResponseUnknown=AtomicBoolean(false)
    server.createContext("$path/project-cost-distributions") { call ->
        fun packet(state: String) = """{"id":"$distribution","organizationId":"$organization","line":{
            "key":{"periodId":"55555555-5555-4555-8555-555555555555","family":"FIXED_ASSET","journalId":"$journal","lineNumber":1},
            "accountCode":"DEPR-024","currency":"EGP","amount":"350.00","direction":1,"periodLabel":"2026-12-01 – 2026-12-31"},
            "reason":"Synthetic equipment usage","policyReference":"F-024","splits":[
            {"projectId":"$project","projectName":"HT-QA-04","amount":"250.00"}],
            "state":"$state","canPost":${state=="APPROVED"}}"""
        when {
            !distributionAllowed.get() -> call.json("""{"code":"OBJECT_NOT_VISIBLE","message":"Unavailable"}""",404)
            call.requestMethod=="POST" && call.requestURI.path.endsWith("/$distribution/post") -> {
                check(call.requestHeaders.getFirst("Idempotency-Key")==operation)
                distributionWrites.incrementAndGet()
                distributionPosted.set(true)
                if(distributionResponseUnknown.compareAndSet(true,false)) {
                    call.json("""{"code":"UNAVAILABLE","message":"Synthetic response lost after commit"}""",503)
                } else call.json(packet("ACTIVE"))
            }
            else -> call.json("""{"organizationId":"$organization","canPrepare":false,"lines":[],"records":[
                ${packet(if(distributionPosted.get()) "ACTIVE" else "APPROVED")}],"hasMore":false}""")
        }
    }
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
    val recorded = AtomicBoolean(false)
    val terminationAllowed = AtomicBoolean(true)
    val terminationWrites = AtomicInteger(0)
    server.createContext("$path/client-award-sources") { exchange ->
        exchange.json("""{"organizationId":"$organization","observedAt":"2026-12-05T11:00:00Z","sourceAvailable":true,
          "sourceStatus":"READY","rows":[{"organizationId":"$organization","opportunityId":"$renewal","projectId":"$project",
          "clientOrganizationId":"$movement","quoteVersionId":"$journal","quoteRevision":1,"quoteRecordVersion":3,
          "contractId":"$project","clientPoId":"$journal","sellAmount":"45000.00","currency":"EGP",
          "paymentTerms":"Synthetic agreement","contractCode":"SERVICE-024","projectCode":"HT-QA-04","projectName":"Site north / الموقع الشمالي","customerName":"Synthetic client","sourceFingerprintSha256":"${"a".repeat(64)}"}]}""")
    }
    server.createContext("$path/awards/$renewal/termination") { exchange ->
        fun packet(state: String) = """{"id":"$termination","organizationId":"$organization","opportunityId":"$renewal",
          "contractId":"$project","contractCode":"SERVICE-024","effectiveOn":"2026-12-05","treatment":"SETTLED_BY_INVOICE",
          "evidenceId":"$movement","invoice":{"id":"$journal","number":"INV-024","amount":"8000.00","currency":"EGP"},
          "state":"$state","canRecord":${state=="APPROVED"}}"""
        when {
            !terminationAllowed.get() -> exchange.json("""{"code":"OBJECT_NOT_VISIBLE","message":"Unavailable"}""",404)
            exchange.requestMethod=="POST" && exchange.requestURI.path.endsWith("/$termination/record") -> {
                val body=exchange.requestBody.bufferedReader().use { it.readText() }
                check(exchange.requestHeaders.getFirst("Idempotency-Key")==operation && operation in body)
                terminationWrites.incrementAndGet()
                recorded.set(true)
                exchange.json(packet("RECORDED"))
            }
            else -> exchange.json("""{"organizationId":"$organization","opportunityId":"$renewal","contractCode":"SERVICE-024",
              "openWork":0,"unsettledDocuments":0,"canRequest":false,"terminated":${recorded.get()},
              "settlementInvoices":[],"proposals":[${packet(if(recorded.get()) "RECORDED" else "APPROVED")}]}""")
        }
    }
    server.createContext("$path/awards/$renewal/renewal-billing") { exchange ->
        exchange.json("""{"organizationId":"$organization","opportunityId":"$renewal","state":"${if(recorded.get()) "TERMINATED" else "SIGNED_TERM"}",
          "canRequest":true,"milestones":[]}""")
    }
    server.createContext("$path/awards/$renewal/retention") { exchange ->
        exchange.json("""{"organizationId":"$organization","opportunityId":"$renewal","canRequest":false,"sources":[],
          "proposals":[{"id":"$movement","organizationId":"$organization","opportunityId":"$renewal","certificateId":"$journal",
          "certificateReference":"CERT-024","evidenceId":"$movement","heldAmount":"200.00","amount":"200.00","currency":"EGP",
          "releaseOn":"2026-12-05","reference":"RET-2026-024","state":"RELEASED","candidateId":"$journal"}]}""")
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
            val actions=FinanceEvidenceReadApis(HiltechApiClient(http,"http://127.0.0.1:${server.address.port}",{ "synthetic" },{ "render" }))
            for(width in listOf(420,1080)) for(language in HiltechLanguage.entries) {
                recorded.set(false)
                val actionScene=actionScene(width,language,actions)
                try {
                    actionScene.openContract(language)
                    actionScene.awaitNode(language.text("محتجزات المستخلصات","Project retention"),clickable=true)
                    actionScene.click(language.text("إنهاء العقد والتسوية","Contract termination and settlement"))
                    actionScene.awaitNode("INV-024 · 8000.00 EGP")
                    actionScene.save(output.resolve("contract-termination-${language.code}-$width.png"))
                    actionScene.click(language.text("تسجيل الإنهاء المعتمد","Record approved termination"))
                    actionScene.awaitNode(language.text("تم تسجيل الإنهاء وإغلاق الفوترة الجديدة","Termination recorded and future billing closed"))
                } finally { actionScene.close() }
            }
            check(terminationWrites.get()==4)
            terminationAllowed.set(false)
            recorded.set(false)
            val deniedActions=actionScene(420,HiltechLanguage.English,actions)
            try {
                deniedActions.openContract(HiltechLanguage.English)
                deniedActions.awaitNode("Project retention",clickable=true)
                check(deniedActions.findNode("Contract termination and settlement",clickable=true)==null)
                check(terminationWrites.get()==4)
            } finally { deniedActions.close() }
            println("HILTECH_CONTRACT_BILLING_ACTION_RENDER_PASS")
            distributionAllowed.set(true)
            for(language in HiltechLanguage.entries) {
                distributionPosted.set(false)
                val costWorkspace=financeProjectSourcesWorkspace(api,organization,"project-finance-render",newAllocationOperation={operation}) {}
                val costScene=ImageComposeScene(420,1280,coroutineContext=coroutineContext) {
                    HiltechLanguageProvider(language) {
                        HiltechOperationalTheme(dark=false) {costWorkspace.content {}}
                    }
                }
                try {
                    costScene.click(language.text("توزيع تكاليف المشاريع","Distribute project costs"))
                    costScene.awaitNode("250.00 EGP")
                    costScene.save(output.resolve("project-cost-distribution-${language.code}-420.png"))
                    costScene.click(language.text("تسجيل التوزيع المعتمد","Record approved distribution"))
                    costScene.awaitNode(language.text("توزيع مسجل","Distribution recorded"))
                } finally {costScene.close()}
            }
            check(distributionWrites.get()==2)
            println("HILTECH_PROJECT_COST_DISTRIBUTION_RENDER_PASS")
            distributionPosted.set(false)
            distributionResponseUnknown.set(true)
            val session=ProjectCostDistributionSession()
            val generatedOperations=AtomicInteger(0)
            fun costRoute()=financeProjectSourcesWorkspace(api,organization,"project-finance-render",
                newAllocationOperation={generatedOperations.incrementAndGet();operation},costDistributionSession=session) {}
            suspend fun openCostRoute(): ImageComposeScene {
                val cost=costRoute()
                return ImageComposeScene(650,1300,coroutineContext=currentCoroutineContext()) {
                    HiltechLanguageProvider(HiltechLanguage.English) {
                        HiltechOperationalTheme(dark=false) {cost.content {}}
                    }
                }
            }
            val beforeRetry=openCostRoute()
            try {
                beforeRetry.click("Distribute project costs")
                beforeRetry.click("Record approved distribution")
                beforeRetry.awaitNode("Retry the same action")
            } finally {beforeRetry.close()}
            val afterReturn=openCostRoute()
            try {
                afterReturn.click("Retry the same action")
                afterReturn.awaitNode("Distribution recorded")
            } finally {afterReturn.close()}
            check(distributionWrites.get()==4 && generatedOperations.get()==1)
            println("HILTECH_PROJECT_COST_REENTRY_RETRY_PASS")
            val accounting = FinanceAccountingDeskApiClient(HiltechApiClient(http,"http://127.0.0.1:${server.address.port}",{ "synthetic" },{ "render" }))
            val desk = financeAccountingDeskWorkspace(accounting,"finance-render",organization,"finance-render",
                ledgerEnabled=true,newOperationId={operation})
            for(language in HiltechLanguage.entries) {
                fiscalRecorded.set(false)
                val certificationScene = ImageComposeScene(650,1260,coroutineContext=coroutineContext) {
                    HiltechLanguageProvider(language) {
                        HiltechOperationalTheme(dark=false) {
                            Surface(Modifier.fillMaxSize(),color=LocalHiltechOperationalColors.current.canvas) {desk.content {}}
                        }
                    }
                }
                try {
                    certificationScene.click(language.text("فحوصات إقفال الفترة","Period close checks"))
                    certificationScene.awaitNode("CLOSE-PROOF-024")
                    certificationScene.click(language.text("تسجيل شهادة المطابقة","Record reconciliation certificate"))
                    certificationScene.awaitNode(language.text("شهادة المطابقة مسجلة","Reconciliation certificate recorded"))
                    certificationScene.save(output.resolve("period-certification-${language.code}-650.png"))
                } finally { certificationScene.close() }
            }
            check(fiscalRecordCount.get()==2)
            fiscalUnrecognizedServices.set(true)
            val blocked = ImageComposeScene(650,1260,coroutineContext=coroutineContext) {
                HiltechLanguageProvider(HiltechLanguage.English) {
                    HiltechOperationalTheme(dark=false) {
                        Surface(Modifier.fillMaxSize(),color=LocalHiltechOperationalColors.current.canvas) {desk.content {}}
                    }
                }
            }
            try {
                blocked.click("Period close checks")
                blocked.awaitNode("Accepted services without ledger postings")
                check(blocked.findNode("Record reconciliation certificate",clickable=true)==null && fiscalRecordCount.get()==2)
            } finally {blocked.close()}
            fiscalUnrecognizedServices.set(false)
            println("HILTECH_PERIOD_SERVICE_COVERAGE_RENDER_PASS")
            fiscalReadinessAllowed.set(false)
            val limited = ImageComposeScene(650,1260,coroutineContext=coroutineContext) {
                HiltechLanguageProvider(HiltechLanguage.English) {
                    HiltechOperationalTheme(dark=false) {
                        Surface(Modifier.fillMaxSize(),color=LocalHiltechOperationalColors.current.canvas) {desk.content {}}
                    }
                }
            }
            try {
                limited.click("Period close checks")
                limited.awaitNode("Full checks require access to payroll journals.")
                check(limited.findNode("Record reconciliation certificate",clickable=true)==null)
                check(fiscalRecordCount.get()==2)
            } finally { limited.close() }
            println("HILTECH_COMPANY_PERIOD_CERTIFICATION_RENDER_PASS")
        }
    } finally {
        server.stop(0)
    }
    println("HILTECH_PROJECT_FINANCE_RENDER_PASS")
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun ImageComposeScene.awaitNode(label: String, clickable: Boolean = false): SemanticsNode {
    repeat(65) {
        render().close()
        findNode(label, clickable)?.let { return it }
        delay(50)
    }
    fun printable(text: String)=text.map { ch -> if(ch.code<128) ch.toString() else "\\u"+ch.code.toString(16) }.joinToString("")
    fun inspect(node: SemanticsNode):List<String> =
        listOfNotNull(node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" / ") { printable(it.text) })+
            node.children.flatMap(::inspect)
    val rendered=semanticsOwners.flatMap { inspect(it.rootSemanticsNode) }.take(35)
    error("Missing rendered text: ${printable(label)}. Visible: ${rendered.joinToString(" | ")}")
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


private fun HttpExchange.json(content: String,status: Int=200) {
    val bytes=content.encodeToByteArray()
    responseHeaders.set("Content-Type","application/json")
    sendResponseHeaders(status,bytes.size.toLong())
    responseBody.use {it.write(bytes)}
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun actionScene(width: Int, language: HiltechLanguage, api: FinanceEvidenceReadApis):ImageComposeScene =
    ImageComposeScene(width,1480,coroutineContext=currentCoroutineContext()) {
        HiltechLanguageProvider(language) {
            HiltechOperationalTheme(dark=false) {
                Surface(Modifier.fillMaxSize(),color=LocalHiltechOperationalColors.current.canvas) {
                    FinanceInvoiceCandidateSection("finance-render",organization,"finance-render",api,{operation},onUseCandidate={})
                }
            }
        }
    }

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun ImageComposeScene.openContract(language: HiltechLanguage) {
    click(language.text("إنشاء مسودة فاتورة من عقد العميل","Draft an invoice from a customer contract"))
    click(language.text("عرض العقود المتاحة","Show available contracts"))
    click(language.text("اختيار العقد","Select contract"))
    check(findNode(language.text("معرّف الفرصة التجارية المعتمدة","Approved opportunity reference"),clickable=false)==null)
    awaitNode(language.text("العقد المختار","Selected contract")+" · SERVICE-024 · 45000.00 EGP")
}

@OptIn(ExperimentalComposeUiApi::class)
private suspend fun ImageComposeScene.click(label: String) {
    check(awaitNode(label,clickable=true).config[SemanticsActions.OnClick].action!!.invoke())
    Snapshot.sendApplyNotifications()
}

@OptIn(ExperimentalComposeUiApi::class)
private fun ImageComposeScene.save(path: Path) {
    render().use { image ->
        requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { png -> Files.write(path,png.bytes) }
    }
}
