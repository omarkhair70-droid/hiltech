package com.hiltech.server.finance

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FinancePeriodReadinessTest {
    private fun checks(ended:Boolean=true,structural:Boolean=true,journals:Long=5,invalid:Long=0,
        earlierInvalid:Long=0,gaps:Boolean=false,earlierOpen:Long=0,unbalanced:Long=0,missingOpenings:Long=0,
        positionExceptions:Long=0,cashExceptions:Long=0)=financePeriodDiagnosticChecks(ended,structural,journals,invalid,
        earlierInvalid,gaps,earlierOpen,unbalanced,missingOpenings,positionExceptions,cashExceptions).associateBy{it.code}

    @Test fun balancedPostingDoesNotCertifyCompleteClose(){
        val r=checks()
        assertEquals("PASS",r.getValue("POSTED_JOURNAL_INTEGRITY").state)
        assertEquals("PASS",r.getValue("POSTED_TRIAL_BALANCE").state)
        listOf("PERIOD_END_INVENTORY","SUBLEDGER_COMPLETENESS","COMPANY_CLOSE_CERTIFICATION").forEach{
            assertEquals("NOT_VERIFIED",r.getValue(it).state)
        }
    }
    @Test fun aggregateBalanceCannotHideJournalOrCalendarFailure(){
        val r=checks(ended=false,structural=false,invalid=2,earlierInvalid=1,gaps=true,earlierOpen=3)
        listOf("PERIOD_ENDED","POSTED_JOURNAL_INTEGRITY","PRIOR_JOURNAL_INTEGRITY","PERIOD_CONTINUITY").forEach{
            assertEquals("BLOCKED",r.getValue(it).state)
        }
        assertEquals("PASS",r.getValue("POSTED_TRIAL_BALANCE").state)
        assertEquals(2L,r.getValue("POSTED_JOURNAL_INTEGRITY").count)
        assertEquals("REVIEW",r.getValue("PRIOR_PERIOD_CLOSURES").state)
    }
    @Test fun absentActivityAndOpeningBasisAreNotSuccess(){
        val empty=checks(journals=0)
        listOf("RECORDED_ACTIVITY","POSTED_TRIAL_BALANCE","RECORDED_OPENING_BASIS").forEach{
            assertEquals("REVIEW",empty.getValue(it).state)
        }
        val r=checks(unbalanced=1,missingOpenings=1,positionExceptions=1,cashExceptions=1)
        assertEquals("BLOCKED",r.getValue("POSTED_TRIAL_BALANCE").state)
        listOf("RECORDED_OPENING_BASIS","RECORDED_POSITION_EQUATION","RECORDED_CASH_CLASSIFICATION").forEach{
            assertEquals("REVIEW",r.getValue(it).state)
        }
    }
}
