package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalAuthorizationPort
import com.hiltech.server.approval.ApprovalCursorCodec
import com.hiltech.server.approval.ApprovalDecisionType
import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalReadService
import com.hiltech.server.approval.ApprovalRequestState
import com.hiltech.server.approval.ApprovalSubjectVersionGuard
import com.hiltech.server.approval.JdbcApprovalPersistence
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.operationalaccess.OperationalAuthorityOrigin
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.OperationalAuthorityProof
import com.hiltech.server.operationalaccess.OperationalResponsibility
import com.hiltech.server.platform.ProductApiException
import com.hiltech.server.platform.command.JdbcIdempotentCommandExecutor
import com.hiltech.server.security.AuthorizationProjectionIntentWriter
import com.hiltech.server.telemetry.HiltechTelemetryRuntime
import io.opentelemetry.api.OpenTelemetry
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class FinanceCompanyPeriodCertificationPostgresContractTest {
    @Test
    fun certificateRequiresIndependentApprovalAndBecomesStaleWhenItsBasisChanges() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
        val url=System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val pass=System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val files=System.getenv("HILTECH_MIGRATIONS_PATH") ?:
            Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".","database","migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,pass).locations("filesystem:$files").load().migrate()
        DriverManager.getConnection(url,user,pass).use { connection->
            val data=SingleConnectionDataSource(connection,true)
            val jdbc=JdbcTemplate(data)
            val transactions=DataSourceTransactionManager(data)
            val now=OffsetDateTime.parse("2026-12-05T12:00:00Z")
            val clock=Clock.fixed(now.toInstant(),ZoneOffset.UTC)
            val org=UUID.randomUUID()
            val period=UUID.randomUUID()
            val maker=UUID.randomUUID()
            val reviewer=UUID.randomUUID()
            val recorder=UUID.randomUUID()
            val assetProposal=UUID.randomUUID()
            val assetApproval=UUID.randomUUID()
            val assetBinding=UUID.randomUUID()
            val companyBinding=UUID.randomUUID()
            val companyPolicy="FINANCE_COMPANY_PERIOD_CERTIFICATION_REVIEW"
            val companyReviewer="FINANCE_COMPANY_PERIOD_CERTIFICATION_REVIEWER"
            val assetPolicy="FINANCE_ASSET_CERTIFICATION_REVIEW"
            val assetReviewer="FINANCE_ASSET_CERTIFICATION_REVIEWER"
            val access=Mockito.mock(ApprovalAuthorizationPort::class.java) { invocation ->
                invocation.arguments.firstOrNull()==reviewer
            }
            val scope=Mockito.mock(OperationalAuthorityPort::class.java) { invocation->
                val (actor,tenant,role)=invocation.arguments
                if(tenant==org && (actor==maker && role==OperationalResponsibility.FINANCE_PERIOD_CLOSE_PREPARE ||
                    actor==recorder && role==OperationalResponsibility.FINANCE_PERIOD_CLOSE_EXECUTE)) {
                    OperationalAuthorityProof(companyBinding,org,(role as OperationalResponsibility).name,1,OperationalAuthorityOrigin.OPERATIONAL)
                } else null
            }
            val approvals=JdbcApprovalPersistence(jdbc)
            val source=Mockito.spy(FinanceCompanyPeriodCertificationSource(jdbc,Mockito.mock(FinanceAccountingDeskService::class.java),
                StaticListableBeanFactory().getBeanProvider(FinanceAssetCertification::class.java),approvals,scope,MockEnvironment(),clock))
            val commands=JdbcIdempotentCommandExecutor(jdbc,transactions,clock,HiltechTelemetryRuntime(OpenTelemetry.noop(),{}))
            val engine=ApprovalEngineService(approvals,commands,AuthorizationProjectionIntentWriter {},access,
                ApprovalSubjectVersionGuard(source::isCurrent),AuditEventWriter.NOOP,ApplicationEventPublisher {},clock,
                decisionConstraints=listOf(source))
            val service=FinanceCompanyPeriodCertification(jdbc,source,engine,approvals,ApprovalReadService(approvals,access,
                ApprovalCursorCodec(""),clock),commands,AuditEventWriter.NOOP,clock)
            TransactionTemplate(transactions).executeWithoutResult { tx->
                tx.setRollbackOnly()
                jdbc.update("""INSERT INTO organization(id,organization_code,legal_name,display_name,organization_type,status,created_at)
                    VALUES (?,?,'Period certification proof','Period certification proof','HILTECH','ACTIVE',?)""",org,"PERIOD-$org",now)
                for(actor in listOf(maker,reviewer,recorder)) {
                    jdbc.update("""INSERT INTO user_identity(id,auth_provider,auth_subject,status,primary_organization_id,created_at)
                        VALUES (?,'synthetic',?,'ACTIVE',?,?)""",actor,actor.toString(),org,now)
                    jdbc.update("""INSERT INTO organization_membership(id,organization_id,user_identity_id,membership_type,state,valid_from)
                        VALUES (?,?,?,'EMPLOYEE','ACTIVE',?)""",UUID.randomUUID(),org,actor,now.minusDays(1))
                }
                jdbc.update("""INSERT INTO finance_gl_period(id,organization_id,date_start,date_end,state,approved_company_period_reference,created_at)
                    VALUES (?,?,'2026-11-01','2026-11-30','OPEN','SYNTHETIC-PERIOD',?)""",period,org,now.minusDays(10))
                for((policy,key,binding) in listOf(Triple(assetPolicy,assetReviewer,assetBinding),Triple(companyPolicy,companyReviewer,companyBinding))) {
                    jdbc.update("""INSERT INTO approval_authority_binding(id,organization_id,authority_key,principal_type,
                        principal_user_id,effective_from,created_by_user_id,created_at)
                        VALUES (?,?,?,'USER',?,?,?,?)""",binding,org,key,reviewer,now.minusDays(2),maker,now.minusDays(2))
                    jdbc.update("""INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,
                        approval_required,step_mode,authority_key,effective_from,created_by_user_id,created_at)
                        VALUES (?,?,?,1,'ACTIVE',true,'SINGLE',?,?,?,?)""",UUID.randomUUID(),org,policy,key,now.minusDays(2),maker,now.minusDays(2))
                }
                jdbc.update("""INSERT INTO finance_asset_certification_proposal(id,organization_id,period_id,operation_id,snapshot_sha256,
                    prepared_by,prepared_at,policy_version,reviewer_binding_id,reviewer_binding_version) VALUES (?,?,?,?,?,?,?,1,?,1)""",
                    assetProposal,org,period,UUID.randomUUID(),"a".repeat(64),maker,now.minusMinutes(5),assetBinding)
                jdbc.update("""INSERT INTO approval_request(id,organization_id,subject_type,subject_id,subject_version,policy_key,
                    policy_version,requester_user_id,state,reason_code,created_at,completed_at)
                    VALUES (?,?,'FINANCE_ASSET_CERTIFICATION',?,1,?,1,?,'APPROVED','SYNTHETIC_ASSET_REVIEW',?,?)""",
                    assetApproval,org,assetProposal,assetPolicy,maker,now.minusMinutes(5),now.minusMinutes(3))
                val step=UUID.randomUUID()
                val assignment=UUID.randomUUID()
                jdbc.update("INSERT INTO approval_step(id,approval_request_id,sequence_number,mode,authority_key,state) VALUES (?,?,1,'SINGLE',?,'COMPLETED')",
                    step,assetApproval,assetReviewer)
                jdbc.update("""INSERT INTO approval_assignment(id,approval_request_id,approval_step_id,principal_type,
                    principal_user_id,state,assigned_at,acted_at) VALUES (?,?,?,'USER',?,'ACTED',?,?)""",
                    assignment,assetApproval,step,reviewer,now.minusMinutes(5),now.minusMinutes(3))
                jdbc.update("""INSERT INTO approval_decision(id,approval_request_id,approval_assignment_id,actor_user_id,
                    decision,decided_at,subject_version,operation_id) VALUES (?,?,?,?,'APPROVE',?,1,?)""",
                    UUID.randomUUID(),assetApproval,assignment,reviewer,now.minusMinutes(3),UUID.randomUUID())
                val ledger=jdbc.queryForObject("SELECT snapshot_sha256 FROM finance_gl_period_integrity WHERE organization_id=? AND period_id=?",
                    String::class.java,org,period)!!
                val live=PeriodCertificateBasis(CompanyPeriodCertificationView(org,period,"2026-11-01","2026-11-30",
                    companyPeriodCertificationChecks.map {FinancePeriodReadinessCheck(it,"PASS",0)},"b".repeat(64),"RECONCILED",canRequest=true),
                    ledger,assetProposal,assetApproval)
                for(actor in listOf(maker,reviewer,recorder)) Mockito.doReturn(live).`when`(source).basis(actor,org,period)
                val request=CompanyPeriodCertificationRequest(UUID.randomUUID(),"b".repeat(64),"Synthetic period close evidence")
                assertThrows(ProductApiException::class.java) {service.request(reviewer,org,period,request,"period-proof")}
                val pending=service.request(maker,org,period,request,"period-proof")
                assertEquals("PENDING",pending.state)
                assertEquals(pending,service.request(maker,org,period,request,"period-proof"))
                val proposal=requireNotNull(pending.proposalId)
                val id=jdbc.queryForObject("SELECT id FROM approval_request WHERE subject_id=?",UUID::class.java,proposal)!!
                assertThrows(ProductApiException::class.java) {service.review(maker,id)}
                assertEquals(proposal,service.review(reviewer,id).proposalId)
                assertEquals(ApprovalRequestState.APPROVED,engine.decide(reviewer,UUID.randomUUID(),id,
                    ApprovalDecisionType.APPROVE,"Independent review","period-proof").state)
                val operation=UUID.randomUUID()
                assertThrows(ProductApiException::class.java) {service.record(reviewer,org,period,proposal,operation,"period-proof")}
                jdbc.execute("""
                    CREATE TEMP TABLE procurement_service_order (
                        id uuid,organization_id uuid,currency char(3),total_amount numeric);
                    CREATE TEMP TABLE procurement_service_acceptance (
                        id uuid,organization_id uuid,service_order_id uuid,evidence_sha256 char(64),outcome text,reviewed_at timestamptz)
                """.trimIndent())
                fun serviceBasis(): Pair<Long,String> = jdbc.query(
                    "SELECT unrecognized_count,fingerprint FROM finance_period_service_acceptance_basis(?,?,?)",
                    {row,_->row.getLong(1) to row.getString(2)},org,period,now,
                ).single()
                val emptyBasis=serviceBasis()
                val serviceOrder=UUID.randomUUID()
                jdbc.update("INSERT INTO procurement_service_order VALUES (?,?,'EGP',125)",serviceOrder,org)
                jdbc.update("INSERT INTO procurement_service_acceptance VALUES (?,?,?,?,?,?)",
                    UUID.randomUUID(),org,serviceOrder,"a".repeat(64),"ACCEPTED",now.minusDays(6))
                val accepted=serviceBasis()
                assertEquals(1L,accepted.first)
                assertNotEquals(emptyBasis.second,accepted.second)
                val priorToDeniedWrite=connection.setSavepoint()
                try {
                    assertThrows(DataIntegrityViolationException::class.java) {
                        jdbc.update("INSERT INTO finance_period_certification_record VALUES (?,?,?,?,?,?)",
                            proposal,UUID.randomUUID(),org,id,recorder,now)
                    }
                } finally {
                    connection.rollback(priorToDeniedWrite)
                    connection.releaseSavepoint(priorToDeniedWrite)
                }
                jdbc.update("INSERT INTO procurement_service_acceptance VALUES (?,?,?,?,?,?)",
                    UUID.randomUUID(),org,serviceOrder,"b".repeat(64),"REJECTED",now.minusDays(2))
                assertEquals(1L,serviceBasis().first)
                jdbc.update("INSERT INTO procurement_service_acceptance VALUES (?,?,?,?,?,?)",
                    UUID.randomUUID(),org,serviceOrder,"c".repeat(64),"NEEDS_REWORK",now.minusDays(5))
                assertEquals(0L,serviceBasis().first)
                assertNotEquals(accepted.second,serviceBasis().second)
                assertEquals("CERTIFIED",service.record(recorder,org,period,proposal,operation,"period-proof").state)
                assertEquals(proposal,service.record(recorder,org,period,proposal,operation,"period-proof").recordedId)
                assertEquals(proposal,source.currentRecorded(org,period,ledger)?.id)
                Mockito.doReturn(live.copy(view=live.view.copy(snapshot="c".repeat(64)))).`when`(source).basis(maker,org,period)
                assertEquals("RECONCILED",service.view(maker,org,period).state)
                assertFalse(service.view(maker,org,period).canRecord)
                assertNull(source.currentRecorded(org,period,ledger))
            }
        }
    }
}
