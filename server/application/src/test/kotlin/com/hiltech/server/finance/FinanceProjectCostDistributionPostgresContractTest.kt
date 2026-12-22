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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class FinanceProjectCostDistributionPostgresContractTest {
    @Test
    fun approvedProjectSharesUseOnePostedLineAndCorrectionsKeepItsAuditHistory() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
        val url=System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val pass=System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".","database","migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,pass).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url,user,pass).use { connection->
            val data=SingleConnectionDataSource(connection,true)
            val jdbc=JdbcTemplate(data)
            val transactions=DataSourceTransactionManager(data)
            val now=OffsetDateTime.parse("2026-12-05T12:00:00Z")
            val clock=Clock.fixed(now.toInstant(),ZoneOffset.UTC)
            val org=UUID.randomUUID()
            val maker=UUID.randomUUID()
            val reviewer=UUID.randomUUID()
            val recorder=UUID.randomUUID()
            val firstProject=UUID.randomUUID()
            val secondProject=UUID.randomUUID()
            val period=UUID.randomUUID()
            val account=UUID.randomUUID()
            val journal=UUID.randomUUID()
            val binding=UUID.randomUUID()
            val key="FINANCE_PROJECT_COST_DISTRIBUTION_REVIEW"
            val authority="FINANCE_PROJECT_COST_DISTRIBUTION_REVIEWER"
            val access=Mockito.mock(ApprovalAuthorizationPort::class.java) { invocation ->
                invocation.arguments.firstOrNull()==reviewer
            }
            val approvals=JdbcApprovalPersistence(jdbc)
            val read=ApprovalReadService(approvals,access,ApprovalCursorCodec(""),clock)
            val scope=Mockito.mock(OperationalAuthorityPort::class.java) { invocation ->
                val (actor,tenant,role)=invocation.arguments
                if(tenant==org && (actor==maker && role==OperationalResponsibility.FINANCE_PROJECT_COST_PREPARE ||
                    actor==recorder && role==OperationalResponsibility.FINANCE_PROJECT_COST_POST)) {
                    OperationalAuthorityProof(binding,org,(role as OperationalResponsibility).name,1,
                        OperationalAuthorityOrigin.OPERATIONAL)
                } else null
            }
            val commands=JdbcIdempotentCommandExecutor(jdbc,transactions,clock,HiltechTelemetryRuntime(OpenTelemetry.noop(),{}))
            val source=FinanceProjectCostDistributionSource(jdbc,approvals,clock)
            val engine=ApprovalEngineService(approvals,commands,AuthorizationProjectionIntentWriter {},access,
                ApprovalSubjectVersionGuard(source::isCurrent),AuditEventWriter.NOOP,ApplicationEventPublisher {},clock,
                decisionConstraints=listOf(source))
            val service=FinanceProjectCostDistribution(jdbc,source,approvals,read,engine,commands,AuditEventWriter.NOOP,clock,
                MockEnvironment().withProperty("hiltech.finance.project-sources.enabled","true"),scope)

            TransactionTemplate(transactions).executeWithoutResult { tx->
                tx.setRollbackOnly()
                jdbc.execute("CREATE TEMP TABLE finance_project_cost_ledger_line (LIKE public.finance_project_cost_ledger_line)")
                // Synthetic input ledgers. Approval decisions and distribution posting use the real tables and guards.
                jdbc.execute("""
                    CREATE TEMP TABLE finance_ap_posted_journal (id uuid PRIMARY KEY, organization_id uuid);
                    CREATE TEMP TABLE finance_ap_journal_reversal
                        (id uuid PRIMARY KEY, organization_id uuid, original_journal_id uuid, target_period_id uuid, currency char(3));
                    CREATE TEMP TABLE finance_ap_journal_reversal_line
                        (reversal_id uuid, organization_id uuid, line_number integer, gl_account_id uuid, amount numeric);
                    CREATE TEMP TABLE finance_ap_project_reversal_attribution
                        (organization_id uuid, reversal_id uuid, PRIMARY KEY (organization_id,reversal_id));
                """.trimIndent())
                for(view in listOf("finance_project_distributed_cost_line","finance_project_cost_distribution_reconciliation")) {
                    val sql=jdbc.queryForObject("SELECT pg_get_viewdef('public.$view'::regclass)",String::class.java)!!
                    jdbc.execute("CREATE TEMP VIEW $view AS "+sql.replace("public.",""))
                }
                jdbc.update("""INSERT INTO organization(id,organization_code,legal_name,display_name,organization_type,status,created_at)
                    VALUES (?,?,'Project allocation proof','Project allocation proof','HILTECH','ACTIVE',?)""",org,"COST-$org",now)
                for(actor in listOf(maker,reviewer,recorder)) {
                    jdbc.update("""INSERT INTO user_identity(id,auth_provider,auth_subject,status,primary_organization_id,created_at)
                        VALUES (?,'synthetic',?,'ACTIVE',?,?)""",actor,actor.toString(),org,now)
                    jdbc.update("""INSERT INTO organization_membership(id,organization_id,user_identity_id,membership_type,state,valid_from)
                        VALUES (?,?,?,'EMPLOYEE','ACTIVE',?)""",UUID.randomUUID(),org,actor,now.minusDays(1))
                }
                for((project,code) in listOf(firstProject to "PROJ-FIRST",secondProject to "PROJ-SECOND")) {
                    jdbc.update("""INSERT INTO project(id,organization_id,project_code,name,client_organization_id,
                        lifecycle_state,currency_code,created_at,created_by,updated_at,source_type)
                        VALUES (?,?,?,?,?,'DRAFT','EGP',?,?,?,'INTERNAL')""",project,org,code,code,org,now,maker,now)
                }
                jdbc.update("""INSERT INTO finance_gl_account(id,organization_id,account_code,account_name,account_kind,
                    currency,state,approved_company_chart_reference,created_at)
                    VALUES (?,?,'OPS-EXP','Synthetic expense','EXPENSE','EGP','APPROVED','TEST-APPROVED-CHART',?)""",account,org,now)
                jdbc.update("""INSERT INTO finance_gl_period(id,organization_id,date_start,date_end,state,approved_company_period_reference,created_at)
                    VALUES (?,?,'2026-12-01','2026-12-31','OPEN','SYNTHETIC-PERIOD',?)""",period,org,now)
                jdbc.update("""INSERT INTO finance_project_cost_ledger_line VALUES
                    (?,?,'FIXED_ASSET',?,'EGP',1,?,'EXPENSE','OPS-EXP',100,1,0),
                    (?,?,'FIXED_ASSET',?,'EGP',2,?,'EXPENSE','OPS-EXP',50,-1,1)""",org,period,journal,account,org,period,journal,account)
                jdbc.update("""INSERT INTO approval_authority_binding(id,organization_id,authority_key,principal_type,
                    principal_user_id,effective_from,created_by_user_id,created_at)
                    VALUES (?,?,?,'USER',?,?,?,?)""",binding,org,authority,reviewer,now.minusDays(1),maker,now)
                jdbc.update("""INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,
                    approval_required,step_mode,authority_key,effective_from,created_by_user_id,created_at)
                    VALUES (?,?,?,1,'ACTIVE',true,'SINGLE',?,?,?,?)""",UUID.randomUUID(),org,key,authority,now.minusDays(1),maker,now)
                val expense=service.page(maker,org,0).lines.single()
                assertEquals(1,expense.key.lineNumber)
                assertThrows(ProductApiException::class.java) {service.page(reviewer,org,0)}
                assertThrows(ProductApiException::class.java) {service.page(maker,UUID.randomUUID(),0)}
                val first=ProjectCostDistributionRequest(UUID.randomUUID(),expense.key,null,"Approved pool test",
                    "Synthetic measured hours across projects",listOf(ProjectCostSplitInput(firstProject,"30"),ProjectCostSplitInput(secondProject,"70")))
                val pending=service.request(maker,org,first,"project-cost-proof")
                assertEquals("PENDING",pending.state)
                assertEquals(pending,service.request(maker,org,first,"project-cost-proof"))
                assertFalse(service.page(recorder,org,0).records.single().canPost)

                fun approve(record: ProjectCostDistributionView) {
                    val id=jdbc.queryForObject("SELECT id FROM approval_request WHERE organization_id=? AND subject_id=?",
                        UUID::class.java,org,record.id)!!
                    assertThrows(ProductApiException::class.java) {service.review(maker,id)}
                    assertEquals(record.splits,service.review(reviewer,id).splits)
                    assertEquals(ApprovalRequestState.APPROVED,engine.decide(reviewer,UUID.randomUUID(),id,
                        ApprovalDecisionType.APPROVE,"Independent distribution review","project-cost-proof").state)
                }
                approve(pending)
                val action=UUID.randomUUID()
                assertThrows(ProductApiException::class.java) {service.post(reviewer,org,pending.id,action,"project-cost-proof")}
                val posted=service.post(recorder,org,pending.id,action,"project-cost-proof")
                assertEquals("ACTIVE",posted.state)
                assertEquals(posted,service.post(recorder,org,pending.id,action,"project-cost-proof"))
                assertEquals(listOf(BigDecimal("30.000000"),BigDecimal("70.000000")),jdbc.query(
                    "SELECT allocated_cost FROM finance_project_distributed_cost_line WHERE organization_id=? ORDER BY allocated_cost",
                    {rs,_->rs.getBigDecimal(1)},org))
                assertEquals(0,jdbc.queryForObject("""SELECT lines_needing_attribution FROM finance_project_cost_distribution_reconciliation
                    WHERE organization_id=? AND period_id=? AND currency='EGP'""",Int::class.java,org,period))
                val correction=service.request(maker,org,first.copy(operationId=UUID.randomUUID(),replaces=pending.id,
                    reason="Cancel superseded shared cost allocation",splits=emptyList()),"project-cost-proof")
                approve(correction)
                assertEquals("VOIDED",service.post(recorder,org,correction.id,UUID.randomUUID(),"project-cost-proof").state)
                assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM finance_project_distributed_cost_line WHERE organization_id=?",
                    Int::class.java,org))
                assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM finance_project_cost_distribution_posted WHERE organization_id=?",
                    Int::class.java,org))
                assertEquals(1,jdbc.queryForObject("""SELECT lines_needing_attribution FROM finance_project_cost_distribution_reconciliation
                    WHERE organization_id=? AND period_id=? AND currency='EGP'""",Int::class.java,org,period))

                val original = UUID.randomUUID()
                val reversal = UUID.randomUUID()
                val legacyReversal = UUID.randomUUID()
                val reversalPeriod = UUID.randomUUID()
                jdbc.update("INSERT INTO finance_ap_posted_journal VALUES (?,?)", original, org)
                jdbc.update("""INSERT INTO finance_gl_period(id,organization_id,date_start,date_end,state,approved_company_period_reference,created_at)
                    VALUES (?,?,'2027-01-01','2027-01-31','OPEN','SYNTHETIC-REVERSAL-PERIOD',?)""", reversalPeriod, org, now)
                jdbc.update("INSERT INTO finance_ap_journal_reversal VALUES (?,?,?,?,'EGP')", legacyReversal, org, UUID.randomUUID(), reversalPeriod)
                jdbc.execute("""CREATE TRIGGER register_fixture_ap_reversal AFTER INSERT ON finance_ap_journal_reversal
                    FOR EACH ROW EXECUTE FUNCTION register_ap_project_reversal_attribution()""")
                jdbc.update("""INSERT INTO finance_project_cost_ledger_line VALUES
                    (?,?,'AP',?,'EGP',1,?,'EXPENSE','OPS-EXP',100,1,0),
                    (?,?,'AP_REVERSAL',?,'EGP',1,?,'EXPENSE','OPS-EXP',100,-1,0),
                    (?,?,'AP_REVERSAL',?,'EGP',1,?,'EXPENSE','OPS-EXP',100,-1,0)""",
                    org, period, original, account, org, reversalPeriod, reversal, account, org, reversalPeriod, legacyReversal, account)
                val originalInput = first.copy(operationId = UUID.randomUUID(), line = ProjectCostLineKey(period, "AP", original, 1))
                val originalDistribution = service.request(maker, org, originalInput, "project-cost-proof")
                approve(originalDistribution)
                service.post(recorder, org, originalDistribution.id, UUID.randomUUID(), "project-cost-proof")
                val pendingReplacement = service.request(maker, org, originalInput.copy(operationId = UUID.randomUUID(),
                    replaces = originalDistribution.id, splits = listOf(ProjectCostSplitInput(firstProject, "100"))), "project-cost-proof")
                approve(pendingReplacement)
                jdbc.update("INSERT INTO finance_ap_journal_reversal VALUES (?,?,?,?,'EGP')", reversal, org, original, reversalPeriod)
                jdbc.update("INSERT INTO finance_ap_journal_reversal_line VALUES (?,?,1,?,100)", reversal, org, account)
                assertEquals(listOf(BigDecimal("-70.000000"), BigDecimal("-30.000000")), jdbc.query(
                    "SELECT allocated_cost FROM finance_project_distributed_cost_line WHERE organization_id=? AND journal_id=? ORDER BY allocated_cost",
                    { rs, _ -> rs.getBigDecimal(1) }, org, reversal))
                val available = service.page(maker, org, 0).lines.map { it.key.journalId }
                assertFalse(original in available)
                assertFalse(reversal in available)
                assertTrue(legacyReversal in available)
                assertThrows(ProductApiException::class.java) {
                    service.post(recorder, org, pendingReplacement.id, UUID.randomUUID(), "project-cost-proof")
                }
            }
        }
    }
}
