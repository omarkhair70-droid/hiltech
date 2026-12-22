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

class FinanceStockConsumptionAuthorityTest {
    private val actor=UUID.randomUUID()
    private val org=UUID.randomUUID()
    private val now=Instant.parse("2026-11-29T07:00:00Z")
    private val approvals=Mockito.mock(ApprovalPersistencePort::class.java)
    private val operational=Mockito.mock(OperationalAuthorityPort::class.java)
    private val env=MockEnvironment().withProperty("hiltech.finance.ap-posting.enabled","true")
    private val subject=FinanceStockConsumptionSubject(Mockito.mock(JdbcTemplate::class.java),approvals,env,
        Clock.fixed(now,ZoneOffset.UTC),operational)
    private val property="hiltech.finance.stock-consumption.operator-authority-key"
    private val key="SYNTH_STOCK_CONSUMPTION_POST"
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
        env.setProperty("hiltech.finance.stock-consumption.enabled","true")
        assertFalse(subject.allowed(actor,org,true))
        Mockito.verifyNoInteractions(approvals,operational)
    }
    @Test fun explicitBindingIsNotEnoughWithoutCanonicalPostingAuthority(){
        env.setProperty("hiltech.finance.stock-consumption.enabled","true")
        allowExplicit()
        assertFalse(subject.allowed(actor,org,true))
        val role=OperationalResponsibility.FINANCE_PAYABLE_POST
        Mockito.`when`(operational.current(actor,org,role,now)).thenReturn(
            OperationalAuthorityProof(UUID.randomUUID(),org,role.name,1L,OperationalAuthorityOrigin.OPERATIONAL))
        assertTrue(subject.allowed(actor,org,true))
        assertFalse(subject.allowed(actor,org,false))
    }
    @Test fun crossCompanyBindingAndAbsentMembershipAreDenied(){
        env.setProperty("hiltech.finance.stock-consumption.enabled","true")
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
}
