package com.hiltech.shared.core.finance

import com.hiltech.shared.core.network.HiltechApiClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FinanceAccountingDeskApiClientTest {
    private val org="aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val period="11111111-2222-4333-8444-555555555555"
    private val journal="22222222-3333-4444-8555-666666666666"
    private val account="33333333-4444-4555-8666-777777777777"
    private val report=FinanceDeskLedgerDto(org,period,0,false,
        listOf(FinanceDeskMovementDto(account,"AR","Receivables","CUSTOMER_RECEIVABLE","EGP","150","0")),
        listOf(FinanceDeskJournalDto(journal,"AR","2026-11-26T12:00:00Z","EGP",
            listOf(FinanceDeskJournalLineDto(1,"AR","Receivables","DEBIT","150"),
                FinanceDeskJournalLineDto(2,"SALES","Revenue","CREDIT","150")))),
        listOf("AP","AR","AP_REVERSAL"),false,listOf(FinanceDeskCurrencyTotalDto("EGP","150","150",true)))

    @Test
    fun acceptsExactSourceReferencesAndRejectsMalformedOnExistingReports() {
        val posted = report.journals.single().copy(sourceId = account, relatedAccountingRecordId = journal, approvalId = period)
        assertTrue(financeDeskLedgerMatches(report.copy(journals = listOf(posted)), org, period, 0))
        assertFalse(financeDeskLedgerMatches(report.copy(journals = listOf(posted.copy(sourceId = "unverified"))), org, period, 0))
    }

    @Test
    fun postedSupplierClaimNavigationAcceptsOnlyTheExactSource() = runBlocking<Unit> {
        val posted = SupplierClaimRowDto(
            id = account, reversalId = period, action = "REFUND", supplier = "Test supplier",
            creditReference = "CN-001", currency = "EGP", amount = "55",
            debitAccount = "Bank", creditAccount = "Supplier receivable", bankReference = "BANK-55",
            period = "2026-11-01 – 2026-11-30", documentReference = "Refund confirmation", documentOn = "2026-11-26",
            reason = "Refund matched to supplier confirmation", state = "POSTED", canPost = false, journalId = journal,
        )
        var supplied = posted
        val http = HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get,request.method)
            assertEquals("/v1/finance/organizations/$org/supplier-commercial-claims/$account",request.url.encodedPath)
            respond(Json.encodeToString(SupplierClaimRowDto.serializer(),supplied),HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType,"application/json"))
        })
        try {
            val api = FinancePaymentPreflightApiClient(HiltechApiClient(http,"https://finance.test",
                {"synthetic-token"},{"synthetic-correlation"}))
            assertEquals(posted,api.postedSupplierClaim(org,account,"synthetic-install"))
            supplied=posted.copy(id=period)
            assertFailsWith<IllegalStateException> { api.postedSupplierClaim(org,account,"synthetic-install") }
        } finally { http.close() }
    }

    private val selectedPeriod = FinanceDeskPeriodDto(period, "2026-10-01", "2026-10-31", "OPEN")
    private val restricted = FinancePeriodReadinessDto(
        org, period, selectedPeriod.dateStart, selectedPeriod.dateEnd, "OPEN", "2026-11-03T12:00:00Z",
        fullPostedScope = false,
        checks = listOf(FinancePeriodReadinessCheckDto("FULL_POSTED_SCOPE", "NOT_VERIFIED")),
        canCertifyCompleteClose = false,
    )
    private val full = restricted.copy(
        fullPostedScope = true,
        journalCount = 3,
        snapshotSha256 = "a".repeat(64),
        checks = listOf(
            FinancePeriodReadinessCheckDto("PERIOD_ENDED", "PASS"),
            FinancePeriodReadinessCheckDto("POSTED_JOURNAL_INTEGRITY", "BLOCKED", 1),
            FinancePeriodReadinessCheckDto("RECORDED_ACTIVITY", "PASS", 3),
            FinancePeriodReadinessCheckDto("PRIOR_JOURNAL_INTEGRITY", "PASS", 0),
            FinancePeriodReadinessCheckDto("PERIOD_CONTINUITY", "PASS"),
            FinancePeriodReadinessCheckDto("PRIOR_PERIOD_CLOSURES", "PASS", 0),
            FinancePeriodReadinessCheckDto("POSTED_TRIAL_BALANCE", "PASS", 0),
            FinancePeriodReadinessCheckDto("RECORDED_OPENING_BASIS", "REVIEW", 1),
            FinancePeriodReadinessCheckDto("RECORDED_POSITION_EQUATION", "PASS", 0),
            FinancePeriodReadinessCheckDto("RECORDED_CASH_CLASSIFICATION", "PASS", 0),
            FinancePeriodReadinessCheckDto("PERIOD_END_INVENTORY", "NOT_VERIFIED"),
            FinancePeriodReadinessCheckDto("SUBLEDGER_COMPLETENESS", "NOT_VERIFIED"),
            FinancePeriodReadinessCheckDto("COMPANY_CLOSE_CERTIFICATION", "NOT_VERIFIED"),
        ),
    )

    @Test
    fun periodReadinessReadsSelectedPeriodAndRejectsWrongScope() = runBlocking<Unit> {
        val responses = listOf(full, restricted, full.copy(periodId = journal)).iterator()
        val http = HttpClient(MockEngine { call ->
            assertEquals(HttpMethod.Get, call.method)
            assertEquals("/v1/finance/organizations/$org/accounting-desk/period-readiness", call.url.encodedPath)
            assertEquals(period, call.url.parameters["periodId"])
            assertEquals("synthetic-install", call.headers["X-Device-Installation-Id"])
            respond(
                Json.encodeToString(FinancePeriodReadinessDto.serializer(), responses.next()),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        })
        try {
            val client = FinanceAccountingDeskApiClient(
                HiltechApiClient(http, "https://finance.test", { "synthetic-token" }, { "synthetic-correlation" }),
            )
            assertEquals(full, client.periodReadiness(org, selectedPeriod, "synthetic-install"))
            assertEquals(restricted, client.periodReadiness(org, selectedPeriod, "synthetic-install"))
            assertFailsWith<IllegalStateException> { client.periodReadiness(org, selectedPeriod, "synthetic-install") }
        } finally {
            http.close()
        }
    }

    @Test
    fun periodReadinessRejectsIncompleteChecksAndRestrictedLeaks() {
        assertTrue(financePeriodReadinessMatches(full, org, selectedPeriod))
        assertTrue(financePeriodReadinessMatches(restricted, org, selectedPeriod))
        fun withInventory(state: String, count: Long?) = full.copy(checks = full.checks.map {
            if (it.code == "PERIOD_END_INVENTORY") it.copy(state = state, count = count) else it
        })
        assertTrue(financePeriodReadinessMatches(withInventory("PASS", 0), org, selectedPeriod))
        assertTrue(financePeriodReadinessMatches(withInventory("REVIEW", 2), org, selectedPeriod))
        assertTrue(financePeriodReadinessMatches(withInventory("BLOCKED", 3), org, selectedPeriod))
        val rejected = listOf(
            full.copy(organizationId = journal),
            full.copy(dateEnd = "2026-10-30"),
            full.copy(observedAt = "2026-11-03T25:00:00Z"),
            full.copy(canCertifyCompleteClose = true),
            full.copy(journalCount = 4),
            full.copy(snapshotSha256 = null),
            full.copy(checks = full.checks.dropLast(1)),
            full.copy(checks = full.checks + full.checks.last()),
            restricted.copy(journalCount = 3),
            restricted.copy(snapshotSha256 = full.snapshotSha256),
            restricted.copy(checks = full.checks),
            withInventory("PASS", 1),
            withInventory("REVIEW", null),
            withInventory("BLOCKED", 0),
        )
        rejected.forEach { assertFalse(financePeriodReadinessMatches(it, org, selectedPeriod)) }
    }

    @Test
    fun periodReadinessAcceptsOnlyExactSupplierSettlementCheckStates() {
        val reconciliation = listOf(
            "PERIOD_END_AP", "PERIOD_END_AR", "PERIOD_END_TREASURY", "PERIOD_END_EMPLOYEE", "PERIOD_END_PAYROLL",
            "PERIOD_END_BANK_BALANCE", "PERIOD_END_CASH_COUNT", "PERIOD_END_AP_CONTROL_ACCOUNT", "PERIOD_END_AR_CONTROL_ACCOUNT",
        ).map { FinancePeriodReadinessCheckDto(it, "NOT_VERIFIED") }
        val current = full.copy(checks = full.checks + reconciliation)
        val code = "PERIOD_END_SUPPLIER_SETTLEMENTS"
        fun report(state: String, count: Long?) = current.copy(checks = current.checks + FinancePeriodReadinessCheckDto(code, state, count))
        assertTrue(financePeriodReadinessMatches(current, org, selectedPeriod))
        assertTrue(financePeriodReadinessMatches(report("PASS", 0), org, selectedPeriod))
        assertTrue(financePeriodReadinessMatches(report("BLOCKED", 2), org, selectedPeriod))
        assertFalse(financePeriodReadinessMatches(report("PASS", 2), org, selectedPeriod))
        assertFalse(financePeriodReadinessMatches(report("REVIEW", 2), org, selectedPeriod))
    }

    @Test
    fun controlDifferencesRequireExactAmountsAndAFullBlockedCheck() {
        val code = "PERIOD_END_AR_CONTROL_ACCOUNT"
        val otherChecks = listOf(
            "PERIOD_END_AP", "PERIOD_END_AR", "PERIOD_END_TREASURY", "PERIOD_END_EMPLOYEE", "PERIOD_END_PAYROLL",
            "PERIOD_END_BANK_BALANCE", "PERIOD_END_CASH_COUNT", "PERIOD_END_AP_CONTROL_ACCOUNT",
        ).map { FinancePeriodReadinessCheckDto(it, "NOT_VERIFIED") }
        val difference = FinancePeriodControlDifferenceDto(code, "EGP", "AR-TRADE", "-3.25", "-4.25", "-1")
        val unmapped = FinancePeriodControlDifferenceDto(code, "USD", expectedBalance = "20")
        val current = full.copy(
            checks = full.checks + otherChecks + FinancePeriodReadinessCheckDto(code, "BLOCKED", 2),
            controlDifferences = listOf(difference, unmapped),
        )
        assertTrue(financePeriodReadinessMatches(current, org, selectedPeriod))
        assertTrue(financePeriodReadinessMatches(current.copy(controlDifferences = emptyList()), org, selectedPeriod))
        assertFalse(financePeriodReadinessMatches(restricted.copy(controlDifferences = current.controlDifferences), org, selectedPeriod))
        listOf(
            listOf(difference),
            listOf(difference, difference),
            listOf(difference.copy(checkCode = "PERIOD_END_INVENTORY"), unmapped),
            listOf(difference.copy(difference = "1"), unmapped),
            listOf(difference.copy(postedBalance = null), unmapped),
            listOf(difference, unmapped.copy(postedBalance = "0")),
        ).forEach { rows ->
            assertFalse(financePeriodReadinessMatches(current.copy(controlDifferences = rows), org, selectedPeriod))
        }
    }

    @Test fun ledgerReadsAuthenticatedSourceAndPreservesPeriodAndCurrency()=runBlocking {
        val http=HttpClient(MockEngine { call ->
            assertEquals(HttpMethod.Get,call.method)
            assertEquals("/v1/finance/organizations/$org/accounting-desk/ledger",call.url.encodedPath)
            assertEquals(period,call.url.parameters["periodId"])
            assertEquals("0",call.url.parameters["offset"])
            assertEquals("synthetic-install",call.headers["X-Device-Installation-Id"])
            respond(Json.encodeToString(FinanceDeskLedgerDto.serializer(),report),HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType,"application/json"))
        })
        try {
            val client=FinanceAccountingDeskApiClient(HiltechApiClient(http,"https://finance.test",
                {"synthetic-token"},{"synthetic-correlation"}))
            assertEquals(report,client.ledger(org,period,0,"synthetic-install"))
        } finally {http.close()}
    }

    @Test fun supplierPostingsRequireTheirSourceInTheLedgerScope() {
        val additions = listOf("SUPPLIER_CREDIT", "SUPPLIER_PAYMENT_RETURN", "SUPPLIER_PAYMENT_RETURN_CORRECTION",
            "SUPPLIER_CREDIT_REVERSAL", "SUPPLIER_DISPATCH_CLEAR_EXPENSE",
            "SUPPLIER_CLAIM_RECOGNITION", "SUPPLIER_COMMERCIAL_REFUND", "SUPPLIER_CLAIM_WRITE_OFF", "SUPPLIER_COMMERCIAL_REFUND_VOID",
            "SUPPLIER_DISPATCH_LOSS","SUPPLIER_DISPATCH_LOSS_REVERSAL",
            "FIXED_ASSET_DEPRECIATION","FIXED_ASSET_DERECOGNITION","FIXED_ASSET_DEPRECIATION_REVERSAL")
        additions.forEach { kind ->
            val posted = report.copy(journals = listOf(report.journals.single().copy(kind = kind)))
            assertFalse(financeDeskLedgerMatches(posted, org, period, 0))
            assertTrue(financeDeskLedgerMatches(posted.copy(includedSources = report.includedSources + additions), org, period, 0))
            assertFalse(financeDeskLedgerMatches(posted.copy(includedSources = report.includedSources + additions + kind), org, period, 0))
        }
    }

    @Test fun carriedBalancesNeverClaimVerifiedOpeningOrFullIncomeStatement() {
        val row=FinanceDeskAccountBalanceDto(account,"AR","Receivables","CUSTOMER_RECEIVABLE","EGP",
            "100","0","50","0","150","0")
        val sources=report.includedSources+financeSettlementTypes+financeEmployeeSettlementTypes
        val data=FinanceDeskBalancesDto(org,period,"2026-11-01","2026-11-30",sources,1,"2026-10-01",false,
            "PRIOR_POSTED_MOVEMENTS_ONLY",false,false,listOf(row),
            listOf(FinanceDeskBalanceTotalDto("EGP","100","0","50","0","150","0",false,"0","0","0")),
            positions=listOf(FinanceDeskPositionDto("EGP","150","0","0","0","0",false)))
        assertTrue(financeDeskBalancesMatches(data,org,period))
        assertTrue(financeDeskBalancesMatches(data.copy(includedSources=sources+"SUPPLIER_PAYMENT_RETURN"),org,period))
        assertFalse(financeDeskBalancesMatches(data.copy(isCompanyWideTrialBalance=true),org,period))
        assertFalse(financeDeskBalancesMatches(data.copy(openingBasis="VERIFIED_OPENING"),org,period))
        assertFalse(financeDeskBalancesMatches(data.copy(isCompleteIncomeStatement=true),org,period))
        assertFalse(financeDeskBalancesMatches(data.copy(isCompleteBalanceSheet=true),org,period))
        assertFalse(financeDeskBalancesMatches(data.copy(isCompleteCashFlowStatement=true),org,period))
        assertFalse(financeDeskBalancesMatches(data.copy(positions=emptyList()),org,period))
        val bankRow=row.copy(accountKind="BANK_ASSET")
        val treasury=FinanceDeskTreasuryDto("EGP","BANK_ASSET","100","50","0","50","150",true)
        val source=FinanceDeskTreasurySourceDto("EGP","BANK_ASSET","BANK_ALLOCATION","50","0","OPERATING")
        val flow=FinanceDeskCashFlowDto("EGP","100","150","50","0","0","50",true,
            listOf(FinanceDeskCashFlowCategoryDto("OPERATING","50","0","50")))
        val cash=data.copy(rows=listOf(bankRow),treasury=listOf(treasury),treasurySources=listOf(source),cashFlow=listOf(flow))
        assertTrue(financeDeskBalancesMatches(cash,org,period))
        assertFalse(financeDeskBalancesMatches(cash.copy(cashFlow=emptyList()),org,period))
        assertFalse(financeDeskBalancesMatches(cash.copy(treasurySources=listOf(source.copy(sourceKind="BANK_VOID"))),org,period))
        assertFalse(financeDeskBalancesMatches(data.copy(periodId=journal),org,period))
        val recorded=data.copy(openingBasis="RECORDED_OPENING_PLUS_PRIOR_MOVEMENTS",recordedOpeningCurrencies=listOf("EGP"),includedSources=sources+"OPENING_BALANCE")
        assertTrue(financeDeskBalancesMatches(recorded,org,period))
        assertFalse(financeDeskBalancesMatches(recorded.copy(recordedOpeningCurrencies=emptyList()),org,period))
    }

    @Test fun reportCannotBeMisrepresentedAsCompanyWideOrCrossScope() {
        assertTrue(financeDeskLedgerMatches(report,org,period,0))
        assertFalse(financeDeskLedgerMatches(report.copy(organizationId=journal),org,period,0))
        assertFalse(financeDeskLedgerMatches(report.copy(isCompanyWideTrialBalance=true),org,period,0))
        assertFalse(financeDeskLedgerMatches(report.copy(includedSources=listOf("AP")),org,period,0))
        assertFalse(financeDeskLedgerMatches(report.copy(offset=50),org,period,0))
        assertFalse(financeDeskLedgerMatches(report.copy(currencyTotals=emptyList()),org,period,0))
    }
}
