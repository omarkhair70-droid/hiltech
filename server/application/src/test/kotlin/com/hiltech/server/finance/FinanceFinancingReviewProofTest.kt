package com.hiltech.server.finance

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

class FinanceFinancingReviewProofTest{
    @Test fun exactVerifiedBytesRequired(){
        val bytes="abc".toByteArray(Charsets.UTF_8)
        val sha="ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(financingReviewBytesMatch(bytes,3,sha))
        assertFalse(financingReviewBytesMatch(bytes,2,sha))
        assertFalse(financingReviewBytesMatch("abd".toByteArray(),3,sha))
        assertFalse(financingReviewBytesMatch(bytes,3,"0".repeat(64)))
    }
}
