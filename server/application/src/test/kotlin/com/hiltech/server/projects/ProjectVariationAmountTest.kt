package com.hiltech.server.projects

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ProjectVariationAmountTest {
    @Test
    fun preservesExactPositiveAndNegativeChanges() {
        assertEquals("125.2500", variationAmount(" 125.25 ")?.toPlainString())
        assertEquals("-125.2500", variationAmount("-125.2500")?.toPlainString())
        assertEquals("0.0000", variationAmount("0")?.toPlainString())
    }

    @Test
    fun refusesImplicitZeroAndRounding() {
        listOf("", "abc", "12,500", "0.00001", "1e3", "10000000000000000").forEach { assertNull(variationAmount(it)) }
    }
}
