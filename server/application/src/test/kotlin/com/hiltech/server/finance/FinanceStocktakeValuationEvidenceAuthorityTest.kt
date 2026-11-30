package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.documents.FinanceStocktakeValuationTarget
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.env.MockEnvironment
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class FinanceStocktakeValuationEvidenceAuthorityTest {
    private val jdbc=Mockito.mock(JdbcTemplate::class.java)
    private val approvals=Mockito.mock(ApprovalPersistencePort::class.java)
    private val operational=Mockito.mock(OperationalAuthorityPort::class.java)
    private val env=MockEnvironment()
    private val subject=FinanceStocktakeShortageSubject(jdbc,approvals,env,
        Clock.fixed(Instant.parse("2026-11-29T07:00:00Z"),ZoneOffset.UTC),operational)
    private val service=FinanceStocktakeValuationEvidence(jdbc,subject,env)
    private val target=FinanceStocktakeValuationTarget(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID())
    private val actor=UUID.randomUUID()
    private val flag="hiltech.finance.stocktake-posting.surplus-evidence.enabled"

    @Test fun privateValuationRequiresExplicitRouteAndFinanceAuthority(){
        assertFalse(service.canReserve(actor,target))
        assertFalse(service.canAccess(actor,target))
        env.setProperty(flag,"true")
        assertFalse(service.canReserve(actor,target))
        assertFalse(service.canAccess(actor,target))
        env.setProperty("hiltech.finance.stocktake-posting.enabled","true")
        env.setProperty("hiltech.finance.ap-posting.enabled","true")
        assertFalse(service.canReserve(actor,target))
        assertFalse(service.canAccess(actor,target))
        Mockito.verifyNoInteractions(jdbc,approvals,operational)
    }

    @Test fun physicalApplierCannotPrepareTheValuationDocument(){
        env.setProperty(flag,"true")
        env.setProperty("hiltech.finance.stocktake-posting.enabled","true")
        env.setProperty("hiltech.finance.ap-posting.enabled","true")
        assertFalse(service.canReserve(target.appliedBy,target))
        assertFalse(service.canAccess(target.appliedBy,target))
        Mockito.verifyNoInteractions(jdbc,approvals,operational)
    }

    @Test fun malformedDigestCannotBecomeAReadyValuation(){
        assertFalse(service.evidenceReady(actor,target.organizationId,target.id,UUID.randomUUID(),"wrong"))
        assertFalse(service.evidenceReady(actor,target.organizationId,target.id,UUID.randomUUID(),"A".repeat(64)))
        Mockito.verifyNoInteractions(jdbc,approvals,operational)
    }
}
