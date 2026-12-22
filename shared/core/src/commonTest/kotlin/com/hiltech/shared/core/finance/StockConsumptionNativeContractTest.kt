package com.hiltech.shared.core.finance

import kotlin.test.*

class StockConsumptionNativeContractTest{
    private val id="aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val other="11111111-2222-4333-8444-555555555555"
    private val b=StockConsumptionBasisDto(id,id,other,id,id,id,id,"SYNTH","Synthetic cable","2","M","20","EGP",id,
        "Synthetic inventory","2026-11-23","SYNTHETIC-COST-REFERENCE")
    private val period=FinanceDeskPeriodDto(id,"2026-11-01","2026-11-30","OPEN")
    private val choice=FinanceSettlementAccountChoiceDto(other,"SYNTH-EXP","Synthetic project expense","EXPENSE")
    @Test fun onlyApprovedExpenseAndOpenPeriodAreChoices(){
        val w=StockConsumptionWorkDto(b,period,listOf(choice),false,state="AVAILABLE")
        assertTrue(stockConsumptionWorkMatches(w,id,id))
        assertFalse(stockConsumptionWorkMatches(w,other,id))
        assertFalse(stockConsumptionWorkMatches(w.copy(expenseChoices=listOf(choice.copy(accountKind="FIXED_ASSET"))),id,id))
        assertFalse(stockConsumptionWorkMatches(w.copy(period=period.copy(state="CLOSED")),id,id))
        assertFalse(stockConsumptionWorkMatches(w.copy(state="POSTED"),id,id))
        assertFalse(stockConsumptionWorkMatches(w.copy(basis=b.copy(amount="0")),id,id))
    }
}
