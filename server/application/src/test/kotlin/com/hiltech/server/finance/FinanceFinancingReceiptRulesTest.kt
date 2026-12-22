package com.hiltech.server.finance

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class FinanceFinancingReceiptRulesTest {
    @Test fun positiveExactAmountOnly(){
        assertEquals("100.25",financingReceiptAmount("100.250000")?.toPlainString())
        for(bad in listOf("0","-1","1e3","1.0000001"," 1","1000000000000000000"))assertNull(financingReceiptAmount(bad))
    }
    @Test fun exactReviewFingerprintChangesWithBankEvidenceAgreementOrReviewer(){
        val org=UUID.randomUUID();val source=UUID.randomUUID();val bank=UUID.randomUUID()
        val evidence=UUID.randomUUID();val reviewer=UUID.randomUUID()
        fun version(s:UUID=source,b:UUID=bank,e:UUID=evidence,r:UUID=reviewer,amount:String="100")=
            financingReviewVersion(org,s,b,e,r,amount,1L)
        val first=version()
        assertTrue(first>0);assertEquals(first,version())
        assertNotEquals(first,version(s=UUID.randomUUID()))
        assertNotEquals(first,version(b=UUID.randomUUID()))
        assertNotEquals(first,version(e=UUID.randomUUID()))
        assertNotEquals(first,version(r=UUID.randomUUID()))
        assertNotEquals(first,version(amount="99"))
    }
}
