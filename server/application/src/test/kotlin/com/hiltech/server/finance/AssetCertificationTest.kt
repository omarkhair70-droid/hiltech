package com.hiltech.server.finance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class AssetCertificationTest {
    @Test
    fun matchesSeparateCurrenciesAndDoesNotCancelDifferencesBetweenAccounts() {
        val gross = UUID.randomUUID()
        val accumulated = UUID.randomUUID()
        fun account(id: UUID, kind: String, currency: String, debit: String, credit: String) =
            FinanceDeskAccountBalance(id,"CODE","Asset",kind,currency,"0","0",debit,credit,debit,credit)
        val book = listOf(
            AssetRegisterAmount(AssetCertificationAccount(gross,"EGP","FIXED_ASSET"),"100.00".toBigDecimal()),
            AssetRegisterAmount(AssetCertificationAccount(accumulated,"EGP","ACCUMULATED_DEPRECIATION"),"30".toBigDecimal()),
            AssetRegisterAmount(AssetCertificationAccount(gross,"USD","FIXED_ASSET"),"55".toBigDecimal()),
        )
        val gl = listOf(account(gross,"FIXED_ASSET","EGP","100","0"),
            account(accumulated,"ACCUMULATED_DEPRECIATION","EGP","0","30"),
            account(gross,"FIXED_ASSET","USD","55.00","0"))
        val (rows,matches) = matchAssetRegister(book,gl)
        assertTrue(matches)
        assertEquals(listOf("30","100","55"),rows.map { it.ledgerAmount })
        assertFalse(matchAssetRegister(book,listOf(account(gross,"FIXED_ASSET","EGP","105","0"),
            account(accumulated,"ACCUMULATED_DEPRECIATION","EGP","0","35"),gl.last())).second)
        assertFalse(matchAssetRegister(book,gl.take(2)).second)
        assertFalse(matchAssetRegister(emptyList(),emptyList()).second)
    }
}
