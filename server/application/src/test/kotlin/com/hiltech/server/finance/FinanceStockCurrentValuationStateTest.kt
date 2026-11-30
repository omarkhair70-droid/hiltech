package com.hiltech.server.finance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FinanceStockCurrentValuationStateTest {
    @Test fun incompleteSourcesCannotBeCalledReconciled(){
        assertEquals("INCOMPLETE",stockCurrentReconciliationState(2,1,0,1,0))
        assertEquals("INCOMPLETE",stockCurrentReconciliationState(2,0,1,1,0))
        assertEquals("INCOMPLETE",stockCurrentReconciliationState(2,1,0,1,1))
        assertEquals("DIFFERENCE",stockCurrentReconciliationState(2,0,0,1,1))
        assertEquals("NO_RECORDED_BASIS",stockCurrentReconciliationState(0,0,0,0,0))
        assertEquals("NO_RECORDED_BASIS",stockCurrentReconciliationState(0,0,0,1,0))
        assertEquals("RECORDED_MATCH",stockCurrentReconciliationState(2,0,0,1,0))
    }
}
