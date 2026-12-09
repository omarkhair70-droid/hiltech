package com.hiltech.shared.core.finance

import kotlin.test.*

class FinanceStockCurrentValuationContractTest {
    private val org="aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val item="11111111-2222-4333-8444-555555555555"
    private val account="22222222-3333-4444-8555-666666666666"
    private val row=FinanceStockCurrentItemDto(item,"CABLE","Synthetic cable","M","3.5","2","VALUED",0,0,0,0,
        listOf(FinanceStockCurrentAmountDto(account,"EGP","25.5")))
    private val balance=FinanceStockCurrentAccountDto(account,"INV","Inventory","EGP","25.5","25.500000","0")
    private val report=FinanceStockCurrentValuationDto(org,"2026-11-30T12:00:00Z",0,false,1,0,0,1,false,0,"RECORDED_MATCH",listOf(row),listOf(balance))

    @Test fun matchRequiresExactScopeAndCompleteCurrentSources(){
        assertTrue(financeStockCurrentValuationMatches(report,org,0))
        assertFalse(financeStockCurrentValuationMatches(report,item,0))
        assertFalse(financeStockCurrentValuationMatches(report,org,50))
        assertFalse(financeStockCurrentValuationMatches(report.copy(isHistoricalClosingValuation=true),org,0))
        assertFalse(financeStockCurrentValuationMatches(report.copy(unpostedMovementCount=1),org,0))
        val unresolved=row.copy(valuationState="UNRESOLVED_MOVEMENTS",unresolvedCount=1,amounts=null)
        val incomplete=report.copy(unresolvedItemCount=1,state="INCOMPLETE",records=listOf(unresolved))
        assertTrue(financeStockCurrentValuationMatches(incomplete,org,0))
        assertFalse(financeStockCurrentValuationMatches(incomplete.copy(records=listOf(unresolved.copy(amounts=listOf(FinanceStockCurrentAmountDto(account,"EGP","0"))))),org,0))
        assertFalse(financeStockCurrentValuationMatches(report.copy(records=listOf(row.copy(amounts=null))),org,0))
    }

    @Test fun exactSignedDifferencesAndCountsAreValidated(){
        assertTrue(stockValuationDifferenceValid("100.123456","101","0.876544"))
        assertTrue(stockValuationDifferenceValid("100","90","-10"))
        assertTrue(stockValuationDifferenceValid("100","-5","-105"))
        assertTrue(stockValuationDifferenceValid("999999999999999999.999999","1000000000000000000","0.000001"))
        assertFalse(stockValuationDifferenceValid("25.5","24.5","1"))
        assertFalse(stockValuationDifferenceValid("0","0","0.000001"))
        val different=report.copy(state="DIFFERENCE",differenceAccountCount=1,accounts=listOf(balance.copy(ledgerAmount="20.5",differenceToKnown="-5")))
        assertTrue(financeStockCurrentValuationMatches(different,org,0))
        assertFalse(financeStockCurrentValuationMatches(different.copy(differenceAccountCount=0),org,0))
    }
}
