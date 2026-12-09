package com.hiltech.server.warehouse

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SupplierReturnQuantityTest {
    @Test fun exactDecimalPartialQuantitiesArePreserved() {
        assertEquals("0.123456", supplierReturnQuantity(" 0.123456 ")?.toPlainString())
        assertEquals("99999999999999.999999", supplierReturnQuantity("99999999999999.999999")?.toPlainString())
    }

    @Test fun malformedOrOutOfRangeQuantitiesAreDenied() {
        listOf("0","-1","+1","1e2","1,000",".1","0.0000001","100000000000000").forEach {
            assertNull(supplierReturnQuantity(it))
        }
    }
}
