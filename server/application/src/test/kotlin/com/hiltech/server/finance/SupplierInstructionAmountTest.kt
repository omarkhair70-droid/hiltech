package com.hiltech.server.finance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SupplierInstructionAmountTest {
    @Test
    fun amountsPreserveAllSupportedTransactionPrecision() {
        assertEquals("100.123456", supplierInstructionAmount(" 100.123456 ")?.toPlainString())
        assertEquals("999999999999999999.999999", supplierInstructionAmount("999999999999999999.999999")?.toPlainString())
    }

    @Test
    fun malformedNegativeOverflowAndZeroCannotAuthorizePayment() {
        listOf("0", "-1", "+4", "1,000", "1E2", ".2", "0.0000001", "1000000000000000000").forEach {
            assertNull(supplierInstructionAmount(it))
        }
    }
}
