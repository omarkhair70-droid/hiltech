package com.hiltech.server.finance

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class FinanceStocktakePostingGateTest {
    private val org=UUID.randomUUID()
    private val actor=UUID.randomUUID()
    private val preparer=UUID.randomUUID()
    private val id=UUID.randomUUID()
    private val adjustment=UUID.randomUUID()
    private val period=FinanceDeskPeriod(UUID.randomUUID(),"2026-11-01","2026-11-30","OPEN")
    private val inventory=UUID.randomUUID()
    private val other=UUID.randomUUID()
    private val snapshot=StocktakePostingSnapshot(org,id,adjustment,period.id,preparer,"SHORTAGE",other,inventory,"20","EGP","COST-REF","TREATMENT-REF")
    private val source=FinanceSettlementSource("STOCKTAKE_ADJUSTMENT",id,"ST",null,UUID.randomUUID(),"20.000000","EGP",
        "2026-11-29T10:00:00Z","Stocktake shortage","Synthetic cable",null,other,"Expense",inventory,"Inventory")
    private val request=FinanceSettlementPost(UUID.randomUUID(),"STOCKTAKE_ADJUSTMENT",id,"ST",period.id,other,inventory,"20.00","EGP")
    @Test fun exactIndependentPostingSource(){
        assertTrue(snapshot.matches(actor,org,source,period))
        assertFalse(snapshot.matches(preparer,org,source,period))
        assertFalse(snapshot.matches(actor,UUID.randomUUID(),source,period))
        assertFalse(snapshot.matches(actor,org,source.copy(amount="21"),period))
        assertFalse(snapshot.matches(actor,org,source.copy(currency="USD"),period))
        assertFalse(snapshot.matches(actor,org,source.copy(sourceId=UUID.randomUUID()),period))
        assertFalse(snapshot.matches(actor,org,source.copy(debitAccountId=inventory,creditAccountId=other),period))
        assertFalse(snapshot.matches(actor,org,source.copy(requiredDebitKind="COST"),period))
        assertFalse(snapshot.matches(actor,org,source,period.copy(state="CLOSED")))
        assertFalse(snapshot.matches(actor,org,source,period.copy(id=UUID.randomUUID())))
    }
    @Test fun shortageAndSurplusHaveDifferentFixedEntryDirection(){
        assertTrue(snapshot.matches(request))
        assertFalse(snapshot.matches(request.copy(amount="20.01")))
        assertFalse(snapshot.matches(request.copy(periodId=UUID.randomUUID())))
        assertFalse(snapshot.matches(request.copy(accountingTreatmentRef="CHANGED-TREATMENT")))
        val positive=snapshot.copy(direction="SURPLUS",debitAccountId=inventory,creditAccountId=other)
        assertFalse(positive.matches(request))
        assertTrue(positive.matches(request.copy(debitAccountId=inventory,creditAccountId=other)))
    }
}
