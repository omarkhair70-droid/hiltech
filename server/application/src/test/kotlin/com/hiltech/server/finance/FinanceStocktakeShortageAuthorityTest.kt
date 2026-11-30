package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalAuthorityBindingSnapshot
import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.ApprovalPrincipalType
import com.hiltech.server.operationalaccess.OperationalAuthorityOrigin
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.OperationalAuthorityProof
import com.hiltech.server.operationalaccess.OperationalResponsibility
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.env.MockEnvironment
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class FinanceStocktakeShortageAuthorityTest {
    private val actor=UUID.randomUUID()
    private val org=UUID.randomUUID()
    private val now=Instant.parse("2026-11-29T07:00:00Z")
    private val approvals=Mockito.mock(ApprovalPersistencePort::class.java)
    private val operational=Mockito.mock(OperationalAuthorityPort::class.java)
    private val env=MockEnvironment().withProperty("hiltech.finance.ap-posting.enabled","true")
    private val subject=FinanceStocktakeShortageSubject(Mockito.mock(JdbcTemplate::class.java),approvals,env,
        Clock.fixed(now,ZoneOffset.UTC),operational)
    private val property="hiltech.finance.stocktake-posting.operator-authority-key"
    private val key="SYNTH_STOCKTAKE_POST"
    private fun allowExplicit(){
        env.setProperty(property,key)
        Mockito.`when`(approvals.isActiveOrganizationMember(org,actor,now)).thenReturn(true)
        val binding=ApprovalAuthorityBindingSnapshot(UUID.randomUUID(),org,key,ApprovalPrincipalType.USER,actor,
            now.minusSeconds(60),null,1L)
        Mockito.`when`(approvals.resolveCurrentAuthority(org,key,now)).thenReturn(binding)
        Mockito.`when`(approvals.actorMatchesAuthority(actor,binding,now)).thenReturn(true)
    }
    @Test fun disabledAndUnconfiguredNeverBecomePostingAuthority(){
        assertFalse(subject.allowed(actor,org,true))
        env.setProperty("hiltech.finance.stocktake-posting.enabled","true")
        assertFalse(subject.allowed(actor,org,true))
        Mockito.verifyNoInteractions(approvals,operational)
    }
    @Test fun explicitBindingIsNotEnoughWithoutCanonicalPostingAuthority(){
        env.setProperty("hiltech.finance.stocktake-posting.enabled","true")
        allowExplicit()
        assertFalse(subject.allowed(actor,org,true))
        val role=OperationalResponsibility.FINANCE_PAYABLE_POST
        Mockito.`when`(operational.current(actor,org,role,now)).thenReturn(
            OperationalAuthorityProof(UUID.randomUUID(),org,role.name,1L,OperationalAuthorityOrigin.OPERATIONAL))
        assertTrue(subject.allowed(actor,org,true))
        assertFalse(subject.allowed(actor,org,false))
    }
    @Test fun crossCompanyBindingAndAbsentMembershipAreDenied(){
        env.setProperty("hiltech.finance.stocktake-posting.enabled","true")
        allowExplicit()
        val role=OperationalResponsibility.FINANCE_PAYABLE_POST
        Mockito.`when`(operational.current(actor,org,role,now)).thenReturn(
            OperationalAuthorityProof(UUID.randomUUID(),org,role.name,1L,OperationalAuthorityOrigin.OPERATIONAL))
        val wrong=ApprovalAuthorityBindingSnapshot(UUID.randomUUID(),UUID.randomUUID(),key,ApprovalPrincipalType.USER,actor,
            now.minusSeconds(60),null,1L)
        Mockito.`when`(approvals.resolveCurrentAuthority(org,key,now)).thenReturn(wrong)
        Mockito.`when`(approvals.actorMatchesAuthority(actor,wrong,now)).thenReturn(true)
        assertFalse(subject.allowed(actor,org,true))
        Mockito.`when`(approvals.isActiveOrganizationMember(org,actor,now)).thenReturn(false)
        assertFalse(subject.allowed(actor,org,true))
    }

    @Test fun approvalSubjectBindsExactStocktakeSourceAndAccountingTreatment(){
        val b=StocktakeShortageBasis(org,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),
            UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),
            "CABLE","Cable","12","10","-2","M","40","EGP",UUID.randomUUID(),"Inventory","2026-11-29","COUNT-2026-29")
        val id=UUID.randomUUID()
        val period=UUID.randomUUID()
        val expense=UUID.randomUUID()
        val binding=StocktakeShortageBinding("SYNTH_STOCKTAKE_REVIEW",1,UUID.randomUUID(),1)
        fun version(basis:StocktakeShortageBasis=b,p:UUID=period,e:UUID=expense,ref:String="APPROVED-TREATMENT",
            preparer:UUID=actor,policy:StocktakeShortageBinding=binding)=
            stocktakeShortageVersion(basis,id,p,e,ref,preparer,policy)
        val expected=version()
        assertTrue(expected>0)
        assertEquals(expected,version())
        listOf(
            version(basis=b.copy(organizationId=UUID.randomUUID())),
            version(basis=b.copy(adjustmentId=UUID.randomUUID())),
            version(basis=b.copy(movementId=UUID.randomUUID())),
            version(basis=b.copy(flowId=UUID.randomUUID())),
            version(basis=b.copy(physicalApprovalId=UUID.randomUUID())),
            version(basis=b.copy(storageLocationId=UUID.randomUUID())),
            version(basis=b.copy(appliedBy=UUID.randomUUID())),
            version(basis=b.copy(rootJournalId=UUID.randomUUID())),
            version(basis=b.copy(countedQuantity="9",deltaQuantity="-3",amount="60")),
            version(basis=b.copy(amount="41")),
            version(basis=b.copy(currency="USD")),
            version(basis=b.copy(inventoryAccountId=UUID.randomUUID())),
            version(basis=b.copy(sourceReference="DIFFERENT-COUNT")),
            version(p=UUID.randomUUID()),
            version(e=UUID.randomUUID()),
            version(ref="OTHER-TREATMENT"),
            version(preparer=UUID.randomUUID()),
            version(policy=binding.copy(policyVersion=2)),
            version(policy=binding.copy(reviewerVersion=2))
        ).forEach{assertNotEquals(expected,it)}
        assertTrue(subject.supports("FINANCE_STOCKTAKE_POSTING"))
        assertFalse(subject.supports("FINANCE_STOCK_CONSUMPTION"))
        assertFalse(stocktakeShortageReferenceValid("short"))
        assertFalse(stocktakeShortageReferenceValid(" LEADING-SPACE"))
        assertTrue(stocktakeShortageReferenceValid("APPROVED-TREATMENT"))
    }
}
