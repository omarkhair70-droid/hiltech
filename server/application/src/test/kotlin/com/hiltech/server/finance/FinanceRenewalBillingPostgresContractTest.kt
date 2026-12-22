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
import com.hiltech.server.commercial.CommercialAccess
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class FinanceRenewalBillingPostgresContractTest {
    @ParameterizedTest
    @ValueSource(booleans=[true,false])
    fun signedRenewalAndTerminationKeepExactApprovalAndSettlementBoundaries(useFinalInvoice: Boolean) {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
        val url=System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val pass=System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations=Path.of(System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toString()).toAbsolutePath()
        Flyway.configure().dataSource(url,user,pass).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url,user,pass).use { connection ->
            val dataSource=SingleConnectionDataSource(connection,true)
            val jdbc=JdbcTemplate(dataSource)
            val transactions=DataSourceTransactionManager(dataSource)
            val clock=Clock.fixed(OffsetDateTime.parse("2026-12-05T12:00:00Z").toInstant(),ZoneOffset.UTC)
            val now=clock.instant().atOffset(ZoneOffset.UTC)
            val org=UUID.randomUUID()
            val maker=UUID.randomUUID()
            val reviewer=UUID.randomUUID()
            val opportunity=UUID.randomUUID()
            val project=UUID.randomUUID()
            val client=UUID.randomUUID()
            val contract=UUID.randomUUID()
            val predecessor=UUID.randomUUID()
            val signed=UUID.randomUUID()
            val priorSigned=UUID.randomUUID()
            val milestone=UUID.randomUUID()
            val certificate=UUID.randomUUID()
            val agreement=UUID.randomUUID()
            val quote=UUID.randomUUID()
            val awardSha="a".repeat(64)
            val evidenceSha="b".repeat(64)
            val policyKey="FINANCE_RENEWAL_BILLING_REVIEW"
            val authority="FINANCE_RENEWAL_BILLING_REVIEWER"
            val billingApi=Mockito.mock(FinanceArInvoiceCandidateService::class.java)
            for(actor in listOf(maker,reviewer)) Mockito.`when`(billingApi.billingDocumentSource(actor,org,opportunity)).thenReturn(awardSha)
            val approvals=JdbcApprovalPersistence(jdbc)
            val source=FinanceRenewalBillingSource(jdbc,billingApi,approvals,clock)
            val termination=FinanceContractTerminationSource(jdbc,billingApi,Mockito.mock(CommercialAccess::class.java),approvals,clock)
            val retention=FinanceProjectRetentionSource(jdbc,billingApi,approvals,clock)
            val access=Mockito.mock(ApprovalAuthorizationPort::class.java) { invocation -> invocation.arguments.firstOrNull()==reviewer }
            val commands=JdbcIdempotentCommandExecutor(jdbc,transactions,clock,HiltechTelemetryRuntime(OpenTelemetry.noop(),{}))
            val engine=ApprovalEngineService(approvals,commands,AuthorizationProjectionIntentWriter {},access,
                ApprovalSubjectVersionGuard { source.isCurrent(it) || termination.isCurrent(it) || retention.isCurrent(it) },AuditEventWriter.NOOP,ApplicationEventPublisher {},clock,
                decisionConstraints=listOf(source,termination,retention))
            val service=FinanceRenewalBilling(jdbc,source,engine,approvals,ApprovalReadService(approvals,access,ApprovalCursorCodec(""),clock),
                commands,AuditEventWriter.NOOP,clock)
            val terminationService=FinanceContractTermination(jdbc,termination,engine,approvals,
                ApprovalReadService(approvals,access,ApprovalCursorCodec(""),clock),commands,AuditEventWriter.NOOP,clock)

            val retentionService=FinanceProjectRetention(jdbc,retention,approvals,engine,ApprovalReadService(approvals,access,
                ApprovalCursorCodec(""),clock),commands,AuditEventWriter.NOOP,clock)
            TransactionTemplate(transactions).executeWithoutResult { tx ->
                tx.setRollbackOnly()
                jdbc.execute(fixtureTables)
                jdbc.execute(Files.readString(migrations.resolve("V0209__approved_renewal_billing_activation.sql")))
                jdbc.execute(Files.readString(migrations.resolve("V0210__signed_contract_termination_settlement.sql")))
                jdbc.execute(Files.readString(migrations.resolve("V0211__approved_project_retention_release.sql")))
                jdbc.execute(Files.readString(migrations.resolve("V0212__source_bound_signed_variation_invoicing.sql")))
                jdbc.update("""INSERT INTO organization(id,organization_code,legal_name,display_name,organization_type,status,created_at)
                    VALUES (?,?,'Renewal proof','Renewal proof','HILTECH','ACTIVE',?)""",org,"RENEWAL-$org",now)
                for(actor in listOf(maker,reviewer)) {
                    jdbc.update("""INSERT INTO user_identity(id,auth_provider,auth_subject,status,primary_organization_id,created_at)
                        VALUES (?,'synthetic',?,'ACTIVE',?,?)""",actor,actor.toString(),org,now)
                    jdbc.update("""INSERT INTO organization_membership(id,organization_id,user_identity_id,membership_type,state,valid_from)
                        VALUES (?,?,?,'EMPLOYEE','ACTIVE',?)""",UUID.randomUUID(),org,actor,now.minusDays(1))
                }
                jdbc.update("INSERT INTO commercial_opportunity VALUES (?,?)",opportunity,org)
                jdbc.update("INSERT INTO project VALUES (?)",project)
                jdbc.update("INSERT INTO commercial_project_handoff VALUES (?,?,?,?)",org,project,contract,opportunity)
                jdbc.update("INSERT INTO commercial_finance_award_source VALUES (?,?,?,?,?,'EGP',?)",org,opportunity,project,contract,client,quote)
                jdbc.update("""INSERT INTO commercial_contract VALUES (?,?,?,'SERVICE-NEW','SIGNED','Annual maintenance',
                    '2026-12-01','2027-11-30',?)""",contract,org,opportunity,signed)
                jdbc.update("INSERT INTO commercial_service_renewal VALUES (?,?)",opportunity,predecessor)
                jdbc.update("INSERT INTO commercial_service_renewal_source VALUES (?,?,?,'2026-11-30',?)",org,predecessor,client,priorSigned)
                jdbc.update("INSERT INTO project_progress_certificate VALUES (?,?,?,?,?,'EGP','CERT-2026-001',75)",
                    certificate,org,project,opportunity,quote)
                jdbc.update("INSERT INTO project_progress_certificate_release VALUES (?,?,?)",certificate,org,project)
                for(id in listOf(signed,priorSigned,milestone)) {
                    jdbc.update("INSERT INTO evidence VALUES (?,?,?,'FINANCE_CLIENT_BILLING_MILESTONE','READY',?,'fixture.pdf',?,100)",
                        id,org,opportunity,now,evidenceSha)
                    jdbc.update("INSERT INTO evidence_upload_session VALUES (?,'READY',?,?,100)",id,now,evidenceSha)
                }
                jdbc.update("INSERT INTO finance_ar_document_source_binding VALUES (?,?)",milestone,awardSha)
                jdbc.update("""INSERT INTO evidence VALUES (?,?,?,'FINANCE_CONTRACT_TERMINATION','READY',?,'agreement.pdf',?,100,
                    'FINANCE_CONTRACT_TERMINATION','HIGHLY_RESTRICTED','INTERNAL_ONLY','SIGNED_DOCUMENT','application/pdf')""",
                    agreement,org,opportunity,now,evidenceSha)
                jdbc.update("INSERT INTO evidence_upload_session VALUES (?,'READY',?,?,100)",agreement,now,evidenceSha)
                jdbc.update("INSERT INTO finance_ar_document_source_binding VALUES (?,?)",agreement,awardSha)
                fun denied(sql: () -> Unit) {
                    val point=connection.setSavepoint()
                    assertThrows(DataIntegrityViolationException::class.java) { sql() }
                    connection.rollback(point)
                    connection.releaseSavepoint(point)
                }
                fun candidate(id: UUID=UUID.randomUUID(),evidence: UUID=milestone,whenCreated: OffsetDateTime=now,
                              certificateId: UUID?=certificate):UUID {
                    jdbc.update("""INSERT INTO finance_ar_invoice_candidate(id,organization_id,opportunity_id,signed_contract_id,
                        progress_certificate_id,billing_milestone_evidence_id,commercial_source_sha256,invoice_issue_date,
                        created_at,project_id,currency,requested_amount,contractual_billable_reference)
                        VALUES (?,?,?,?,?,?,?,?,?,?,'EGP',75,'CERT-2026-001')""",id,org,opportunity,contract,
                        certificateId,evidence,awardSha,LocalDate.parse("2026-12-05"),whenCreated,project)
                    return id
                }
                val input=FinanceRenewalMilestoneRequest(UUID.randomUUID(),certificate,milestone,LocalDate.parse("2026-12-04"))
                assertFalse(service.page(maker,org,opportunity).canRequest)
                denied { candidate() }
                jdbc.update("""INSERT INTO approval_authority_binding(id,organization_id,authority_key,principal_type,
                    principal_user_id,effective_from,created_by_user_id,created_at)
                    VALUES (?,?,?,'USER',?,?,?,?)""",UUID.randomUUID(),org,authority,reviewer,now.minusDays(1),maker,now)
                jdbc.update("""INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,
                    approval_required,step_mode,authority_key,effective_from,created_by_user_id,created_at)
                    VALUES (?,?,?,1,'ACTIVE',true,'SINGLE',?,?,?,?)""",UUID.randomUUID(),org,policyKey,authority,now.minusDays(1),maker,now)
                assertTrue(service.page(maker,org,opportunity).canRequest)
                assertFalse(service.page(reviewer,org,opportunity).canRequest)
                jdbc.update("UPDATE commercial_contract SET effective_date='2026-11-30' WHERE id=?",contract)
                assertEquals("TERM_REVIEW_REQUIRED",service.page(maker,org,opportunity).state)
                denied { candidate() }
                jdbc.update("UPDATE commercial_contract SET effective_date='2026-12-01' WHERE id=?",contract)

                val pending=service.request(maker,org,opportunity,input,"synthetic-renewal-milestone")
                assertEquals("PENDING",pending.state)
                assertEquals(pending,service.request(maker,org,opportunity,input,"synthetic-renewal-milestone"))
                val approval=requireNotNull(pending.approvalId)
                assertThrows(ProductApiException::class.java) {service.review(maker,approval)}
                assertEquals(certificate,service.review(reviewer,approval).certificateId)
                denied {candidate()}
                assertEquals(ApprovalRequestState.APPROVED,engine.decide(reviewer,UUID.randomUUID(),approval,
                    ApprovalDecisionType.APPROVE,"Verified service milestone","synthetic-renewal-decision").state)
                val action=FinanceRenewalActivationRequest(UUID.randomUUID())
                val active=service.activate(maker,org,opportunity,pending.id,action,"synthetic-renewal-activation")
                assertEquals("ACTIVATED",active.state)
                assertEquals(active,service.activate(maker,org,opportunity,pending.id,action,"synthetic-renewal-activation"))
                assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM finance_renewal_billing_activation",Int::class.java))
                denied { candidate(certificateId=null) }
                denied { candidate(evidence=priorSigned) }
                denied { candidate(whenCreated=now.minusDays(3)) }
                val draft=candidate()
                jdbc.update("UPDATE evidence SET storage_state='QUARANTINED' WHERE id=?",milestone)
                denied { jdbc.update("INSERT INTO finance_ar_issued_invoice VALUES (?,?,?,?)",UUID.randomUUID(),org,draft,now) }
                assertEquals("STALE",service.page(maker,org,opportunity).milestones.single().state)
                jdbc.update("UPDATE evidence SET storage_state='READY' WHERE id=?",milestone)
                val invoice=UUID.randomUUID()
                assertEquals(1,jdbc.update("INSERT INTO finance_ar_issued_invoice VALUES (?,?,?,?,'AR-001',75,'EGP')",invoice,org,draft,now))
                val journal=UUID.randomUUID()
                jdbc.update("INSERT INTO finance_ar_posted_journal VALUES (?,?,?,'EGP')",journal,org,invoice)
                jdbc.update("INSERT INTO finance_ap_ar_source_balance VALUES (?,?,'AR','EGP',75,25,50,false)",org,journal)
                val work=UUID.randomUUID()
                jdbc.update("INSERT INTO work_order VALUES (?,?,'IN_PROGRESS',1)",work,project)
                val terminationKey="FINANCE_CONTRACT_TERMINATION_REVIEW"
                val terminationAuthority="FINANCE_CONTRACT_TERMINATION_REVIEWER"
                jdbc.update("""INSERT INTO approval_authority_binding(id,organization_id,authority_key,principal_type,
                    principal_user_id,effective_from,created_by_user_id,created_at)
                    VALUES (?,?,?,'USER',?,?,?,?)""",UUID.randomUUID(),org,terminationAuthority,reviewer,now.minusDays(1),maker,now)
                jdbc.update("""INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,
                    approval_required,step_mode,authority_key,effective_from,created_by_user_id,created_at)
                    VALUES (?,?,?,1,'ACTIVE',true,'SINGLE',?,?,?,?)""",UUID.randomUUID(),org,terminationKey,terminationAuthority,now.minusDays(1),maker,now)
                val obligations=terminationService.page(maker,org,opportunity)
                assertEquals(1L,obligations.openWork)
                assertEquals(1L,obligations.unsettledDocuments)
                assertFalse(obligations.canRequest)
                jdbc.update("UPDATE work_order SET lifecycle_state='CLOSED',version=2 WHERE id=?",work)
                jdbc.update("UPDATE finance_ap_ar_source_balance SET allocated_amount=75,outstanding_amount=0 WHERE journal_id=?",journal)
                if(useFinalInvoice) {
                    val retentionKey="FINANCE_PROJECT_RETENTION_REVIEW"
                    val retentionAuthority="FINANCE_PROJECT_RETENTION_REVIEWER"
                    jdbc.update("""INSERT INTO approval_authority_binding(id,organization_id,authority_key,principal_type,
                        principal_user_id,effective_from,created_by_user_id,created_at)
                        VALUES (?,?,?,'USER',?,?,?,?)""",UUID.randomUUID(),org,retentionAuthority,reviewer,now.minusDays(1),maker,now)
                    jdbc.update("""INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,
                        approval_required,step_mode,authority_key,effective_from,created_by_user_id,created_at)
                        VALUES (?,?,?,1,'ACTIVE',true,'SINGLE',?,?,?,?)""",UUID.randomUUID(),org,retentionKey,retentionAuthority,now.minusDays(1),maker,now)
                    assertEquals("25",retentionService.page(maker,org,opportunity).sources.single().deduction)

                    fun expectConflict(action: () -> Unit) {
                        val savepoint=connection.setSavepoint()
                        assertThrows(ProductApiException::class.java) {action()}
                        connection.rollback(savepoint)
                        connection.releaseSavepoint(savepoint)
                    }
                    fun authorizedRelease(quantity: Int,ref: String):RetentionPacket {
                        val signedRelease=UUID.randomUUID()
                        jdbc.update("""INSERT INTO evidence VALUES (?,?,?,'FINANCE_CLIENT_BILLING_MILESTONE','READY',?,'release.pdf',?,100,
                            'FINANCE_CLIENT_BILLING_MILESTONE','HIGHLY_RESTRICTED','INTERNAL_ONLY','SIGNED_DOCUMENT','application/pdf')""",
                            signedRelease,org,opportunity,now,evidenceSha)
                        jdbc.update("INSERT INTO evidence_upload_session VALUES (?,'READY',?,?,100)",signedRelease,now,evidenceSha)
                        jdbc.update("INSERT INTO finance_ar_document_source_binding VALUES (?,?)",signedRelease,awardSha)
                        val request=RetentionRequest(UUID.randomUUID(),certificate,signedRelease,"20",quantity.toString(),
                            now.toLocalDate(),ref)
                        val pendingRelease=retentionService.request(maker,org,opportunity,request,"synthetic-retention")
                        assertEquals(pendingRelease,retentionService.request(maker,org,opportunity,request,"synthetic-retention"))
                        val reviewId=requireNotNull(pendingRelease.approvalId)
                        assertEquals(quantity.toString(),retentionService.review(reviewer,reviewId).amount.toBigDecimal().stripTrailingZeros().toPlainString())
                        expectConflict { retentionService.release(maker,org,opportunity,pendingRelease.id,RetentionOperation(UUID.randomUUID()),"synthetic-retention") }
                        assertEquals(ApprovalRequestState.APPROVED,engine.decide(reviewer,UUID.randomUUID(),reviewId,
                            ApprovalDecisionType.APPROVE,"Verified retention release","synthetic-retention").state)
                        val apply=RetentionOperation(UUID.randomUUID())
                        val release=retentionService.release(maker,org,opportunity,pendingRelease.id,apply,"synthetic-retention")
                        assertEquals("RELEASED",release.state)
                        assertEquals(release,retentionService.release(maker,org,opportunity,pendingRelease.id,apply,"synthetic-retention"))
                        return release
                    }

                    fun supplemental(release: RetentionPacket,progress: UUID?=null,amount: Int=release.amount.toBigDecimal().intValueExact()):UUID {
                        val draftId=UUID.randomUUID()
                        jdbc.update("""INSERT INTO finance_ar_invoice_candidate(id,organization_id,opportunity_id,signed_contract_id,
                            progress_certificate_id,billing_milestone_evidence_id,commercial_source_sha256,invoice_issue_date,
                            created_at,project_id,currency,requested_amount,contractual_billable_reference,retention_release_id)
                            VALUES (?,?,?,?,?,?,?,?,?,?,'EGP',?,?,?)""",draftId,org,opportunity,contract,progress,release.evidenceId,
                            awardSha,now.toLocalDate(),now,project,amount,release.reference,release.id)
                        return draftId
                    }
                    fun collect(release: RetentionPacket) {
                        val draftId=supplemental(release)
                        denied {supplemental(release)}
                        val issued=UUID.randomUUID()
                        val document=release.amount.toBigDecimal()
                        jdbc.update("INSERT INTO finance_ar_issued_invoice VALUES (?,?,?,?,?,?,'EGP')",issued,org,draftId,now,
                            release.reference,document)
                        val linked=UUID.randomUUID()
                        jdbc.update("INSERT INTO finance_ar_posted_journal VALUES (?,?,?,'EGP')",linked,org,issued)
                        jdbc.update("INSERT INTO finance_ap_ar_source_balance VALUES (?,?,'AR','EGP',?,?,0,false)",org,linked,document,document)
                    }
                    val first=authorizedRelease(8,"RETAIN-001")
                    assertFalse(terminationService.page(maker,org,opportunity).canRequest)
                    denied {supplemental(first,progress=certificate)}
                    denied {supplemental(first,amount=9)}
                    collect(first)
                    val last=authorizedRelease(12,"RETAIN-002")
                    collect(last)
                    assertEquals("20",retentionService.page(maker,org,opportunity).sources.single().releasedAmount
                        .toBigDecimal().stripTrailingZeros().toPlainString())
                    expectConflict {authorizedRelease(1,"RETAIN-003")}
                    val variation=UUID.randomUUID()
                    val reduction=UUID.randomUUID()
                    jdbc.update("INSERT INTO project_contract_variation VALUES (?,?,?,?,'EGP',15),(?,?,?,?,'EGP',-6)",
                        variation,org,project,contract,reduction,org,project,contract)
                    jdbc.update("INSERT INTO project_contract_variation_outcome VALUES (?,?,?,'ISSUED','VAR-2026-001',?,?)",
                        variation,org,project,signed,now.minusHours(1))
                    fun variationDraft(value: Int,linked: UUID?=variation):UUID {
                        val id=UUID.randomUUID()
                        jdbc.update("""INSERT INTO finance_ar_invoice_candidate(id,organization_id,opportunity_id,signed_contract_id,
                            billing_milestone_evidence_id,commercial_source_sha256,invoice_issue_date,created_at,project_id,
                            currency,requested_amount,contractual_billable_reference,variation_id)
                            VALUES (?,?,?,?,?,?,?,?,?,'EGP',?,'VAR-2026-001',?)""",id,org,opportunity,contract,milestone,awardSha,
                            now.toLocalDate(),now,project,value,linked)
                        return id
                    }
                    fun issueVariation(draftId: UUID,gross: Int,number: String) {
                        val issued=UUID.randomUUID()
                        jdbc.update("INSERT INTO finance_ar_issued_invoice VALUES (?,?,?,?,?,?,'EGP')",issued,org,draftId,now,number,gross)
                        val linked=UUID.randomUUID()
                        jdbc.update("INSERT INTO finance_ar_posted_journal VALUES (?,?,?,'EGP')",linked,org,issued)
                        jdbc.update("INSERT INTO finance_ap_ar_source_balance VALUES (?,?,'AR','EGP',?,?,0,false)",org,linked,gross,gross)
                    }
                    denied {variationDraft(16)}
                    denied {variationDraft(9,linked=null)}
                    val staleVariation=variationDraft(7)
                    issueVariation(variationDraft(9),9,"VAR-AR-001")
                    denied {issueVariation(staleVariation,7,"VAR-AR-TOO-MUCH")}
                    assertEquals("6",jdbc.queryForObject("SELECT available_amount::text FROM finance_ar_billable_variation",String::class.java))
                    val pendingVariation=variationDraft(6)
                    val noHeadroom=connection.setSavepoint()
                    jdbc.update("INSERT INTO project_contract_variation_outcome VALUES (?,?,?,'ISSUED','VAR-2026-002',?,?)",
                        reduction,org,project,priorSigned,now.minusMinutes(10))
                    denied {issueVariation(pendingVariation,6,"VAR-AR-NO-CAPACITY")}
                    connection.rollback(noHeadroom)
                    connection.releaseSavepoint(noHeadroom)
                    issueVariation(pendingVariation,6,"VAR-AR-002")
                    denied {variationDraft(1)}
                }
                val settled=terminationService.page(maker,org,opportunity)
                assertTrue(settled.canRequest)
                assertTrue(settled.settlementInvoices.any { it.id==invoice })
                val treatment=if(useFinalInvoice) FinanceTerminationTreatment.SETTLED_BY_INVOICE else FinanceTerminationTreatment.NO_FINANCIAL_EFFECT
                val close=FinanceTerminationRequest(UUID.randomUUID(),LocalDate.parse("2026-12-05"),agreement,treatment,
                    invoice.takeIf { useFinalInvoice })
                val proposed=terminationService.request(maker,org,opportunity,close,"synthetic-contract-termination")
                val closeApproval=requireNotNull(proposed.approvalId)
                assertEquals(close.finalInvoiceId,terminationService.review(reviewer,closeApproval).invoice?.id)
                assertEquals(ApprovalRequestState.APPROVED,engine.decide(reviewer,UUID.randomUUID(),closeApproval,
                    ApprovalDecisionType.APPROVE,"Verified signed settlement","synthetic-contract-termination").state)
                val record=FinanceTerminationOperation(UUID.randomUUID())
                jdbc.update("UPDATE finance_ap_ar_source_balance SET allocated_amount=74,outstanding_amount=1 WHERE journal_id=?",journal)
                val before=connection.setSavepoint()
                assertThrows(ProductApiException::class.java) {
                    terminationService.record(maker,org,opportunity,proposed.id,record,"synthetic-contract-termination")
                }
                connection.rollback(before)
                connection.releaseSavepoint(before)
                jdbc.update("UPDATE finance_ap_ar_source_balance SET allocated_amount=75,outstanding_amount=0 WHERE journal_id=?",journal)
                val closed=terminationService.record(maker,org,opportunity,proposed.id,record,"synthetic-contract-termination")
                assertEquals("RECORDED",closed.state)
                assertEquals(closed,terminationService.record(maker,org,opportunity,proposed.id,record,"synthetic-contract-termination"))
                assertEquals("TERMINATED",service.page(maker,org,opportunity).state)
                denied { candidate() }
                assertEquals(if(useFinalInvoice) 5 else 1,jdbc.queryForObject("SELECT count(*) FROM finance_ar_issued_invoice",Int::class.java))
                assertEquals("75",jdbc.queryForObject("SELECT allocated_amount::text FROM finance_ap_ar_source_balance WHERE journal_id=?",String::class.java,journal))
            }
        }
    }
}

private val fixtureTables = """
    CREATE SCHEMA renewal_fixture;
    SET LOCAL search_path TO renewal_fixture,public;
    CREATE TABLE commercial_opportunity(id uuid PRIMARY KEY,organization_id uuid);
    CREATE TABLE project(id uuid PRIMARY KEY);
    CREATE TABLE commercial_project_handoff(organization_id uuid,project_id uuid,contract_id uuid,opportunity_id uuid);
    CREATE TABLE work_order(id uuid PRIMARY KEY,project_id uuid,lifecycle_state text,version bigint);
    CREATE TABLE commercial_finance_award_source(organization_id uuid,opportunity_id uuid,project_id uuid,
        contract_id uuid,client_organization_id uuid,currency char(3),quote_version_id uuid,total_price numeric DEFAULT 100);
    CREATE TABLE commercial_contract(id uuid,organization_id uuid,opportunity_id uuid,contract_code text,state text,
        maintenance_terms text,effective_date date,end_date date,signed_evidence_id uuid,UNIQUE(id,organization_id,opportunity_id));
    CREATE TABLE commercial_service_renewal(opportunity_id uuid,source_contract_id uuid);
    CREATE TABLE project_contract_variation(id uuid PRIMARY KEY,organization_id uuid,project_id uuid,contract_id uuid,
        currency char(3),contract_value_change numeric);
    CREATE TABLE project_contract_variation_outcome(variation_id uuid PRIMARY KEY,organization_id uuid,project_id uuid,
        result text,client_reference text,client_evidence_id uuid,recorded_at timestamptz);
    CREATE VIEW commercial_project_issued_variation_value AS
        SELECT v.organization_id,v.project_id,v.contract_id,v.currency,sum(v.contract_value_change) AS signed_contract_value_change
        FROM project_contract_variation v JOIN project_contract_variation_outcome o ON o.variation_id=v.id
        WHERE o.result='ISSUED' GROUP BY 1,2,3,4;
    CREATE TABLE commercial_service_renewal_source(organization_id uuid,contract_id uuid,client_organization_id uuid,
        end_date date,signed_evidence_id uuid);
    CREATE TABLE project_progress_certificate(id uuid,organization_id uuid,project_id uuid,opportunity_id uuid,
        quote_id uuid,currency char(3),certificate_reference text,billable_amount numeric,deduction numeric DEFAULT 25);
    CREATE TABLE project_progress_certificate_release(certificate_id uuid PRIMARY KEY,organization_id uuid,project_id uuid);
    CREATE TABLE evidence(id uuid PRIMARY KEY,organization_id uuid,target_id uuid,target_type text,storage_state text,
        finalized_at timestamptz,object_key_ref text,sha256 char(64),size_bytes bigint,evidence_type_code text,
        classification_code text,client_visibility_mode text,security_scan_class text,content_type text);
    CREATE TABLE evidence_upload_session(evidence_id uuid,state text,finalized_at timestamptz,expected_sha256 char(64),expected_size_bytes bigint);
    CREATE TABLE finance_ar_document_source_binding(evidence_id uuid,source_sha256 char(64));
    CREATE TABLE finance_ar_invoice_candidate(id uuid PRIMARY KEY,organization_id uuid,opportunity_id uuid,signed_contract_id uuid,
        progress_certificate_id uuid,billing_milestone_evidence_id uuid,commercial_source_sha256 char(64),
        invoice_issue_date date,created_at timestamptz,project_id uuid,currency char(3),requested_amount numeric,
        contractual_billable_reference varchar(140));
    CREATE TABLE finance_ar_issued_invoice(id uuid PRIMARY KEY,organization_id uuid,candidate_id uuid,issued_at timestamptz,
        invoice_number text,gross_amount numeric,currency char(3));
    CREATE TABLE finance_ar_posted_journal(id uuid PRIMARY KEY,organization_id uuid,issued_invoice_id uuid,currency char(3));
    CREATE TABLE finance_ap_ar_source_balance(organization_id uuid,journal_id uuid,source_kind text,currency char(3),gross_amount numeric,
        allocated_amount numeric,outstanding_amount numeric,reversed boolean);
    CREATE FUNCTION service_delivery_evidence_current(org uuid,project uuid,proof uuid,hash varchar)
        RETURNS boolean LANGUAGE sql STABLE AS 'SELECT EXISTS (SELECT 1 FROM evidence e WHERE e.id=proof
            AND e.organization_id=org AND e.sha256=hash AND e.storage_state=''READY'')';
""".trimIndent()
