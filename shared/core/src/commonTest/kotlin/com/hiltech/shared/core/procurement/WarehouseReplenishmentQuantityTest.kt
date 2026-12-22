package com.hiltech.shared.core.procurement

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WarehouseReplenishmentQuantityTest {
    @Test
    fun quantitiesRespectCanonicalScaleAndCountableStock() {
        listOf("1", "4.0", "0.000001", "999999999999").forEach {
            assertTrue(warehouseReplenishmentQuantityValid(it), it)
        }
        listOf("", "0.000", "-1", "NaN", "Infinity", "1e2", "1.0000001", "1000000000000").forEach {
            assertFalse(warehouseReplenishmentQuantityValid(it), it)
        }
        assertTrue(warehouseReplenishmentQuantityValid("3.000", serialized = true))
        assertFalse(warehouseReplenishmentQuantityValid("3.001", serialized = true))
    }
}
