package com.hiltech.shared.core.finance

import com.hiltech.shared.core.network.HiltechApiClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FinanceProjectSourceApiClientTest {
    private val org = "11111111-1111-4111-8111-111111111111"
    private val project = "22222222-2222-4222-8222-222222222222"
    private val installation = "33333333-3333-4333-8333-333333333333"

    @Test
    fun projectSearchIsScopedAndSendsAQueryValue() = runBlocking {
        val search = "Site & شمال"
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/v1/finance/organizations/$org/project-source-choices", request.url.encodedPath)
            assertEquals(search, request.url.parameters["search"])
            assertEquals("25", request.url.parameters["offset"])
            assertEquals("Bearer fixture", request.headers[HttpHeaders.Authorization])
            assertEquals(installation, request.headers["X-Device-Installation-Id"])
            respond("""{"organizationId":"$org","projects":[{"id":"$project","code":"QA-04","name":"Site"}],
                "offset":25,"hasMore":false}""")
        }).use { http ->
            assertEquals(project, client(http).choices(org, search, 25, installation).projects.single().id)
        }
    }

    @Test
    fun rejectsWrongProjectOrUnsupportedAccountingClaims() = runBlocking {
        var returnedProject = org
        var pnl = false
        HttpClient(MockEngine { request ->
            assertEquals("/v1/finance/organizations/$org/projects/$project/source-events", request.url.encodedPath)
            respond("""{"organizationId":"$org","projectId":"$returnedProject","records":[],"hasMore":false,
                "offset":0,"observedAt":"2026-12-04T12:00:00Z","isAProfitAndLossStatement":$pnl,
                "isBankReconciliation":false,"mixesDifferentCurrencies":false}""")
        }).use { http ->
            assertFailsWith<IllegalStateException> { client(http).events(org, project, 0, installation) }
            returnedProject = project
            pnl = true
            assertFailsWith<IllegalStateException> { client(http).events(org, project, 0, installation) }
            pnl = false
            assertEquals(project, client(http).events(org, project, 0, installation).projectId)
        }
    }

    @Test
    fun validatesTheOutstandingObligationOnItsPostedSource() = runBlocking {
        var kind = "AR_RECEIVABLE"
        var due = "2026-12-23"
        HttpClient(MockEngine {
            respond("""{"organizationId":"$org","projectId":"$project","records":[{
                "sourceKind":"$kind","sourceId":"$installation","currency":"EGP","originalAmount":"150.00",
                "sourceRecordedAt":"2026-12-04T11:00:00Z","glRecognized":true,"observedBankAllocation":false,
                "reversed":false,"status":"GL_RECEIVABLE_POSTED","journalId":"$installation",
                "obligation":{"outstandingAmount":"50.00","dueDate":"$due","reviewRequired":false}
                }],"hasMore":false,"offset":0,"observedAt":"2026-12-04T12:00:00Z",
                "isAProfitAndLossStatement":false,"isBankReconciliation":false,"mixesDifferentCurrencies":false}""")
        }).use { http ->
            val api = client(http)
            val obligation = api.events(org, project, 0, installation).records.single().obligation
            assertEquals(FinanceProjectObligationDto("50.00", "2026-12-23", false), obligation)
            due = "2026-02-30"
            assertFailsWith<IllegalStateException> { api.events(org, project, 0, installation) }
            due = "2026-12-23"
            kind = "STOCK_CONSUMPTION"
            assertFailsWith<IllegalStateException> { api.events(org, project, 0, installation) }
        }
    }

    @Test
    fun preservesNegativePeriodAmountsAndRejectsDuplicateCurrencyResults() = runBlocking {
        var duplicate = false
        HttpClient(MockEngine { request ->
            assertEquals("true", request.url.parameters["includeContribution"])
            val line = """{"periodId":"$installation","periodStart":"2026-11-01","periodEnd":"2026-11-30",
                "currency":"EGP","revenue":"0","directCost":"-25","contribution":"25","journalCount":1,"journalsNeedingReview":0}"""
            val totals = if (duplicate) "$line,$line" else line
            respond("""{"organizationId":"$org","projectId":"$project","records":[],"hasMore":false,"offset":0,
                "observedAt":"2026-12-04T12:00:00Z","isAProfitAndLossStatement":false,"isBankReconciliation":false,
                "mixesDifferentCurrencies":false,"postedContribution":[$totals]}""")
        }).use { http ->
            assertEquals("-25",client(http).events(org,project,0,installation).postedContribution?.single()?.directCost)
            duplicate = true
            assertFailsWith<IllegalStateException> { client(http).events(org,project,0,installation) }
        }
    }

    private fun client(http: HttpClient) = FinanceProjectSourceApiClient(
        HiltechApiClient(http, "https://finance.hiltech.test", { "fixture" }, { "finance-project-test" }),
    )
}
