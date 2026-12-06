package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalPersistencePort
import com.hiltech.server.approval.JdbcApprovalPersistence
import com.hiltech.server.platform.ProductApiException
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mock.env.MockEnvironment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.math.BigDecimal
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Positive real PostgreSQL source chain:
 * independently issued customer invoice -> balanced AR journal ->
 * witnessed 100 bank credit + 50 physical cash receipt -> no outstanding.
 * A third allocation attempts to exceed the actual source and is rejected.
 * This test is transaction-local; concurrent-writer timing is a distinct gate.
 */
class FinanceMixedBankCashPostgresContractTest {
 @Test fun independentlyApprovedBankAndCashSplitCannotOverCollectRealAR() {
   assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
   val url=System.getenv("HILTECH_DB_URL")?:"jdbc:postgresql://localhost:5432/hiltech"
   val user=System.getenv("HILTECH_DB_USER")?:"hiltech"
   val pass=System.getenv("HILTECH_DB_PASSWORD")?:"hiltech"
   val root=Path.of(System.getenv("HILTECH_REPO_ROOT")?:".").toAbsolutePath()
   val migrationDir=System.getenv("HILTECH_MIGRATIONS_PATH")
     ?:root.resolve("database/migrations").toString()
   Flyway.configure().dataSource(url,user,pass)
     .locations("filesystem:$migrationDir").load().migrate()
   DriverManager.getConnection(url,user,pass).use { connection ->
     connection.autoCommit=false
     try {
       val jdbc=JdbcTemplate(SingleConnectionDataSource(connection,true))
       fun insert(sql:String,vararg args:Any?)=jdbc.update(sql,*args)
       val org=UUID.randomUUID()
       val customer=UUID.randomUUID()
       val identities=(0..9).map{UUID.randomUUID()}
       val creator=identities[0];val issuer=identities[1]
       val journalRecorder=identities[2];val bankPreparer=identities[3]
       val bankImporter=identities[4];val reviewer=identities[5]
       val allocationRecorder=identities[6];val cashCustodian=identities[7]
       val cashOpeningPreparer=identities[8]
       val alternativeRecorder=identities[9]
       val t=OffsetDateTime.parse("2026-11-23T08:00:00Z")
       val day=LocalDate.parse("2026-11-23")
       val money=BigDecimal("150.000000")
       val bank100=BigDecimal("100.000000")
       val cash50=BigDecimal("50.000000")
       val commercialSha="a".repeat(64)
       val journalSha="d".repeat(64)
       val bankSha="c".repeat(64)
       val policyKeys=mutableSetOf<String>()
       val policyBindings=mutableMapOf<String,UUID>()
       fun organization(id:UUID,code:String) {
         insert("""INSERT INTO organization(
           id,organization_code,legal_name,display_name,
           organization_type,status,created_at)
           VALUES(?,?,?,?,'HILTECH','ACTIVE',?)""",
           id,code,code,code,t)
       }
       organization(org,"MIXED_${org.toString().take(8)}")
       organization(customer,"CUSTOMER_${customer.toString().take(8)}")
       identities.forEachIndexed {idx,actor->
         val person=UUID.randomUUID()
         insert("""INSERT INTO person(id,display_name,created_at,updated_at)
           VALUES(?,?,?,?)""",person,"Finance actor $idx",t,t)
         insert("""INSERT INTO user_identity(id,auth_provider,auth_subject,
           person_id,status,created_at)
           VALUES(?,'finance-contract',?,?,'ACTIVE',?)""",
           actor,UUID.randomUUID().toString(),person,t)
         insert("""INSERT INTO organization_membership(
           id,organization_id,user_identity_id,membership_type,state,valid_from)
           VALUES(?,?,?,'EMPLOYEE','ACTIVE',?)""",
           UUID.randomUUID(),org,actor,t)
       }
       fun approval(
         type:String,subject:UUID,version:Long,policy:String,requester:UUID,
         approvedAt:OffsetDateTime=t.plusHours(2),
         beforeApprove:((UUID)->Unit)?=null,
       ):UUID {
         val authority=policy+"_REVIEWER"
         if(policyKeys.add(policy)){
           insert("""INSERT INTO approval_authority_binding(
              id,organization_id,authority_key,principal_type,
              principal_user_id,effective_from,active,
              created_by_user_id,created_at)
              VALUES(?,?,?,'USER',?,?,true,?,?)""",
              policyBindings.getOrPut(policy){UUID.randomUUID()},org,authority,reviewer,t,creator,t)
           insert("""INSERT INTO approval_policy_version(
              id,organization_id,policy_key,version_number,lifecycle_state,
              approval_required,step_mode,authority_key,reason_required,
              effective_from,created_by_user_id,created_at)
              VALUES(?,?,?,1,'ACTIVE',true,'SINGLE',?,false,?,?,?)""",
              UUID.randomUUID(),org,policy,authority,t,creator,t)
         }
         val id=UUID.randomUUID()
         val step=UUID.randomUUID()
         val assignment=UUID.randomUUID()
         insert("""INSERT INTO approval_request(
           id,organization_id,subject_type,subject_id,subject_version,
           policy_key,policy_version,requester_user_id,state,
           reason_code,created_at,completed_at)
           VALUES(?,?,?,?,?,?,1,?,?,'COMPANY_FINANCE_REVIEW',?,?)""",
           id,org,type,subject,version,policy,requester,if(beforeApprove==null)"APPROVED" else "PENDING",t,approvedAt.takeIf{beforeApprove==null})
         insert("""INSERT INTO approval_step(
           id,approval_request_id,sequence_number,mode,authority_key,state)
           VALUES(?,?,1,'SINGLE',?,?)""",
           step,id,authority,if(beforeApprove==null)"COMPLETED" else "PENDING")
         insert("""INSERT INTO approval_assignment(
           id,approval_request_id,approval_step_id,principal_type,
           principal_user_id,state,assigned_at,acted_at)
           VALUES(?,?,?,'USER',?,?,?,?)""",
           assignment,id,step,reviewer,if(beforeApprove==null)"ACTED" else "ASSIGNED",t,approvedAt.takeIf{beforeApprove==null})
         beforeApprove?.invoke(id)
         insert("""INSERT INTO approval_decision(
           id,approval_request_id,approval_assignment_id,actor_user_id,
           decision,decided_at,subject_version,operation_id)
           VALUES(?,?,?,?,'APPROVE',?,?,?)""",
           UUID.randomUUID(),id,assignment,reviewer,approvedAt,
           version,UUID.randomUUID())
         if(beforeApprove!=null){
           insert("UPDATE approval_assignment SET state='ACTED',acted_at=? WHERE id=?",approvedAt,assignment)
           insert("UPDATE approval_step SET state='COMPLETED' WHERE id=?",step)
           insert("UPDATE approval_request SET state='APPROVED',completed_at=?,version=version+1 WHERE id=?",approvedAt,id)
         }
         return id
       }
       fun evidence(targetType:String,target:UUID,sha:String):UUID {
         val id=UUID.randomUUID()
         val valuation=targetType=="FINANCE_STOCKTAKE_VALUATION"
         if(valuation)insert("""INSERT INTO evidence(
           id,organization_id,target_type,target_id,evidence_type_code,
           content_type,size_bytes,sha256,captured_at,captured_by_user_id,
           storage_state,object_key_ref,finalized_at,classification_code,
           client_visibility_mode,created_at,evidence_requirement_key,security_scan_class)
           VALUES(?,?,?,?,?,'application/pdf',128,?,?,?,
             'READY',?,?,'HIGHLY_RESTRICTED','INTERNAL_ONLY',?,'FINANCE_STOCKTAKE_VALUATION_BINARY','SIGNED_DOCUMENT')""",
           id,org,targetType,target,targetType,sha,t,bankPreparer,
           "finance/contract/fixtures/$id.pdf",t.plusHours(1),t)
         else insert("""INSERT INTO evidence(
           id,organization_id,target_type,target_id,evidence_type_code,
           content_type,size_bytes,sha256,captured_at,captured_by_user_id,
           storage_state,object_key_ref,finalized_at,classification_code,
           client_visibility_mode,created_at)
           VALUES(?,?,?,?,'SIGNED_COMPANY_PROOF','application/pdf',128,?,?,?,
             'READY',?,?,'HIGHLY_RESTRICTED','INTERNAL_ONLY',?)""",
           id,org,targetType,target,sha,t,creator,
           "finance/contract/fixtures/$id.pdf",t.plusHours(1),t)
         insert("""INSERT INTO evidence_upload_session(
           id,evidence_id,expected_sha256,expected_size_bytes,
           expires_at,state,created_at,finalized_at,operation_id)
           VALUES(?,?,?,128,?,'READY',?,?,?)""",
           UUID.randomUUID(),id,sha,t.plusDays(1),t,t.plusHours(1),
           UUID.randomUUID())
         return id
       }

       // Immutable commercial invoice candidate, separately reviewed invoice
       // document and actual independently approved AR issuance event.
       val billingProject = UUID.randomUUID()
       insert("""INSERT INTO project(id,organization_id,project_code,name,client_organization_id,
           lifecycle_state,source_type,created_at,created_by,updated_at)
           VALUES (?,?,'SYNTH-BILLING-PROJECT','Synthetic billing project',?,'ACTIVE','INTERNAL',?,?,?)""",
           billingProject, org, customer, t, creator, t)
       val billingOpportunity=UUID.randomUUID()
       val billingContract=UUID.randomUUID()
       // This settlement contract starts at an authorized award. Provide the
       // exact commercial source consumed by the real issuance capacity guard.
       jdbc.execute("""
           CREATE TEMP TABLE commercial_finance_award_source (LIKE public.commercial_finance_award_source) ON COMMIT DROP
       """.trimIndent())
       insert("""INSERT INTO commercial_finance_award_source(organization_id,opportunity_id,project_id,contract_id,
           currency,total_price,quote_version_id,client_organization_id)
           VALUES(?,?,?,?,'EGP',?,?,?)""",org,billingOpportunity,billingProject,billingContract,money,UUID.randomUUID(),customer)
       val candidate=UUID.randomUUID()
       val milestoneEvidence=evidence(
         "FINANCE_AR_BILLABLE_MILESTONE",candidate,"b".repeat(64))
       insert("""INSERT INTO finance_ar_invoice_candidate(
         id,operation_id,organization_id,opportunity_id,project_id,
         customer_organization_id,signed_contract_id,verified_client_po_id,
         commercial_source_sha256,billing_milestone_evidence_id,
         contractual_billable_reference,legal_tax_review_reference,
         invoice_issue_date,invoice_due_date,currency,requested_amount,
         state,created_by_user_id,created_at,correlation_id)
         VALUES(?,?,?,?,?,?,?,?,?,?,?,?,
           ?,?,'EGP',?,'DRAFT',?,?,'mixed-AR-source')""",
         candidate,UUID.randomUUID(),org,billingOpportunity,billingProject,
         customer,billingContract,UUID.randomUUID(),commercialSha,
         milestoneEvidence,"SIGNED-MILESTONE-2026","COMPANY-NO-TAX-SCOPE",
         day,day.plusDays(30),money,creator,t)
       val issuanceProposal=UUID.randomUUID()
       val invoiceEvidence=evidence(
         "FINANCE_AR_ISSUED_INVOICE",candidate,"e".repeat(64))
       val staleInvoiceEvidence=evidence(
         "FINANCE_AR_ISSUED_INVOICE",candidate,"f".repeat(64))
       insert("INSERT INTO finance_ar_document_source_binding(evidence_id,source_sha256) VALUES(?,?),(?,?)",
         invoiceEvidence,commercialSha,staleInvoiceEvidence,"9".repeat(64))
       val approvalPersistence=mock(ApprovalPersistencePort::class.java)
       val issuanceSubject=FinanceArInvoiceIssuanceApprovalSubject(jdbc,approvalPersistence,
         mock(FinanceClientAwardSourceService::class.java),MockEnvironment(),Clock.systemUTC())
       assertTrue(issuanceSubject.documentReady(org,candidate,invoiceEvidence))
       assertFalse(issuanceSubject.documentReady(org,candidate,staleInvoiceEvidence))
       assertFalse(issuanceSubject.documentReady(customer,candidate,invoiceEvidence))
       assertFalse(issuanceSubject.documentReady(org,UUID.randomUUID(),invoiceEvidence))
       val invoicePolicy="FINANCE_AR_ISSUANCE_REVIEW"
       val issuedInvoice=UUID.randomUUID()
       insert("""INSERT INTO finance_ar_invoice_issuance_proposal(
         id,operation_id,organization_id,candidate_id,invoice_number,
         invoice_document_evidence_id,source_fingerprint_sha256,
         approval_policy_key,approval_subject_version,created_by_user_id,
         created_at) VALUES(?,?,?,?,?,?,?,?,101,?,?)""",
         issuanceProposal,UUID.randomUUID(),org,candidate,
         "MIX-AR-${candidate.toString().take(8)}",invoiceEvidence,commercialSha,
         invoicePolicy,creator,t)
       val issuanceApproval=approval("FINANCE_AR_INVOICE_ISSUANCE",
         issuanceProposal,101,invoicePolicy,creator)
       insert("""INSERT INTO finance_ar_issued_invoice(
         id,operation_id,organization_id,candidate_id,proposal_id,
         invoice_number,invoice_document_evidence_id,invoice_approval_id,
         approval_policy_key,approval_subject_version,source_fingerprint_sha256,
         customer_organization_id,currency,gross_amount,issue_date,due_date,
         issued_by_user_id,issued_at,correlation_id)
         VALUES(?,?,?,?,?,?,?,?,?,101,?,?,'EGP',?,?,?,?,?,'mixed-AR-issued')""",
         issuedInvoice,UUID.randomUUID(),org,candidate,issuanceProposal,
         "MIX-AR-${candidate.toString().take(8)}",invoiceEvidence,issuanceApproval,
         invoicePolicy,commercialSha,customer,money,day,day.plusDays(30),
         issuer,t.plusHours(3))
       val period=UUID.randomUUID()
       insert("""INSERT INTO finance_gl_period(
         id,organization_id,date_start,date_end,state,
         approved_company_period_reference,created_at)
         VALUES(?,?,? ,?,'OPEN','COMPANY-NOV-DEC-2026',?)""",
         period,org,day.minusDays(15),day.plusDays(45),t)
       fun chart(kind:String,code:String):UUID{
         val id=UUID.randomUUID()
         insert("""INSERT INTO finance_gl_account(
           id,organization_id,account_code,account_name,account_kind,
           currency,state,approved_company_chart_reference,created_at)
           VALUES(?,?,?,?,?,'EGP','APPROVED','COMPANY-CHART-2026',?)""",
           id,org,code,code,kind,t)
         return id
       }
       val receivable=chart("CUSTOMER_RECEIVABLE","AR-TRADE")
       val sales=chart("SALES_REVENUE","REVENUE")
       val ledgerProposal=UUID.randomUUID()
       val ledgerPolicy="FINANCE_AR_JOURNAL_POSTING"
       insert("""INSERT INTO finance_ar_posting_proposal(
         id,operation_id,organization_id,issued_invoice_id,
         original_issuance_approval_id,source_fingerprint_sha256,
         ledger_fingerprint_sha256,ledger_subject_version,fiscal_period_id,
         currency,gross_amount,accounting_treatment_reference,
         tax_disposition_reference,tax_evidence_id,policy_key,state,
         created_by_user_id,created_at,sealed_at,correlation_id)
         VALUES(?,?,?,?,?,?,?,202,?,'EGP',?,?,
         ?,null,?,'DRAFT',?,?,null,'mixed-ledger-proposal')""",
         ledgerProposal,UUID.randomUUID(),org,issuedInvoice,
         issuanceApproval,commercialSha,journalSha,period,money,
         "COMPANY-AR-LEDGER-TREATMENT","COMPANY-NO-TAX-ALLOCATION",
         ledgerPolicy,issuer,t)
       val lineDebit=UUID.randomUUID()
       val lineCredit=UUID.randomUUID()
       for((lineId,n,account,side) in listOf(
         listOf(lineDebit,1,receivable,"DEBIT"),
         listOf(lineCredit,2,sales,"CREDIT")
       )) {
         insert("""INSERT INTO finance_ar_posting_proposal_line(
             id,organization_id,proposal_id,line_number,gl_account_id,side,amount)
             VALUES(?,?,?,?,?,?,?)""",
           lineId,org,ledgerProposal,n,account,side,money)
       }
       insert("""UPDATE finance_ar_posting_proposal
         SET state='SEALED',sealed_at=? WHERE organization_id=? AND id=?""",
         t.plusHours(3),org,ledgerProposal)
       val ledgerApproval=approval("FINANCE_AR_JOURNAL_POSTING",
         ledgerProposal,202,ledgerPolicy,issuer)
       val journal=UUID.randomUUID()
       insert("""INSERT INTO finance_ar_posted_journal(
         id,operation_id,organization_id,proposal_id,issued_invoice_id,
         posting_approval_id,fiscal_period_id,ledger_fingerprint_sha256,
         source_fingerprint_sha256,currency,gross_amount,posted_by_user_id,
         posted_at,correlation_id)
         VALUES(?,?,?,?,?,?,?,?,?,'EGP',?,?,?,'mixed-AR-journal')""",
         journal,UUID.randomUUID(),org,ledgerProposal,issuedInvoice,
         ledgerApproval,period,journalSha,commercialSha,money,
         journalRecorder,t.plusHours(4))
       insert("""INSERT INTO finance_ar_posted_journal_line(
         id,organization_id,journal_id,proposal_line_id,line_number,
         gl_account_id,side,amount) VALUES(?,?,?,?,1,?,'DEBIT',?)""",
         UUID.randomUUID(),org,journal,lineDebit,receivable,money)
       insert("""INSERT INTO finance_ar_posted_journal_line(
         id,organization_id,journal_id,proposal_line_id,line_number,
         gl_account_id,side,amount) VALUES(?,?,?,?,2,?,'CREDIT',?)""",
         UUID.randomUUID(),org,journal,lineCredit,sales,money)

       // Signed customer receipts and separate employee movements in one bank statement.
       // The second customer credit remains unallocated until a valid source exists.
       val account=UUID.randomUUID()
       insert("""INSERT INTO finance_bank_account_register(
         id,organization_id,currency,bank_name,masked_account_reference,
         company_approval_reference,state,created_at)
         VALUES(?,?,'EGP','Fixture Bank',?,'COMPANY-BANK-APPROVED','APPROVED',?)""",
         account,org,"EG****${account.toString().take(8)}",t)
       val intakeProposal=UUID.randomUUID()
       val bankEvidence=evidence("FINANCE_BANK_STATEMENT_INTAKE",intakeProposal,bankSha)
       val funding80=BigDecimal("80.000000")
       val return30=BigDecimal("30.000000")
       val expense20=BigDecimal("20.000000")
       val bankLines=(1..2).map {idx ->
         FinanceBankIntakeSourceLine(
           "MIX-BANK-${idx}-${intakeProposal.toString().take(8)}",day,
           FinanceBankFlow.CREDIT,"EGP",bank100,
           if(idx==1)"f".repeat(64) else "9".repeat(64))
       }+listOf(
         FinanceBankIntakeSourceLine("MIX-FUND-$intakeProposal",day,FinanceBankFlow.DEBIT,"EGP",funding80,"1".repeat(64)),
         FinanceBankIntakeSourceLine("MIX-RETURN-$intakeProposal",day,FinanceBankFlow.CREDIT,"EGP",return30,"2".repeat(64)),
         FinanceBankIntakeSourceLine("MIX-EXPENSE-$intakeProposal",day,FinanceBankFlow.DEBIT,"EGP",expense20,"3".repeat(64))
       )
       val digest=FinanceBankIntakeRules.validate(FinanceBankIntakeSource(
         org,account,bankEvidence,bankSha,"EGP",day,day,
         BigDecimal.ZERO,BigDecimal("130.000000"),bankLines,true,true,
       )).sourceLinesSha256
       val intakePolicy="FINANCE_BANK_STATEMENT_INTAKE"
       insert("""INSERT INTO finance_bank_statement_intake_proposal(
         id,operation_id,organization_id,account_id,statement_evidence_id,
         statement_sha256,statement_lines_sha256,date_start,date_end,
         opening_balance,closing_balance,expected_line_count,source_version,
         policy_key,prepared_by_user_id,created_at)
         VALUES(?,?,?,?,?,?,?,?,?,0,130,5,303,?,?,?)""",
         intakeProposal,UUID.randomUUID(),org,account,bankEvidence,bankSha,
         digest,day,day,intakePolicy,bankPreparer,t)
       val bankLineIds=bankLines.mapIndexed {index,part ->
         val id=UUID.randomUUID()
         insert("""INSERT INTO finance_bank_statement_intake_proposal_line(
           id,organization_id,proposal_id,line_number,external_transaction_id,
           booked_on,flow,currency,amount,original_line_sha256)
           VALUES(?,?,?,?,?,?,?,'EGP',?,?)""",
           id,org,intakeProposal,index+1,part.externalTransactionId,
           day,part.flow.name,part.amount,part.originalLineSha256)
         id
       }
       // Check exact prepared immutable rows before recording final bank lines.
       connection.createStatement().use{
         it.execute("SET CONSTRAINTS ALL IMMEDIATE")
         it.execute("SET CONSTRAINTS ALL DEFERRED")
       }
       val bankApproval=approval("FINANCE_BANK_STATEMENT_INTAKE",
         intakeProposal,303,intakePolicy,bankPreparer)
       val intake=UUID.randomUUID()
       insert("""INSERT INTO finance_bank_statement_intake(
         id,operation_id,organization_id,proposal_id,account_id,
         approval_request_id,statement_sha256,statement_lines_sha256,
         statement_evidence_id,currency,date_start,date_end,opening_balance,
         closing_balance,expected_line_count,imported_by_user_id,
         imported_at,correlation_id)
         VALUES(?,?,?,?,?,?,?,?,?,'EGP',?,?,0,130,5,?,?,'mixed-bank-source')""",
         intake,UUID.randomUUID(),org,intakeProposal,account,
         bankApproval,bankSha,digest,bankEvidence,day,day,
         bankImporter,t.plusHours(3))
       val actualBankIds=bankLines.map {part ->
         val id=UUID.randomUUID()
         insert("""INSERT INTO finance_bank_statement_intake_line(
           id,organization_id,intake_id,account_id,external_transaction_id,
           booked_on,flow,currency,amount,original_line_sha256)
           VALUES(?,?,?,?,?,?,?,'EGP',?,?)""",
           id,org,intake,account,part.externalTransactionId,
           day,part.flow.name,part.amount,part.originalLineSha256)
         id
       }
       connection.createStatement().use{
         it.execute("SET CONSTRAINTS ALL IMMEDIATE")
         it.execute("SET CONSTRAINTS ALL DEFERRED")
       }
       // Approved bank allocation of 100 against exact posted AR 150.
       val allocationPolicy="FINANCE_AP_AR_CASH_ALLOCATION"
       fun recordBankAllocation(bankLine:UUID,amount:BigDecimal,recordBy:UUID,
         sourceJournal:UUID=journal,sourceHash:String=journalSha,recordAt:OffsetDateTime=t.plusHours(5)):UUID {
         val prepared=UUID.randomUUID()
         insert("""INSERT INTO finance_cash_allocation_proposal(
           id,operation_id,organization_id,source_kind,source_journal_id,
           bank_statement_line_id,currency,allocated_amount,
           source_journal_sha256,bank_statement_sha256,
           approval_subject_version,policy_key,allocation_reason,
           prepared_by_user_id,created_at)
           VALUES(?,?,?,'AR',?,?,'EGP',?,?,?,404,?,?,?,?)""",
           prepared,UUID.randomUUID(),org,sourceJournal,bankLine,amount,
           sourceHash,bankSha,allocationPolicy,
           "SIGNED-RECEIPT-MATCH",creator,t.plusHours(4))
         val review=approval("FINANCE_AP_AR_CASH_ALLOCATION",
           prepared,404,allocationPolicy,creator)
         val approvalFlags=jdbc.queryForMap(
           """SELECT a.state AS approval_state,
             a.subject_type AS approval_subject_type,
             (a.subject_id=?) AS subject_matches,
             (a.subject_version=404) AS version_matches,
             (a.policy_key=?) AS policy_matches,
             (a.requester_user_id=?) AS requester_matches,
             (a.requester_user_id<>?) AS independent_recorder,
             (a.completed_at IS NOT NULL AND a.completed_at<=?) AS completed_before_record,
             EXISTS(SELECT 1 FROM approval_decision d
               WHERE d.approval_request_id=a.id AND d.decision='APPROVE'
               AND d.subject_version=a.subject_version
               AND d.actor_user_id<>a.requester_user_id
               AND d.actor_user_id<>?) AS independent_decision,
             EXISTS(SELECT 1 FROM approval_policy_version v
               WHERE v.organization_id=? AND v.policy_key=a.policy_key
               AND v.version_number=a.policy_version
               AND v.lifecycle_state='ACTIVE' AND v.approval_required=true
               AND v.step_mode='SINGLE'
               AND v.effective_from<=?
               AND (v.effective_to IS NULL OR v.effective_to>?)) AS active_policy
             FROM approval_request a WHERE a.id=? AND a.organization_id=?""",
           prepared,allocationPolicy,creator,recordBy,recordAt,
           recordBy,org,recordAt,recordAt,review,org)
         check(approvalFlags["approval_state"]=="APPROVED" &&
           approvalFlags["approval_subject_type"]=="FINANCE_AP_AR_CASH_ALLOCATION" &&
           listOf("subject_matches","version_matches","policy_matches",
            "requester_matches","independent_recorder","completed_before_record",
            "independent_decision","active_policy").all{approvalFlags[it]==true}
         ){"Mixed bank allocation approval proof failed: $approvalFlags"}
         val record=UUID.randomUUID()
         val attemptSavepoint=connection.setSavepoint()
         try {
         insert("""INSERT INTO finance_cash_allocation_record(
           id,operation_id,organization_id,proposal_id,source_kind,
           source_journal_id,bank_statement_line_id,approval_request_id,
           approval_subject_version,policy_key,currency,allocated_amount,
           recorded_by_user_id,recorded_at,correlation_id)
           VALUES(?,?,?,?,'AR',?,?,?,404,?,'EGP',?,?,?,'mixed-bank-match')""",
           record,UUID.randomUUID(),org,prepared,sourceJournal,bankLine,review,
           allocationPolicy,amount,recordBy,recordAt)
         } catch(ex:DataIntegrityViolationException) {
           connection.rollback(attemptSavepoint)
           if(recordBy==allocationRecorder){
             val actual=jdbc.queryForMap(
               """SELECT p.prepared_by_user_id AS proposal_preparer,
                  p.policy_key AS proposal_policy,
                  p.approval_subject_version AS proposal_version,
                  a.requester_user_id AS requester,
                  a.subject_id AS approved_subject,
                  a.subject_version AS approved_version,
                  a.policy_key AS approved_policy,
                  a.state AS approved_state,
                  a.completed_at AS approved_time,
                  d.actor_user_id AS decision_actor,
                  v.effective_from AS policy_effective
               FROM finance_cash_allocation_proposal p
               JOIN approval_request a ON a.id=?
               JOIN approval_decision d ON d.approval_request_id=a.id
               JOIN approval_policy_version v
                 ON v.organization_id=a.organization_id
                  AND v.policy_key=a.policy_key
                  AND v.version_number=a.policy_version
               WHERE p.id=? AND p.organization_id=?""",
               review,prepared,org)
             throw AssertionError(
               "Unexpected REAL approved cash allocation rejection: " +
               "facts=$approvalFlags db=$actual; actor=$recordBy, " +
               "recordedAt=${recordAt}, cause=${ex.mostSpecificCause.message}",
               ex)
           }
           throw ex
         }
         return record
       }
       val bankAllocation=recordBankAllocation(actualBankIds[0],bank100,allocationRecorder)
       assertTrue(bankAllocation.toString().isNotBlank())

       // Approved zero-opening company cashbox, then signed physical receipt.
       val cashbox=UUID.randomUUID()
       val cashCode="MIXCASH_${cashbox.toString().take(8)}"
       val cashOpeningPolicy="FINANCE_CASHBOX_OPENING_REVIEW"
       val openingReference="COMPANY-ZERO-OPENING"
       val openingBindingId=UUID.randomUUID()
       policyBindings[cashOpeningPolicy]=openingBindingId
       val openingVersion=FinanceCashboxOpeningVersion.derive(
         org,cashCode,"EGP",cashCustodian,openingReference,
         1,openingBindingId,1)
       insert("""INSERT INTO finance_cashbox_opening_proposal(
         id,operation_id,organization_id,cashbox_code,currency,
         custodian_user_id,approved_company_reference,opening_balance,
         subject_version,policy_key,prepared_by_user_id,created_at)
         VALUES(?,?,?,?,?,?,?,0,?,?,?,?)""",
         cashbox,UUID.randomUUID(),org,cashCode,"EGP",cashCustodian,
         openingReference,openingVersion,cashOpeningPolicy,cashOpeningPreparer,t)
       val openingApproval=approval("FINANCE_CASHBOX_OPENING",
         cashbox,openingVersion,cashOpeningPolicy,cashOpeningPreparer)
       insert("""INSERT INTO finance_cashbox_register(
         id,organization_id,cashbox_code,currency,custodian_user_id,
         approved_company_reference,opening_balance,status,
         opening_approval_request_id,opening_proposal_id,
         activation_operation_id,created_by_user_id,created_at)
         VALUES(?,?,?,?,?,?,0,'ACTIVE',?,?,?,?,?)""",
         cashbox,org,cashCode,"EGP",cashCustodian,openingReference,
         openingApproval,cashbox,UUID.randomUUID(),cashOpeningPreparer,
         t.plusHours(3))
       val voucherProposal=UUID.randomUUID()
       val voucherPolicy="FINANCE_CASH_VOUCHER"
       insert("""INSERT INTO finance_cash_voucher_proposal(
         id,operation_id,organization_id,cashbox_id,source_kind,
         source_journal_id,direction,currency,amount,source_ledger_sha256,
         voucher_reference,reason_reference,approval_subject_version,
         policy_key,prepared_by_user_id,created_at)
         VALUES(?,?,?,?,'AR',?,'RECEIPT','EGP',?,?,?,?,505,?,?,?)""",
         voucherProposal,UUID.randomUUID(),org,cashbox,journal,cash50,
         journalSha,"MIX-CASH-${voucherProposal.toString().take(8)}",
         "SIGNED-CUSTOMER-RECEIPT",voucherPolicy,creator,t.plusHours(4))
       val voucherEvidence=evidence(
         "FINANCE_CASH_VOUCHER",voucherProposal,"6".repeat(64))
       val voucherApproval=approval("FINANCE_CASH_VOUCHER",
         voucherProposal,505,voucherPolicy,creator)
       val voucherRecord=UUID.randomUUID()
       insert("""INSERT INTO finance_cash_voucher_record(
         id,operation_id,organization_id,proposal_id,cashbox_id,
         source_kind,source_journal_id,direction,amount,currency,
         approval_request_id,custody_evidence_id,recorded_by_user_id,
         recorded_at,correlation_id)
         VALUES(?,?,?,?,?,'AR',?,'RECEIPT',?,'EGP',?,?,?,?,'mixed-physical-cash')""",
         voucherRecord,UUID.randomUUID(),org,voucherProposal,cashbox,
         journal,cash50,voucherApproval,voucherEvidence,cashCustodian,
         t.plusHours(5))
       val balance=jdbc.queryForMap(
         """SELECT gross_amount,allocated_amount,outstanding_amount
            FROM finance_ap_ar_source_balance
            WHERE organization_id=? AND source_kind='AR' AND journal_id=?""",
         org,journal)
       assertEquals(0,(balance["outstanding_amount"] as BigDecimal)
         .compareTo(BigDecimal.ZERO))
       assertEquals(0,(balance["allocated_amount"] as BigDecimal)
         .compareTo(money))
       approval("SYNTH_PROJECT_READER", UUID.randomUUID(), 1L, "SYNTH_PROJECT_READER", creator)
       approval("SYNTH_OBLIGATION_READER", UUID.randomUUID(), 1L, "SYNTH_OBLIGATION_READER", creator)
       val projectEnvironment = MockEnvironment()
           .withProperty("hiltech.finance.project-sources.enabled", "true")
           .withProperty("hiltech.finance.project-sources.reader-authority-key", "SYNTH_PROJECT_READER_REVIEWER")
           .withProperty("hiltech.finance.ap-ar-balances.enabled", "true")
           .withProperty("hiltech.finance.ap-ar-balances.reader-authority-key", "SYNTH_UNASSIGNED_REVIEWER")
       val projectReport = FinanceProjectSourceReportService(jdbc, JdbcApprovalPersistence(jdbc), projectEnvironment,
           Clock.fixed(t.plusHours(20).toInstant(), ZoneOffset.UTC))
       fun projectReceivable() = projectReport.read(reviewer, org, billingProject).records.single()
       assertEquals(journal, projectReceivable().journalId)
       assertNull(projectReceivable().obligation)
       assertThrows(ProductApiException::class.java) { projectReport.read(reviewer, customer, billingProject) }
       projectEnvironment.setProperty("hiltech.finance.ap-ar-balances.reader-authority-key", "SYNTH_OBLIGATION_READER_REVIEWER")
       val paidProjectObligation = checkNotNull(projectReceivable().obligation)
       assertEquals(0, checkNotNull(paidProjectObligation.outstandingAmount).toBigDecimal().signum())
       assertEquals(day.plusDays(30).toString(), paidProjectObligation.dueDate)
       assertFalse(paidProjectObligation.reviewRequired)
       assertFalse(projectReceivable().bankReconciled)
       assertEquals(0,jdbc.queryForObject(
         """SELECT cash_on_hand FROM finance_cashbox_balance
            WHERE organization_id=? AND cashbox_id=?""",
         BigDecimal::class.java,org,cashbox)?.compareTo(cash50))
       // The same native reporting source sees posted double-entry movement and
       // the allocated obligation; allocation does not invent a cash GL journal.
       val desk=FinanceAccountingDeskReadStore(jdbc)
       val report=desk.ledger(org,period,0)
       assertEquals(listOf("AP","AR","AP_REVERSAL","SUPPLIER_CREDIT","SUPPLIER_PAYMENT_RETURN","SUPPLIER_PAYMENT_RETURN_CORRECTION",
           "SUPPLIER_CREDIT_REVERSAL","SUPPLIER_DISPATCH_CLEAR_EXPENSE",
           "SUPPLIER_CLAIM_RECOGNITION","SUPPLIER_COMMERCIAL_REFUND","SUPPLIER_CLAIM_WRITE_OFF", "SUPPLIER_COMMERCIAL_REFUND_VOID",
           "SUPPLIER_DISPATCH_LOSS","SUPPLIER_DISPATCH_LOSS_REVERSAL","SERVICE_AP","SERVICE_AP_REVERSAL",
           "FIXED_ASSET_DEPRECIATION","FIXED_ASSET_DERECOGNITION","FIXED_ASSET_DEPRECIATION_REVERSAL"),report.includedSources)
       assertEquals(false,report.isCompanyWideTrialBalance)
       assertEquals(journal,report.journals.single().id)
       assertEquals(issuedInvoice,report.journals.single().sourceId)
       assertEquals(ledgerApproval,report.journals.single().approvalId)
       assertEquals(null,report.journals.single().relatedAccountingRecordId)
       assertEquals(2,report.journals.single().lines.size)
       assertEquals(0,report.movements.sumOf { BigDecimal(it.debit) }.compareTo(money))
       assertEquals(0,report.movements.sumOf { BigDecimal(it.credit) }.compareTo(money))
       assertTrue(report.currencyTotals.single().balanced)
       assertEquals("EGP",report.currencyTotals.single().currency)
       assertEquals(0,report.currencyTotals.single().debit.toBigDecimal().compareTo(money))
       assertEquals(0,desk.exposure(org,"AR",day,0).totals.single().knownOutstanding.toBigDecimal().compareTo(BigDecimal.ZERO))
       assertEquals(0,desk.exposure(org,"AR",day,0).records.single().outstanding!!.toBigDecimal().compareTo(BigDecimal.ZERO))
       assertEquals(false,desk.exposure(org,"AR",day,0).isBankBalance)
       assertTrue(desk.exposure(customer,"AR",day,0).records.isEmpty())
       assertTrue(desk.ledger(org,period,50).journals.isEmpty())
       // Actual recorded source -> approved instrument account -> two exact GL lines.
       val settlementStore=FinanceSettlementLedgerStore(jdbc)
       val pairs=listOf("BANK_ALLOCATION" to "AR","CASH_VOUCHER" to "AR","BANK_VOID" to "AR")
       val beforePosting=settlementStore.queue(org,pairs,0)
       assertEquals(2,beforePosting.size)
       assertTrue(beforePosting.all {it.debitAccountId==null && it.creditAccountId==receivable})
       fun treasury(kind:String,code:String,instrument:UUID):UUID {
         val id=UUID.randomUUID()
         val bank=instrument.takeIf {kind=="BANK_ASSET"}
         val cash=instrument.takeIf {kind=="CASH_ASSET"}
         insert("""INSERT INTO finance_gl_account(id,organization_id,account_code,account_name,account_kind,currency,state,
           approved_company_chart_reference,created_at,treasury_bank_account_id,treasury_cashbox_id)
           VALUES(?,?,?,?,?,'EGP','APPROVED','COMPANY-CHART-2026',?,?,?)""",id,org,code,code,kind,t,bank,cash)
         return id
       }
       val bankGl=treasury("BANK_ASSET","BANK-GL",account)
       val cashGl=treasury("CASH_ASSET","CASH-GL",cashbox)
       fun postSettlement(type:String,sourceId:UUID,expectedDebit:UUID,expectedCredit:UUID,expectedAmount:BigDecimal):UUID {
         val source=checkNotNull(settlementStore.source(org,type,sourceId))
         assertEquals(expectedDebit,source.debitAccountId)
         assertEquals(expectedCredit,source.creditAccountId)
         assertEquals(0,BigDecimal(source.amount).compareTo(expectedAmount))
         val request=FinanceSettlementPost(UUID.randomUUID(),type,sourceId,"AR",period,expectedDebit,expectedCredit,source.amount,"EGP")
         val id=UUID.randomUUID()
         val wrong=connection.setSavepoint()
         try {
           assertThrows(DataIntegrityViolationException::class.java) {
             settlementStore.insert(org,journalRecorder,request.copy(debitAccountId=sales),source,UUID.randomUUID(),t.plusHours(6),"wrong-account")
           }
         } finally {connection.rollback(wrong)}
         settlementStore.insert(org,journalRecorder,request,source,id,t.plusHours(6),"mixed-settlement")
         assertEquals(id,settlementStore.receipt(org,request.operationId,false)?.journalId)
         val duplicate=connection.setSavepoint()
         try {
           assertThrows(DataIntegrityViolationException::class.java) {
             settlementStore.insert(org,journalRecorder,request.copy(operationId=UUID.randomUUID()),source,UUID.randomUUID(),t.plusHours(6),"duplicate")
           }
         } finally {connection.rollback(duplicate)}
         return id
       }
       val postedBank=postSettlement("BANK_ALLOCATION",bankAllocation,bankGl,receivable,bank100)
       postSettlement("CASH_VOUCHER",voucherRecord,cashGl,receivable,cash50)
       assertTrue(settlementStore.queue(org,pairs,0).isEmpty())
       val expanded=desk.ledger(org,period,0,true)
       assertEquals(3,expanded.journals.size)
       val bankJournal=expanded.journals.single { it.id==postedBank }
       assertEquals(bankAllocation,bankJournal.sourceId)
       assertEquals(journal,bankJournal.relatedAccountingRecordId)
       assertEquals(0,expanded.movements.single {it.accountId==receivable}.credit.toBigDecimal().compareTo(money))
       assertTrue(expanded.currencyTotals.single().balanced)
       assertEquals(3L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))
       assertEquals(1,desk.ledger(org,period,0).journals.size)
       val denied=connection.setSavepoint()
       try {
         assertThrows(DataIntegrityViolationException::class.java) {
           recordBankAllocation(actualBankIds[1],bank100,alternativeRecorder)
         }
       } finally {connection.rollback(denied)}
       assertEquals(0,jdbc.queryForObject(
         """SELECT outstanding_amount FROM finance_ap_ar_source_balance
            WHERE organization_id=? AND source_kind='AR' AND journal_id=?""",
         BigDecimal::class.java,org,journal)?.compareTo(BigDecimal.ZERO))
       assertTrue(jdbc.queryForObject(
         """SELECT count(*) FROM finance_cash_allocation_effective
            WHERE organization_id=? AND source_journal_id=?""",
         Long::class.java,org,journal)==1L)
       // An independently reviewed match correction reverses the earlier GL effect,
       // not the actual bank statement, and the immutable original remains.
       val correction=UUID.randomUUID()
       val correctionPolicy="FINANCE_CASH_ALLOCATION_VOID"
       insert("""INSERT INTO finance_cash_allocation_void_proposal(id,operation_id,organization_id,original_record_id,
         source_kind,source_journal_id,bank_statement_line_id,currency,amount,source_ledger_sha256,bank_statement_sha256,
         approval_subject_version,policy_key,reason_reference,prepared_by_user_id,created_at)
         VALUES(?,?,?,?,'AR',?,?,'EGP',?,?,?,606,?,?,?,?)""",
         correction,UUID.randomUUID(),org,bankAllocation,journal,actualBankIds[0],bank100,journalSha,bankSha,
         correctionPolicy,"SYNTHETIC-CORRECTION",alternativeRecorder,t.plusHours(6))
       val correctionApproval=approval("FINANCE_CASH_ALLOCATION_VOID",correction,606,correctionPolicy,alternativeRecorder,t.plusHours(7))
       val correctionRecord=UUID.randomUUID()
       insert("""INSERT INTO finance_cash_allocation_void_record(id,operation_id,organization_id,proposal_id,original_record_id,
         source_kind,source_journal_id,bank_statement_line_id,amount,currency,approval_request_id,recorded_by_user_id,recorded_at,correlation_id)
         VALUES(?,?,?,?,?,'AR',?,?,?,'EGP',?,?,?,'synthetic-void')""",correctionRecord,UUID.randomUUID(),org,correction,
         bankAllocation,journal,actualBankIds[0],bank100,correctionApproval,bankImporter,t.plusHours(8))
       val reverse=checkNotNull(settlementStore.source(org,"BANK_VOID",correctionRecord))
       assertEquals(postedBank,reverse.originalSettlementId)
       assertEquals(receivable,reverse.debitAccountId)
       assertEquals(bankGl,reverse.creditAccountId)
       val reverseRequest=FinanceSettlementPost(UUID.randomUUID(),"BANK_VOID",correctionRecord,"AR",period,receivable,bankGl,reverse.amount,"EGP")
       settlementStore.insert(org,journalRecorder,reverseRequest,reverse,UUID.randomUUID(),t.plusHours(9),"synthetic-void-ledger")
       assertTrue(settlementStore.queue(org,pairs,0).isEmpty())
       val corrected=desk.ledger(org,period,0,true)
       assertEquals(4,corrected.journals.size)
       val voidJournal=corrected.journals.single { it.kind=="BANK_VOID" }
       assertEquals(correctionRecord,voidJournal.sourceId)
       assertEquals(postedBank,voidJournal.relatedAccountingRecordId)
       assertTrue(corrected.currencyTotals.single().balanced)
       assertEquals(0,corrected.movements.single{it.accountId==bankGl}.credit.toBigDecimal().compareTo(bank100))
       assertEquals(0,desk.exposure(org,"AR",day,0).totals.single().knownOutstanding.toBigDecimal().compareTo(bank100))
       assertEquals(0, bank100.compareTo(checkNotNull(projectReceivable().obligation?.outstandingAmount).toBigDecimal()))
       assertEquals(4L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))

       // Employee custody has a distinct approval and bank debit, not an expense.
       val employee=UUID.randomUUID()
       val employeePerson=UUID.randomUUID()
       val employeeActor=UUID.randomUUID()
       insert("INSERT INTO person(id,display_name,created_at,updated_at) VALUES(?,'Synthetic custodian',?,?)",employeePerson,t,t)
       insert("""INSERT INTO employee(id,organization_id,person_id,employee_code,state,created_at,updated_at)
           VALUES(?,?,?,'SYNTH-CUSTODY','ACTIVE',?,?)""",employee,org,employeePerson,t,t)
       insert("""INSERT INTO user_identity(id,auth_provider,auth_subject,person_id,status,created_at)
           VALUES(?,'finance-contract',?,?,'ACTIVE',?)""",employeeActor,UUID.randomUUID().toString(),employeePerson,t)
       insert("""INSERT INTO employment(id,employee_id,start_date,state,created_at,updated_at)
           VALUES(?,?,?,'ACTIVE',?,?)""",UUID.randomUUID(),employee,day.minusDays(1),t,t)
       insert("""INSERT INTO organization_membership(id,organization_id,user_identity_id,membership_type,state,valid_from)
           VALUES(?,?,?,'EMPLOYEE','ACTIVE',?)""",UUID.randomUUID(),org,employeeActor,t)
       val draft=UUID.randomUUID()
       insert("""INSERT INTO finance_financial_imprest_draft(id,operation_id,organization_id,custodian_employee_id,
           requested_amount,currency,purpose,created_by_user_id,created_at,correlation_id)
           VALUES(?,?,?,?,?,'EGP','Synthetic company custody',?,?,'mixed-custody')""",
           draft,UUID.randomUUID(),org,employee,funding80,employeeActor,t)
       val policyApproval=approval("FINANCE_FINANCIAL_IMPREST_POLICY_REVIEW",draft,1,
           "FINANCE_IMPREST_POLICY",employeeActor)
       val origin=checkNotNull(jdbc.queryForObject("""SELECT encode(sha256(convert_to(concat_ws('|',
           'HILTECH_EMPLOYEE_FUNDING_ORIGIN_V1',CAST(? AS text),'FINANCIAL_IMPREST',CAST(? AS text),
           CAST(? AS text),CAST(CAST(? AS numeric(18,6)) AS text),'EGP',CAST(? AS text),'1'),'UTF8')),'hex')""",
           String::class.java,org,draft,employee,funding80,policyApproval))
       val fundingProposal=UUID.randomUUID()
       val fundingPolicy="FINANCE_EMPLOYEE_FUNDING"
       insert("""INSERT INTO finance_employee_funding_proposal(id,operation_id,organization_id,draft_kind,employee_draft_id,
           employee_id,source_policy_approval_id,bank_statement_line_id,amount,currency,source_fingerprint_sha256,
           review_version,policy_key,prepared_by_user_id,created_at)
           VALUES(?,?,?,'FINANCIAL_IMPREST',?,?,?,?,?,'EGP',?,707,?,?,?)""",
           fundingProposal,UUID.randomUUID(),org,draft,employee,policyApproval,actualBankIds[2],funding80,origin,
           fundingPolicy,issuer,t.plusHours(4))
       val fundingApproval=approval("FINANCE_EMPLOYEE_FUNDING",fundingProposal,707,fundingPolicy,issuer,t.plusHours(5))
       val funding=UUID.randomUUID()
       insert("""INSERT INTO finance_employee_funding_record(id,operation_id,organization_id,proposal_id,employee_draft_id,
           draft_kind,employee_id,bank_statement_line_id,approval_request_id,amount,currency,recorded_by_user_id,recorded_at,correlation_id)
           VALUES(?,?,?,?,?,'FINANCIAL_IMPREST',?,?,?,?,'EGP',?,?,'mixed-funded')""",
           funding,UUID.randomUUID(),org,fundingProposal,draft,employee,actualBankIds[2],fundingApproval,funding80,
           journalRecorder,t.plusHours(6))
       fun recordEmployeeSettlement(action:String,bankLine:UUID?,amount:BigDecimal,custody:UUID=funding,at:OffsetDateTime=t.plusHours(9)):UUID {
           val proposal=UUID.randomUUID()
           val proofHash="4".repeat(64)
           val proof=evidence("FINANCE_EMPLOYEE_SETTLEMENT",proposal,proofHash)
           val policy="FINANCE_EMPLOYEE_SETTLEMENT"
           insert("""INSERT INTO finance_employee_settlement_proposal(id,operation_id,organization_id,funding_record_id,
               employee_id,action,bank_statement_line_id,settlement_evidence_id,settlement_evidence_sha256,amount,currency,
               review_version,policy_key,prepared_by_user_id,created_at)
               VALUES(?,?,?,?,?,?,?,?,?,?,'EGP',808,?,?,?)""",
               proposal,UUID.randomUUID(),org,custody,employee,action,bankLine,proof,proofHash,amount,policy,issuer,at.minusHours(2))
           val decision=approval("FINANCE_EMPLOYEE_SETTLEMENT",proposal,808,policy,issuer,at.minusHours(1))
           val id=UUID.randomUUID()
           val unrelated=approval("FINANCE_EMPLOYEE_SETTLEMENT",UUID.randomUUID(),808,policy,issuer,at.minusHours(1))
           val wrongSubject=connection.setSavepoint()
           try {
               assertThrows(DataIntegrityViolationException::class.java) {
                   insert("""INSERT INTO finance_employee_settlement_record(id,operation_id,organization_id,proposal_id,
                       funding_record_id,employee_id,action,bank_statement_line_id,settlement_evidence_id,approval_request_id,
                       amount,currency,recorded_by_user_id,recorded_at,correlation_id)
                       VALUES(?,?,?,?,?,?,?,?,?,?,?,'EGP',?,?,'mixed-wrong-subject')""",
                       id,UUID.randomUUID(),org,proposal,custody,employee,action,bankLine,proof,unrelated,amount,bankImporter,at)
               }
           } finally {connection.rollback(wrongSubject);connection.releaseSavepoint(wrongSubject)}
           insert("""INSERT INTO finance_employee_settlement_record(id,operation_id,organization_id,proposal_id,
               funding_record_id,employee_id,action,bank_statement_line_id,settlement_evidence_id,approval_request_id,
               amount,currency,recorded_by_user_id,recorded_at,correlation_id)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,'EGP',?,?,'mixed-custody-settlement')""",
               id,UUID.randomUUID(),org,proposal,custody,employee,action,bankLine,proof,decision,amount,bankImporter,at)
           return id
       }
       val returned=recordEmployeeSettlement("IMPREST_CASH_RETURN_CONFIRMED",actualBankIds[3],return30)
       val accepted=recordEmployeeSettlement("IMPREST_RECEIPTS_ACCEPTED",null,cash50)
       val custodyGl=chart("EMPLOYEE_IMPREST_ASSET","CUSTODY")
       val advanceGl=chart("EMPLOYEE_ADVANCE_ASSET","ADVANCE")
       val expenseGl=chart("EXPENSE","COST")
       val fundingSource=checkNotNull(settlementStore.source(org,"EMPLOYEE_FUNDING",funding))
       assertEquals("EI",fundingSource.sourceKind)
       assertEquals(funding,fundingSource.employeeFundingRecordId)
       assertEquals(null,fundingSource.sourceJournalId)
       assertEquals(bankGl,fundingSource.creditAccountId)
       assertEquals("EMPLOYEE_IMPREST_ASSET",fundingSource.requiredDebitKind)
       assertEquals(custodyGl,settlementStore.debitChoices(org,"EGP","EMPLOYEE_IMPREST_ASSET").single().id)
       assertTrue(settlementStore.source(org,"EMPLOYEE_RETURN",returned)?.creditAccountId==null)
       val notFunded=checkNotNull(settlementStore.source(org,"EMPLOYEE_RETURN",returned))
       val badReturn=connection.setSavepoint()
       try {
           assertThrows(DataIntegrityViolationException::class.java) {
               settlementStore.insert(org,journalRecorder,FinanceSettlementPost(UUID.randomUUID(),"EMPLOYEE_RETURN",returned,
                   "EI",period,bankGl,custodyGl,notFunded.amount,"EGP"),notFunded,UUID.randomUUID(),t.plusHours(10),"unposted-origin")
           }
       } finally {connection.rollback(badReturn)}
       val fundRequest=FinanceSettlementPost(UUID.randomUUID(),"EMPLOYEE_FUNDING",funding,"EI",period,custodyGl,bankGl,fundingSource.amount,"EGP")
       val badClass=connection.setSavepoint()
       try {
           assertThrows(DataIntegrityViolationException::class.java) {
               settlementStore.insert(org,journalRecorder,fundRequest.copy(debitAccountId=advanceGl),fundingSource,UUID.randomUUID(),t.plusHours(10),"wrong-custody-class")
           }
       } finally {connection.rollback(badClass)}
       settlementStore.insert(org,journalRecorder,fundRequest,fundingSource,UUID.randomUUID(),t.plusHours(10),"custody-ledger")
       val returnSource=checkNotNull(settlementStore.source(org,"EMPLOYEE_RETURN",returned))
       assertEquals(custodyGl,returnSource.creditAccountId)
       assertEquals(bankGl,returnSource.debitAccountId)
       settlementStore.insert(org,journalRecorder,FinanceSettlementPost(UUID.randomUUID(),"EMPLOYEE_RETURN",returned,
           "EI",period,bankGl,custodyGl,returnSource.amount,"EGP"),returnSource,UUID.randomUUID(),t.plusHours(11),"return-ledger")
       val acceptedSource=checkNotNull(settlementStore.source(org,"IMPREST_EXPENSE",accepted))
       assertEquals("COST",acceptedSource.requiredDebitKind)
       assertEquals(custodyGl,acceptedSource.creditAccountId)
       val costRequest=FinanceSettlementPost(UUID.randomUUID(),"IMPREST_EXPENSE",accepted,"EI",period,expenseGl,custodyGl,
           acceptedSource.amount,"EGP","SYNTHETIC-COST-FIRST-RECOGNITION")
       val noTreatment=connection.setSavepoint()
       try {
           assertThrows(DataIntegrityViolationException::class.java) {
               settlementStore.insert(org,journalRecorder,costRequest.copy(accountingTreatmentRef=null),acceptedSource,UUID.randomUUID(),t.plusHours(12),"no-treatment")
           }
       } finally {connection.rollback(noTreatment)}
       settlementStore.insert(org,journalRecorder,costRequest,acceptedSource,UUID.randomUUID(),t.plusHours(12),"receipts-ledger")

       // Reimbursement is not a new payment. The company confirms cost treatment.
       val claim=UUID.randomUUID()
       val expenseProject=UUID.randomUUID()
       insert("""INSERT INTO project(id,organization_id,project_code,name,client_organization_id,
           lifecycle_state,source_type,created_at,created_by,updated_at)
           VALUES (?,?,'SYNTH-EXPENSE-PROJECT','Synthetic expense project',?,'ACTIVE','INTERNAL',?,?,?)""",
           expenseProject,org,customer,t,creator,t)
       insert("""INSERT INTO finance_expense_claim_draft(id,operation_id,organization_id,employee_id,amount,currency,
           project_id,purpose,merchant,spent_on,created_by_user_id,created_at,correlation_id)
           VALUES(?,?,?,?,?,'EGP',?,'Synthetic personal expense','Fixture merchant',?,?,?,'mixed-claim')""",
           claim,UUID.randomUUID(),org,employee,expense20,expenseProject,day,employeeActor,t)
       val documentation=approval("FINANCE_EXPENSE_DOCUMENTATION_REVIEW",claim,1,"FINANCE_EXPENSE_DOCUMENTATION",employeeActor)
       val reimbursementProposal=UUID.randomUUID()
       val reimbursementPolicy="FINANCE_EXPENSE_REIMBURSEMENT"
       insert("""INSERT INTO finance_expense_reimbursement_proposal(id,operation_id,organization_id,expense_draft_id,employee_id,
           documentation_approval_request_id,documentation_version,bank_statement_line_id,amount,currency,
           review_version,policy_key,prepared_by_user_id,created_at)
           VALUES(?,?,?,?,?,?,1,?,?,'EGP',909,?,?,?)""",reimbursementProposal,UUID.randomUUID(),org,claim,employee,
           documentation,actualBankIds[4],expense20,reimbursementPolicy,issuer,t.plusHours(7))
       val reimbursementApproval=approval("FINANCE_EXPENSE_REIMBURSEMENT",reimbursementProposal,909,reimbursementPolicy,issuer,t.plusHours(8))
       val reimbursement=UUID.randomUUID()
       insert("""INSERT INTO finance_expense_reimbursement_record(id,operation_id,organization_id,proposal_id,expense_draft_id,
           employee_id,bank_statement_line_id,amount,currency,approval_request_id,recorded_by_user_id,recorded_at,correlation_id)
           VALUES(?,?,?,?,?,?,?,?,'EGP',?,?,?,'mixed-reimbursement')""",reimbursement,UUID.randomUUID(),org,reimbursementProposal,
           claim,employee,actualBankIds[4],expense20,reimbursementApproval,bankImporter,t.plusHours(9))
       val expenseSource=checkNotNull(settlementStore.source(org,"EXPENSE_REIMBURSEMENT",reimbursement))
       val projectReportRows = """
           SELECT gl_recognized, confirmed_bank_allocation, source_record_id, journal_id, period_id
           FROM finance_project_source_event_current
           WHERE organization_id=? AND project_id=? AND source_event_id=?
       """.trimIndent()
       val pendingProjectCost=jdbc.queryForMap(projectReportRows,org,expenseProject,reimbursement)
       assertEquals(false,pendingProjectCost["gl_recognized"])
       assertEquals(true,pendingProjectCost["confirmed_bank_allocation"])
       assertEquals(claim,pendingProjectCost["source_record_id"])
       assertNull(pendingProjectCost["journal_id"])
       assertEquals(claim,expenseSource.expenseClaimId)
       assertEquals(bankGl,expenseSource.creditAccountId)
       val expenseRequest=FinanceSettlementPost(UUID.randomUUID(),"EXPENSE_REIMBURSEMENT",reimbursement,"ER",period,expenseGl,bankGl,
           expenseSource.amount,"EGP","SYNTHETIC-EXPENSE-FIRST-RECOGNITION")
       val expenseJournal=UUID.randomUUID()
       settlementStore.insert(org,journalRecorder,expenseRequest,expenseSource,expenseJournal,t.plusHours(13),"reimbursement-ledger")
       val postedProjectCost=jdbc.queryForMap(projectReportRows,org,expenseProject,reimbursement)
       assertEquals(true,postedProjectCost["gl_recognized"])
       assertEquals(expenseJournal,postedProjectCost["journal_id"])
       assertEquals(period,postedProjectCost["period_id"])
       assertTrue(jdbc.queryForList(projectReportRows,customer,expenseProject,reimbursement).isEmpty())
       assertEquals(expenseRequest.accountingTreatmentRef,settlementStore.receipt(org,expenseRequest.operationId,false)?.accountingTreatmentRef)

       val employeePairs=listOf("EMPLOYEE_FUNDING" to "EI","EMPLOYEE_RETURN" to "EI","IMPREST_EXPENSE" to "EI","EXPENSE_REIMBURSEMENT" to "ER")
       assertTrue(settlementStore.queue(org,employeePairs,0).isEmpty())
       assertTrue(settlementStore.queue(customer,employeePairs,0).isEmpty())
       assertEquals(4,desk.ledger(org,period,0,true).journals.size) // previous native contract
       val employeeReport=desk.ledger(org,period,0,true,true)
       assertEquals(8,employeeReport.journals.size)
       assertTrue(employeeReport.currencyTotals.single().balanced)
       val custodyMovement=employeeReport.movements.single{it.accountId==custodyGl}
       assertEquals(0,custodyMovement.debit.toBigDecimal().compareTo(funding80))
       assertEquals(0,custodyMovement.credit.toBigDecimal().compareTo(funding80))
       assertEquals(0,employeeReport.movements.single{it.accountId==expenseGl}.debit.toBigDecimal().compareTo(cash50+expense20))
       assertEquals(8L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))
       val balances=desk.balances(org,period,true,true,false)
       assertFalse(balances.isCompanyWideTrialBalance)
       assertEquals("PRIOR_POSTED_MOVEMENTS_ONLY",balances.openingBasis)
       assertTrue(balances.totals.single().balanced)
       assertEquals(0,balances.rows.single{it.accountId==custodyGl}.closingDebit.toBigDecimal().signum())
       assertEquals(0,balances.rows.single{it.accountId==custodyGl}.closingCredit.toBigDecimal().signum())
       assertEquals(0,balances.rows.single{it.accountId==expenseGl}.closingDebit.toBigDecimal().compareTo(cash50+expense20))
       val nextPeriod=UUID.randomUUID()
       val end=checkNotNull(jdbc.queryForObject("SELECT date_end FROM finance_gl_period WHERE organization_id=? AND id=?",LocalDate::class.java,org,period))
       insert("""INSERT INTO finance_gl_period(id,organization_id,date_start,date_end,state,approved_company_period_reference,created_at)
           VALUES(?,?,?,?,'OPEN','SYNTHETIC-NEXT-PERIOD',?)""",nextPeriod,org,end.plusDays(1),end.plusDays(30),t.plusHours(14))
       val carry=desk.balances(org,nextPeriod,true,true,false)
       assertEquals(1,carry.priorPeriodCount)
       assertFalse(carry.priorCoverageHasGaps)
       assertTrue(carry.totals.single().balanced)
       val carriedCost=carry.rows.single{it.accountId==expenseGl}
       assertEquals(0,carriedCost.openingDebit.toBigDecimal().compareTo(cash50+expense20))
       assertEquals(0,carriedCost.periodDebit.toBigDecimal().signum())
       assertEquals(0,carriedCost.closingDebit.toBigDecimal().compareTo(cash50+expense20))
       assertEquals(0,carry.totals.single().recognizedExpense.toBigDecimal().signum())

       // Cutover is separate from movements, never fabricated AP/AR or bank cash.
       val fixed=chart("FIXED_ASSET","OPENING-FIXED")
       val equity=chart("EQUITY","OPENING-EQUITY")
       fun openingPayload(debit:UUID,credit:UUID,creditAmount:String="250",bankStatement:UUID?=null):String {
           val bank=bankStatement?.let{""","bankStatementId":"$it""""}.orEmpty()
           return """[{"accountId":"$debit","side":"DEBIT","amount":"250","reference":"SYNTHETIC-ASSET-SCHEDULE"$bank},
               {"accountId":"$credit","side":"CREDIT","amount":"$creditAmount","reference":"SYNTHETIC-EQUITY-SCHEDULE"}]"""
       }
       fun postOpening(payload:String,whichPeriod:UUID=period,openingDate:LocalDate=day.minusDays(15)):UUID {
           val id=UUID.randomUUID()
           insert("""INSERT INTO finance_gl_opening_journal(id,operation_id,organization_id,period_id,opening_date,currency,
               company_reference,source_reference,lines,posted_by_user_id,posted_at,correlation_id)
               VALUES(?,?,?,?,?,'EGP','SYNTHETIC-OPENING-AUTH','SYNTHETIC-CUTOVER-SCHEDULE',CAST(? AS jsonb),?,?,'synthetic-opening')""",
               id,UUID.randomUUID(),org,whichPeriod,openingDate,payload,journalRecorder,t.plusHours(15))
           return id
       }
       fun rejectedOpening(block:()->Unit) {
           val sp=connection.setSavepoint()
           try{assertThrows(DataIntegrityViolationException::class.java){block()}}
           finally{connection.rollback(sp);connection.releaseSavepoint(sp)}
       }
       rejectedOpening{postOpening(openingPayload(fixed,equity,"249.999999"))}
       rejectedOpening{postOpening(openingPayload(receivable,equity))}
       rejectedOpening{postOpening(openingPayload(bankGl,equity,bankStatement=intake))}
       rejectedOpening{postOpening(openingPayload(fixed,equity),nextPeriod,end.plusDays(1))}
       // Historical loan principal belongs to the opening journal only.
       val openingLoanSavepoint=connection.setSavepoint()
       try {
           val oldLoan=UUID.randomUUID()
           val oldLoanAccount=chart("OTHER_LIABILITY","OPENING-LEGACY-LOAN")
           insert("""INSERT INTO finance_financing_source(id,operation_id,organization_id,source_kind,agreement_reference,
               funder_reference,currency,authorized_amount,control_account_id,authorization_reference,registered_by_user_id,registered_at)
               VALUES(?,?,?,'OWNER_LOAN','SYNTH-OLD-LOAN','Synthetic historical lender','EGP',300,?,'SYNTH-LOAN-AUTH',?,?)""",
               oldLoan,UUID.randomUUID(),org,oldLoanAccount,creator,t)
           fun loanPayload(source:UUID=oldLoan,documentDate:LocalDate=day.minusDays(30),residual:String="250",
               account:UUID=oldLoanAccount,schedule:Boolean=true,duplicate:Boolean=false):String {
               val row="""{"financingSourceId":"$source","documentReference":"SYNTH-LEGACY-LOAN","documentDate":"$documentDate","amount":"$residual"}"""
               val rows=if(duplicate)"$row,"+row.replace("SYNTH-LEGACY-LOAN","SYNTH-SECOND-LOAN-REF") else row
               val details=if(schedule)""","loanObligations":[$rows]""" else ""
               return """[{"accountId":"$fixed","side":"DEBIT","amount":"250","reference":"SYNTHETIC-ASSET-SCHEDULE"},
                   {"accountId":"$account","side":"CREDIT","amount":"250","reference":"SYNTHETIC-LOAN-SCHEDULE"$details}]"""
           }
           rejectedOpening{postOpening(loanPayload(schedule=false))}
           rejectedOpening{postOpening(loanPayload(source=UUID.randomUUID()))}
           rejectedOpening{postOpening(loanPayload(documentDate=day))}
           rejectedOpening{postOpening(loanPayload(residual="249.999999"))}
           rejectedOpening{postOpening(loanPayload(account=equity))}
           rejectedOpening{postOpening(loanPayload(residual="125",duplicate=true))}
           val oldJournal=postOpening(loanPayload())
           val historical=jdbc.queryForMap("""SELECT * FROM finance_gl_opening_loan_obligation WHERE organization_id=? AND opening_journal_id=?""",org,oldJournal)
           assertEquals(oldLoan,historical["financing_source_id"]);assertEquals(oldLoanAccount,historical["control_account_id"])
           assertEquals(0,BigDecimal("250").compareTo(historical["amount"] as BigDecimal))
           assertEquals(64,(historical["source_fingerprint"] as String).length)
           val register=jdbc.queryForMap("SELECT * FROM finance_financing_receipt_balance WHERE organization_id=? AND id=?",org,oldLoan)
           for(column in listOf("recorded_amount","posted_amount","remaining_authorized_amount","repayment_recorded_amount"))
               assertEquals(0,(register[column] as BigDecimal).signum())
           for(column in listOf("opening_principal_amount","posted_principal_outstanding","repayable_amount"))
               assertEquals(0,BigDecimal("250").compareTo(register[column] as BigDecimal))
           assertEquals(0,BigDecimal("250").compareTo(jdbc.queryForObject(
               "SELECT finance_financing_repayable_principal(?,?,?,?)",BigDecimal::class.java,org,oldLoan,day,t.plusHours(16))))
           assertEquals(0,jdbc.queryForObject(
               "SELECT finance_financing_repayable_principal(?,?,?,?)",BigDecimal::class.java,org,oldLoan,day.minusDays(16),t.plusHours(16))!!.signum())
           assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_financing_receipt_record WHERE organization_id=? AND financing_source_id=?",Long::class.java,org,oldLoan))
           val oldBalances=desk.balances(org,period,true,true,false)
           assertEquals(0,BigDecimal("250").compareTo(oldBalances.rows.single{it.accountId==oldLoanAccount}.openingCredit.toBigDecimal()))
           assertTrue(oldBalances.totals.single().balanced)
           assertEquals(0,balances.totals.single().recognizedResult.toBigDecimal().compareTo(oldBalances.totals.single().recognizedResult.toBigDecimal()))
       } finally {connection.rollback(openingLoanSavepoint);connection.releaseSavepoint(openingLoanSavepoint)}
       // A historical payroll residual is an opening liability only; isolate
       // this fixture from the mixed AP/AR, stock and custody opening below.
       val payrollOpening=chart("PAYROLL_PAYABLE","OPENING-PAYROLL")
       val payrollDate=day.minusDays(30)
       fun payrollPayload(employeeId:UUID=employee,date:LocalDate=payrollDate,residual:String="250",
           account:UUID=payrollOpening,side:String="CREDIT",schedule:Boolean=true,duplicate:Boolean=false):String {
           val item="""{"employeeId":"$employeeId","documentReference":"SYNTH-OLD-PAYROLL","documentDate":"$date","amount":"$residual"}"""
           val rows=if(duplicate)"$item,"+item.replace("SYNTH-OLD-PAYROLL","SYNTH-SECOND-REF") else item
           val details=if(schedule)""","payrollObligations":[$rows]""" else ""
           val otherSide=if(side=="CREDIT")"DEBIT" else "CREDIT"
           return """[{"accountId":"$fixed","side":"$otherSide","amount":"250","reference":"SYNTHETIC-ASSET-SCHEDULE"},
               {"accountId":"$account","side":"$side","amount":"250","reference":"SYNTHETIC-PAYROLL-SCHEDULE"$details}]"""
       }
       rejectedOpening{postOpening(payrollPayload(schedule=false))}
       rejectedOpening{postOpening(payrollPayload(residual="249.999999"))}
       rejectedOpening{postOpening(payrollPayload(employeeId=UUID.randomUUID()))}
       rejectedOpening{postOpening(payrollPayload(date=day))}
       rejectedOpening{postOpening(payrollPayload(side="DEBIT"))}
       rejectedOpening{postOpening(payrollPayload(account=equity))}
       rejectedOpening{postOpening(payrollPayload(residual="125",duplicate=true))}
       val payrollOpeningSavepoint=connection.setSavepoint()
       try {
           val payrollJournal=postOpening(payrollPayload())
           val historical=jdbc.queryForMap("""SELECT id,employee_id,control_account_id,amount,payroll_period_end,source_fingerprint
               FROM finance_gl_opening_payroll_obligation WHERE organization_id=? AND opening_journal_id=?""",org,payrollJournal)
           assertEquals(employee,historical["employee_id"])
           assertEquals(payrollOpening,historical["control_account_id"])
           assertEquals(0,BigDecimal("250").compareTo(historical["amount"] as BigDecimal))
           assertEquals(payrollDate.toString(),historical["payroll_period_end"].toString())
           assertEquals(64,(historical["source_fingerprint"] as String).length)
           assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_gl_opening_employee_obligation WHERE organization_id=? AND opening_journal_id=?",Long::class.java,org,payrollJournal))
           val openingBalances=desk.balances(org,period,true,true,false)
           assertEquals(0,openingBalances.rows.single{it.accountId==payrollOpening}.openingCredit.toBigDecimal().compareTo(BigDecimal("250")))
           assertTrue(openingBalances.totals.single().balanced)
           val historicalSource=historical["id"] as UUID
           assertNull(settlementStore.source(org,"EMPLOYEE_FUNDING",historicalSource))
           fun remaining(column:String)=checkNotNull(jdbc.queryForObject(
               "SELECT "+column+" FROM finance_payroll_opening_balance WHERE organization_id=? AND id=?",
               BigDecimal::class.java,org,historicalSource))
           assertEquals(0,BigDecimal("250").compareTo(remaining("remaining_to_record")))
           assertEquals(0,BigDecimal("250").compareTo(remaining("remaining_to_post")))
           rejectedOpening{recordEmployeeSettlement("PAYROLL_OPENING_PAID",actualBankIds[0],bank100,historicalSource,t.plusHours(17))}
           rejectedOpening{recordEmployeeSettlement("PAYROLL_OPENING_PAID",actualBankIds[2],expense20,historicalSource,t.plusHours(17))}
           rejectedOpening{recordEmployeeSettlement("PAYROLL_RECOVERY_CONFIRMED",actualBankIds[1],bank100,historicalSource,t.plusHours(17))}
           val payBank=UUID.randomUUID()
           insert("""INSERT INTO finance_bank_account_register(id,organization_id,currency,bank_name,masked_account_reference,
               company_approval_reference,state,created_at)
               VALUES(?,?,'EGP','Synthetic payroll bank',?,'SYNTHETIC-BANK-APPROVAL','APPROVED',?)""",payBank,org,"EG****"+payBank.toString().take(8),t)
           val payGl=treasury("BANK_ASSET","OPENING-PAYROLL-BANK",payBank)
           val payProposal=UUID.randomUUID()
           val paySha="6".repeat(64)
           val payEvidence=evidence("FINANCE_BANK_STATEMENT_INTAKE",payProposal,paySha)
           val payAmount=BigDecimal("250.000000")
           val payPart=FinanceBankIntakeSourceLine("SYNTH-OPENING-PAY-"+payProposal,day,FinanceBankFlow.DEBIT,"EGP",payAmount,"5".repeat(64))
           val payDigest=FinanceBankIntakeRules.validate(FinanceBankIntakeSource(org,payBank,payEvidence,paySha,"EGP",day,day,
               payAmount,BigDecimal.ZERO,listOf(payPart),true,true)).sourceLinesSha256
           connection.createStatement().use{it.execute("SET CONSTRAINTS ALL DEFERRED")}
           insert("""INSERT INTO finance_bank_statement_intake_proposal(id,operation_id,organization_id,account_id,statement_evidence_id,
               statement_sha256,statement_lines_sha256,date_start,date_end,opening_balance,closing_balance,expected_line_count,source_version,
               policy_key,prepared_by_user_id,created_at) VALUES(?,?,?,?,?,?,?,?,?,250,0,1,909,?,?,?)""",
               payProposal,UUID.randomUUID(),org,payBank,payEvidence,paySha,payDigest,day,day,intakePolicy,bankPreparer,t)
           insert("""INSERT INTO finance_bank_statement_intake_proposal_line(id,organization_id,proposal_id,line_number,external_transaction_id,
               booked_on,flow,currency,amount,original_line_sha256) VALUES(?,?,?,1,?,?,'DEBIT','EGP',?,?)""",
               UUID.randomUUID(),org,payProposal,payPart.externalTransactionId,day,payAmount,payPart.originalLineSha256)
           connection.createStatement().use{it.execute("SET CONSTRAINTS ALL IMMEDIATE");it.execute("SET CONSTRAINTS ALL DEFERRED")}
           val payApproval=approval("FINANCE_BANK_STATEMENT_INTAKE",payProposal,909,intakePolicy,bankPreparer)
           val payIntake=UUID.randomUUID();val payLine=UUID.randomUUID()
           insert("""INSERT INTO finance_bank_statement_intake(id,operation_id,organization_id,proposal_id,account_id,
               approval_request_id,statement_sha256,statement_lines_sha256,statement_evidence_id,currency,date_start,date_end,opening_balance,
               closing_balance,expected_line_count,imported_by_user_id,imported_at,correlation_id)
               VALUES(?,?,?,?,?,?,?,?,?,'EGP',?,?,250,0,1,?,?,'synthetic-payroll-opening-bank')""",
               payIntake,UUID.randomUUID(),org,payProposal,payBank,payApproval,paySha,payDigest,payEvidence,day,day,bankImporter,t.plusHours(3))
           insert("""INSERT INTO finance_bank_statement_intake_line(id,organization_id,intake_id,account_id,external_transaction_id,
               booked_on,flow,currency,amount,original_line_sha256) VALUES(?,?,?,?,?,?,'DEBIT','EGP',?,?)""",
               payLine,org,payIntake,payBank,payPart.externalTransactionId,day,payAmount,payPart.originalLineSha256)
           connection.createStatement().use{it.execute("SET CONSTRAINTS ALL IMMEDIATE");it.execute("SET CONSTRAINTS ALL DEFERRED")}
           fun pay(amount:String,remainingBeforePost:String,remainingAfter:String) {
               val value=BigDecimal(amount)
               val record=recordEmployeeSettlement("PAYROLL_OPENING_PAID",payLine,value,historicalSource,t.plusHours(17))
               assertEquals(0,BigDecimal(remainingAfter).compareTo(remaining("remaining_to_record")))
               assertEquals(0,BigDecimal(remainingBeforePost).compareTo(remaining("remaining_to_post")))
               val payment=checkNotNull(settlementStore.source(org,"PAYROLL_OPENING_PAYMENT",record))
               assertEquals("PO",payment.sourceKind)
               assertEquals(payrollOpening,payment.debitAccountId)
               assertEquals(payGl,payment.creditAccountId)
               val request=FinanceSettlementPost(UUID.randomUUID(),"PAYROLL_OPENING_PAYMENT",record,"PO",period,
                   payrollOpening,payGl,payment.amount,"EGP")
               rejectedOpening{settlementStore.insert(org,journalRecorder,request.copy(debitAccountId=fixed),payment,UUID.randomUUID(),t.plusHours(18),"wrong-opening-payroll-account")}
               settlementStore.insert(org,journalRecorder,request,payment,UUID.randomUUID(),t.plusHours(18),"synthetic-opening-payroll")
               rejectedOpening{settlementStore.insert(org,journalRecorder,request.copy(operationId=UUID.randomUUID()),payment,UUID.randomUUID(),t.plusHours(18),"duplicate-opening-payroll")}
               assertEquals(0,BigDecimal(remainingAfter).compareTo(remaining("remaining_to_post")))
           }
           pay("100","250","150")
           rejectedOpening{recordEmployeeSettlement("PAYROLL_OPENING_PAID",payLine,BigDecimal("150.000001"),historicalSource,t.plusHours(17))}
           pay("150","150","0")
           val paidBalances=desk.balances(org,period,true,true,false)
           assertEquals(0,paidBalances.rows.single{it.accountId==payrollOpening}.closingCredit.toBigDecimal().signum())
           assertTrue(paidBalances.totals.single().balanced)
           assertEquals(0,paidBalances.totals.single().recognizedResult.toBigDecimal().compareTo(openingBalances.totals.single().recognizedResult.toBigDecimal()))
       } finally {connection.rollback(payrollOpeningSavepoint);connection.releaseSavepoint(payrollOpeningSavepoint)}
       val supplier=UUID.randomUUID()
       insert("""INSERT INTO organization(id,organization_code,legal_name,display_name,organization_type,status,created_at)
           VALUES(?,?,?,?,'SUPPLIER','ACTIVE',?)""",supplier,"SYNTH-LEGACY-SUPPLIER","Synthetic legacy supplier","Synthetic legacy supplier",t)
       insert("INSERT INTO commercial_client_relationship(organization_id,client_organization_id) VALUES(?,?) ON CONFLICT DO NOTHING",org,customer)
       insert("""INSERT INTO procurement_supplier_link_event(id,organization_id,supplier_organization_id,revision_number,state,
           source_reference,recorded_by_user_id,recorded_at,correlation_id)
           VALUES(?,?,?,1,'ACTIVE','SYNTHETIC-SUPPLIER-LINK',?,?,'synthetic-opening-link')""",UUID.randomUUID(),org,supplier,creator,t)
       val payable=chart("SUPPLIER_PAYABLE","OPENING-AP")
       val stockAsset=chart("INVENTORY_ASSET","OPENING-STOCK")
       // Build a real physical opening through the same verified import and
       // append-only movement contract used by Warehouse. Candidate spreadsheet
       // value is deliberately different: it is not the approved carrying value.
       val warehouse=UUID.randomUUID();val location=UUID.randomUUID();val category=UUID.randomUUID()
       val batch=UUID.randomUUID();val row=UUID.randomUUID();val stockItem=UUID.randomUUID();val stockMovement=UUID.randomUUID()
       val stockCutover=t.minusDays(15)
       val quantity=BigDecimal("10.123456")
       val stockValue=BigDecimal("125.50")
       val stockSha="9".repeat(64)
       insert("INSERT INTO warehouse(id,organization_id,code,name) VALUES(?,?,'SYNTH-OPENING','Synthetic opening warehouse')",warehouse,org)
       insert("""INSERT INTO storage_location(id,organization_id,warehouse_id,code,name,kind,lifecycle_state)
           VALUES(?,?,?,'SYNTH-STOCK-LOC','Synthetic opening storage','WAREHOUSE','ACTIVE')""",location,org,warehouse)
       insert("INSERT INTO stock_unit(organization_id,code,name,active) VALUES(?,'SYNTH-PC','Synthetic pieces',true)",org)
       insert("""INSERT INTO config_revision(id,scope_type,scope_organization_id,family,code,name,lifecycle_state,
           revision_number,created_at,created_by,activated_at,activated_by)
           VALUES(?,'ORGANIZATION',?,'stock-categories','SYNTH-CUTOVER','Synthetic opening category','ACTIVE',1,?,?,?,?)""",
           category,org,t,creator,t,creator)
       insert("INSERT INTO stock_item_category_definition VALUES (?,'SYNTH-PC')",category)
       insert("""INSERT INTO inventory_import_batch(id,organization_id,source_file_name,source_sha256,source_type,state,
           created_by_user_id,created_at,updated_at,cutover_date)
           VALUES(?,?,'synthetic-opening.xlsx',?,'LEGACY_EXCEL','IN_REVIEW',?,?,?,?)""",batch,org,stockSha,creator,t,t,stockCutover.toLocalDate())
       insert("""INSERT INTO inventory_import_row(id,batch_id,organization_id,source_sheet,source_row_number,raw_payload,
           candidate_class,candidate_uom,candidate_quantity,candidate_value,candidate_currency_code,review_state,
           reviewed_by_user_id,reviewed_at,created_at,updated_at,version)
           VALUES(?,?,?,'STOCK',1,'{"source":"synthetic"}'::jsonb,'STOCK_QUANTITY','SYNTH-PC',?,999,'EGP',
           'NEEDS_REVIEW',?,?,?,?,2)""",row,batch,org,quantity,creator,t,t,t)
       insert("""INSERT INTO stock_import_verification(source_row_id,organization_id,source_row_version,source_sha256,
           storage_location_id,category_definition_id,verified_by,cutover_approver_id,evidence_ref,verified_at,cutover_at)
           VALUES(?,?,2,?,?,?,?,?,'SYNTHETIC-VERIFIED-OPENING',?,?)""",row,org,stockSha,location,category,reviewer,creator,t,stockCutover)
       insert("""INSERT INTO stock_item(id,organization_id,item_code,name,category_definition_id,category_revision,
           unit_of_measure_code,classification,serialized,lot_tracked,active,source_import_row_id)
           VALUES(?,?,'SYNTH-OPENING-PC','Synthetic opening item',?,1,'SYNTH-PC','STOCK_QUANTITY',false,false,true,?)""",
           stockItem,org,category,row)
       insert("""UPDATE inventory_import_row SET review_state='APPROVED',approved_target_type='STOCK_ITEM',
           approved_target_id=?,reviewed_by_user_id=?,reviewed_at=?,updated_at=?,version=version+1 WHERE id=? AND version=2""",
           stockItem,creator,t,t,row)
       insert("""INSERT INTO stock_movement(id,stock_item_id,organization_id,operation_id,quantity,unit_code,movement_type,
           to_storage_location_id,source_import_row_id,occurred_at,recorded_at,recorded_by,correlation_id,reason_code)
           VALUES(?,?,?,?,?,'SYNTH-PC','INITIALIZE_OPENING',?,?,?,?,?,'synthetic-opening-stock','INITIALIZE_OPENING')""",
           stockMovement,stockItem,org,UUID.randomUUID(),quantity,location,row,stockCutover,t,creator)
       val stockFingerprint=checkNotNull(jdbc.queryForObject(
           "SELECT source_fingerprint FROM finance_stock_opening_source WHERE organization_id=? AND movement_id=? AND opening_date=?",
           String::class.java,org,stockMovement,stockCutover.toLocalDate()))
       assertEquals(0,quantity.compareTo(jdbc.queryForObject(
           "SELECT on_hand_qty FROM stock_balance WHERE stock_item_id=? AND storage_location_id=?",BigDecimal::class.java,stockItem,location)))
       fun openingWithObligations(customerId:UUID=customer,customerRef:String="SYNTHETIC-OLD-AR",residual:String="200",
           supplierRef:String="SYNTHETIC-OLD-AP",documentDate:LocalDate=day.minusDays(30),
           stockQuantity:String="10.123456",sourceFingerprint:String=stockFingerprint,stockAmount:String="125.50",employeeId:UUID=employee,employeeResidual:String="60"):String =
           """[{"accountId":"$fixed","side":"DEBIT","amount":"250","reference":"SYNTHETIC-ASSET-SCHEDULE"},
               {"accountId":"$equity","side":"CREDIT","amount":"585.50","reference":"SYNTHETIC-EQUITY-SCHEDULE"},
               {"accountId":"$receivable","side":"DEBIT","amount":"200","reference":"SYNTHETIC-CUSTOMER-SCHEDULE",
                "obligations":[{"counterpartyId":"$customerId","documentReference":"$customerRef","documentDate":"$documentDate","dueDate":"$day","amount":"$residual"}]},
               {"accountId":"$payable","side":"CREDIT","amount":"150","reference":"SYNTHETIC-SUPPLIER-SCHEDULE",
                "obligations":[{"counterpartyId":"$supplier","documentReference":"$supplierRef","documentDate":"$documentDate","amount":"150"}]},
               {"accountId":"$stockAsset","side":"DEBIT","amount":"125.50","reference":"SYNTHETIC-STOCK-SCHEDULE",
                "stockValues":[{"movementId":"$stockMovement","quantity":"$stockQuantity","unit":"SYNTH-PC","sourceFingerprint":"$sourceFingerprint",
                    "amount":"$stockAmount","valuationReference":"SYNTHETIC-FINANCE-VALUATION"}]},
               {"accountId":"$advanceGl","side":"DEBIT","amount":"100","reference":"SYNTHETIC-ADVANCE-SCHEDULE",
                "employeeObligations":[{"employeeId":"$employeeId","documentReference":"SYNTH-OLD-ADVANCE","documentDate":"${day.minusDays(30)}","amount":"100"}]},
               {"accountId":"$custodyGl","side":"DEBIT","amount":"60","reference":"SYNTHETIC-IMPREST-SCHEDULE",
                "employeeObligations":[{"employeeId":"$employeeId","documentReference":"SYNTH-OLD-IMPREST","documentDate":"${day.minusDays(30)}","amount":"$employeeResidual"}]}]"""
       rejectedOpening{postOpening(openingWithObligations(residual="199.999999"))}
       rejectedOpening{postOpening(openingWithObligations(customerId=UUID.randomUUID()))}
       rejectedOpening{postOpening(openingWithObligations(documentDate=day))}
       rejectedOpening{postOpening(openingWithObligations(customerRef="MIX-AR-${candidate.toString().take(8)}"))}
       rejectedOpening{postOpening(openingPayload(stockAsset,equity))}
       rejectedOpening{postOpening(openingWithObligations(stockQuantity="10.123455"))}
       rejectedOpening{postOpening(openingWithObligations(sourceFingerprint="0".repeat(64)))}
       rejectedOpening{postOpening(openingWithObligations(stockAmount="125.49"))}
       rejectedOpening{postOpening(openingWithObligations(employeeId=UUID.randomUUID()))}
       rejectedOpening{postOpening(openingWithObligations(employeeResidual="59.999999"))}
       val beforeStockCost=desk.stockCostCoverage(org,0).records.single{it.movementId==stockMovement}
       assertEquals("OPENING_COST_REQUIRED",beforeStockCost.costState)
       assertNull(beforeStockCost.carryingAmount)
       assertNull(beforeStockCost.journalId)
       val valuationStore=FinanceStockCurrentValuationStore(jdbc)
       val periodInventory=FinancePeriodInventoryStore(jdbc)
       val afterPeriod=t.plusDays(90).toInstant()
       fun inventoryCheck(periodId:UUID=period)=
           periodInventory.check(desk.balances(org,periodId,true,true,true),afterPeriod)
       fun currentValuation()=valuationStore.read(org,0,t.plusHours(23).toInstant())
       fun currentItem()=currentValuation().records.single{it.stockItemId==stockItem}
       assertEquals("UNRESOLVED_MOVEMENTS",currentItem().valuationState)
       assertNull(currentItem().amounts)
       assertEquals("INCOMPLETE",currentValuation().state)
       assertEquals("REVIEW",inventoryCheck().state)
       val openingId=postOpening(openingWithObligations())
       val postedStock=jdbc.queryForMap("""SELECT movement_id,quantity,carrying_amount FROM finance_gl_opening_stock_value
           WHERE organization_id=? AND opening_journal_id=?""",org,openingId)
       val verifiedStockCost=desk.stockCostCoverage(org,0).records.single{it.movementId==stockMovement}
       assertEquals("OPENING_VALUED",verifiedStockCost.costState)
       assertEquals(openingId,verifiedStockCost.journalId)
       assertEquals(stockAsset,verifiedStockCost.inventoryAccountId)
       assertEquals(0,stockValue.compareTo(verifiedStockCost.carryingAmount!!.toBigDecimal()))
       assertEquals("EGP",verifiedStockCost.currency)
       assertFalse(desk.stockCostCoverage(org,0).isClosingValuation)
       val openingValuation=currentItem()
       assertEquals("VALUED",openingValuation.valuationState)
       assertEquals(0,quantity.compareTo(openingValuation.warehouseQuantity.toBigDecimal()))
       assertEquals(0,stockValue.compareTo(openingValuation.amounts!!.single().amount.toBigDecimal()))
       assertFalse(currentValuation().isHistoricalClosingValuation)
       val openingAccount=currentValuation().accounts.single{it.inventoryAccountId==stockAsset&&it.currency=="EGP"}
       assertEquals(0,stockValue.compareTo(openingAccount.knownCarryingAmount.toBigDecimal()))
       assertEquals(0,stockValue.compareTo(openingAccount.ledgerAmount.toBigDecimal()))
       assertEquals(0,BigDecimal.ZERO.compareTo(openingAccount.differenceToKnown.toBigDecimal()))
       assertEquals(FinancePeriodReadinessCheck("PERIOD_END_INVENTORY","PASS",0),inventoryCheck())
       val recordedBalances=desk.balances(org,period,true,true,true)
       val differentLedger=recordedBalances.copy(rows=recordedBalances.rows.map { account ->
           if (account.accountId==stockAsset) account.copy(closingDebit="126.50") else account
       })
       assertEquals(FinancePeriodReadinessCheck("PERIOD_END_INVENTORY","BLOCKED",1),
           periodInventory.check(differentLedger,afterPeriod))
       val splitCost=jdbc.queryForList("""SELECT finance_stock_acquisition_share(100,0,1,3) AS first,
           finance_stock_acquisition_share(100,1,2,3) AS second,finance_stock_acquisition_share(100,2,3,3) AS third""").single()
       assertEquals(0,BigDecimal("100").compareTo((splitCost["first"] as BigDecimal)+(splitCost["second"] as BigDecimal)+(splitCost["third"] as BigDecimal)))
       assertEquals(0,BigDecimal("33.333334").compareTo(splitCost["second"] as BigDecimal))
       assertNull(jdbc.queryForObject("SELECT finance_stock_acquisition_share(100,2,4,3)",BigDecimal::class.java))
       assertEquals(stockMovement,postedStock["movement_id"])
       assertEquals(0,quantity.compareTo(postedStock["quantity"] as BigDecimal))
       assertEquals(0,stockValue.compareTo(postedStock["carrying_amount"] as BigDecimal))
       assertEquals(1L,jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE organization_id=? AND stock_item_id=?",Long::class.java,org,stockItem))
       assertEquals(0,quantity.compareTo(jdbc.queryForObject(
           "SELECT on_hand_qty FROM stock_balance WHERE stock_item_id=? AND storage_location_id=?",BigDecimal::class.java,stockItem,location)))
       rejectedOpening{postOpening(openingPayload(fixed,equity))}
       val stockCostSavepoint=connection.setSavepoint()
       try {
           val dest=UUID.randomUUID();val otherDest=UUID.randomUUID()
           for((loc,code) in listOf(dest to "SYNTH-COST-DEST",otherDest to "SYNTH-COST-OTHER")){
               insert("""INSERT INTO storage_location(id,organization_id,warehouse_id,code,name,kind,lifecycle_state)
                   VALUES(?,?,?,?,'Synthetic cost location','WAREHOUSE','ACTIVE')""",loc,org,warehouse,code)
           }
           fun transfer(from:UUID,to:UUID,qty:String,hour:Long):UUID{
               val id=UUID.randomUUID()
               insert("""INSERT INTO stock_movement(id,stock_item_id,organization_id,operation_id,quantity,unit_code,movement_type,
                   from_storage_location_id,to_storage_location_id,occurred_at,recorded_at,recorded_by,correlation_id,reason_code)
                   VALUES(?,?,?,?,?,'SYNTH-PC','TRANSFER',?,?,?,?,?,'synthetic-cost-transfer','TRANSFER')""",
                   id,stockItem,org,UUID.randomUUID(),BigDecimal(qty),from,to,t.plusHours(hour),t.plusHours(hour),creator)
               return id
           }
           fun candidate(id:UUID)=jdbc.queryForList("SELECT * FROM finance_stock_cost_flow_candidate WHERE organization_id=? AND movement_id=?",org,id).singleOrNull()
           val laterTransfer=connection.setSavepoint()
           try {
               transfer(location,dest,"3",24L*50)
               assertEquals("INCOMPLETE",currentValuation().state)
               assertEquals(FinancePeriodReadinessCheck("PERIOD_END_INVENTORY","PASS",0),inventoryCheck())
               assertEquals("REVIEW",inventoryCheck(nextPeriod).state)
           } finally { connection.rollback(laterTransfer); connection.releaseSavepoint(laterTransfer) }
           val first=transfer(location,dest,"3",16)
           val second=transfer(location,otherDest,"2",17)
           val back=transfer(dest,location,"1",18)
           assertNull(candidate(second));assertNull(candidate(back))
           assertEquals("UNRESOLVED_MOVEMENTS",currentItem().valuationState)
           assertNull(currentItem().amounts)
           assertEquals(stockMovement,checkNotNull(candidate(first))["source_movement_id"])
           fun record(movement:UUID,actor:UUID=journalRecorder,overrideAmount:BigDecimal?=null):UUID{
               val id=UUID.randomUUID()
               val source=checkNotNull(candidate(movement))
               insert("""INSERT INTO finance_stock_cost_flow(id,operation_id,organization_id,movement_id,source_movement_id,root_movement_id,
                   root_journal_id,stock_item_id,currency,inventory_account_id,quantity,amount,root_quantity,root_amount,source_quantity,source_amount,
                   authorization_reference,recorded_by_user_id,recorded_at,correlation_id)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'SYNTHETIC-COST-AUTH',?,?,'synthetic-cost-flow')""",
                   id,UUID.randomUUID(),org,movement,source["source_movement_id"],source["root_movement_id"],source["root_journal_id"],
                   stockItem,source["currency"],source["inventory_account_id"],source["quantity"],overrideAmount?:source["amount"],
                   source["root_quantity"],source["root_amount"],source["source_quantity"],source["source_amount"],actor,t.plusHours(19))
               return id
           }
           rejectedOpening{record(first,creator)}
           rejectedOpening{record(first,overrideAmount=BigDecimal("0.01"))}
           val firstFlow=record(first)
           // Moving inventory between locations is not consumption.
           assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_stock_consumption_basis WHERE organization_id=? AND flow_id=?",Long::class.java,org,firstFlow))
           assertNull(FinanceSettlementLedgerStore(jdbc).source(org,"STOCK_CONSUMPTION",firstFlow))
           assertTrue(settlementSourcePair("STOCK_CONSUMPTION","SC"))
           assertFalse(settlementSourcePair("STOCK_CONSUMPTION","AP"))
           assertNull(candidate(first))
           assertEquals(stockMovement,checkNotNull(candidate(second))["source_movement_id"])
           record(second)
           assertEquals(first,checkNotNull(candidate(back))["source_movement_id"])
           record(back)
           val coverage=jdbc.queryForMap("SELECT * FROM finance_stock_full_cost_coverage WHERE organization_id=? AND movement_id=?",org,first)
           assertEquals("COST_FLOW_ALLOCATED",coverage["cost_state"])
           assertEquals(firstFlow,coverage["flow_id"]);assertEquals(openingId,coverage["journal_id"])
           assertEquals(4L,jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE organization_id=? AND stock_item_id=?",Long::class.java,org,stockItem))
           val layers=jdbc.queryForList("SELECT remaining_quantity,remaining_amount FROM finance_stock_cost_input_layer WHERE organization_id=? AND stock_item_id=?",org,stockItem)
           assertEquals(0,quantity.compareTo(layers.fold(BigDecimal.ZERO){sum,r->sum+(r["remaining_quantity"] as BigDecimal)}))
           assertEquals(0,stockValue.compareTo(layers.fold(BigDecimal.ZERO){sum,r->sum+(r["remaining_amount"] as BigDecimal)}))
           val transferred=currentItem()
           assertEquals("VALUED",transferred.valuationState)
           assertEquals(0,quantity.compareTo(transferred.warehouseQuantity.toBigDecimal()))
           assertEquals(0,stockValue.compareTo(transferred.amounts!!.single().amount.toBigDecimal()))
           assertNull(candidate(transfer(location,dest,"1",20)))
           assertNull(currentItem().amounts)
           rejectedOpening{insert("UPDATE finance_stock_cost_flow SET authorization_reference='MUTATED-REFERENCE' WHERE id=?",firstFlow)}
       } finally {connection.rollback(stockCostSavepoint);connection.releaseSavepoint(stockCostSavepoint)}
       // Canonical count, discrepancy, approval and applied adjustment, over
       // the real opening carrying layer. No new ledger source is invented.
       val stocktakeCostSavepoint=connection.setSavepoint()
       try {
           fun applyStocktakeDelta(delta:BigDecimal,hour:Long):UUID {
               val session=UUID.randomUUID();val snap=UUID.randomUUID();val count=UUID.randomUUID()
               val discrepancy=UUID.randomUUID();val request=UUID.randomUUID();val movement=UUID.randomUUID()
               val at=t.plusHours(hour)
               val balance=jdbc.queryForMap("SELECT * FROM stock_balance WHERE organization_id=? AND stock_item_id=? AND storage_location_id=?",org,stockItem,location)
               val expected=balance["on_hand_qty"] as BigDecimal
               val counted=expected+delta
               val version=balance["version"]
               val itemVersion=jdbc.queryForObject("SELECT version FROM stock_item WHERE organization_id=? AND id=?",Long::class.java,org,stockItem)
               insert("""INSERT INTO stocktake_session(id,organization_id,warehouse_id,root_storage_location_id,state,
                   created_by,created_at,updated_at,correlation_id) VALUES(?,?,?,?,'DRAFT',?,?,?,'synthetic-finance-stocktake')""",
                   session,org,warehouse,location,creator,at,at)
               insert("""INSERT INTO stocktake_snapshot_line(id,stocktake_session_id,organization_id,stock_item_id,storage_location_id,
                   expected_on_hand_qty,expected_reserved_qty,expected_damaged_qty,expected_quarantine_qty,unit_code,
                   stock_balance_version,stock_item_version,snapshot_at) VALUES(?,?,?,?,?,?,?,?,?,'SYNTH-PC',?,?,?)""",
                   snap,session,org,stockItem,location,expected,balance["reserved_qty"],balance["damaged_qty"],balance["quarantine_qty"],version,itemVersion,at)
               insert("UPDATE stocktake_session SET state='ACTIVE',snapshot_at=?,updated_at=?,version=version+1 WHERE id=?",at,at,session)
               insert("""INSERT INTO stock_count_record(id,stocktake_session_id,snapshot_line_id,organization_id,stock_item_id,
                   storage_location_id,counted_quantity,unit_code,counted_by,counted_at,operation_id,correlation_id)
                   VALUES(?,?,?,?,?,?,?,'SYNTH-PC',?,?,?,'synthetic-finance-stocktake')""",count,session,snap,org,stockItem,location,counted,creator,at,UUID.randomUUID())
               insert("UPDATE stocktake_session SET state='SUBMITTED',submitted_by=?,submitted_at=?,updated_at=?,version=version+1 WHERE id=?",creator,at,at,session)
               insert("""INSERT INTO inventory_discrepancy(id,stocktake_session_id,snapshot_line_id,latest_count_record_id,
                   organization_id,stock_item_id,storage_location_id,expected_quantity,counted_quantity,variance_quantity,
                   snapshot_balance_version,current_balance_version,source_changed_since_snapshot,state,created_by,created_at,updated_at)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,false,'ADJUSTMENT_REQUESTED',?,?,?)""",discrepancy,session,snap,count,org,stockItem,location,
                   expected,counted,delta,version,version,creator,at,at)
               val approve=approval("INVENTORY_ADJUSTMENT_REQUEST",request,1,"INVENTORY_ADJUSTMENT_STANDARD",creator,at)
               insert("""INSERT INTO inventory_adjustment_request(id,inventory_discrepancy_id,stocktake_session_id,organization_id,stock_item_id,
                   storage_location_id,delta_quantity,unit_code,reason,requested_by,requested_at,approval_request_id,approval_status)
                   VALUES(?,?,?,?,?,?,?,'SYNTH-PC','Synthetic count variance',?,?,?,'PENDING')""",request,discrepancy,session,org,stockItem,location,delta,creator,at,approve)
               assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_stocktake_applied_adjustment WHERE adjustment_id=?",Long::class.java,request))
               insert("""INSERT INTO stock_movement(id,stock_item_id,organization_id,operation_id,quantity,unit_code,movement_type,
                   from_storage_location_id,to_storage_location_id,inventory_adjustment_request_id,occurred_at,recorded_at,recorded_by,correlation_id,reason_code)
                   VALUES(?,?,?,?,?,'SYNTH-PC','ADJUSTMENT',?,?,?,?,?,?,'synthetic-finance-stocktake','ADJUSTMENT')""",
                   movement,stockItem,org,UUID.randomUUID(),delta.abs(),location.takeIf{delta.signum()<0},location.takeIf{delta.signum()>0},request,at,at,creator)
               assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_stocktake_applied_adjustment WHERE movement_id=?",Long::class.java,movement))
               insert("""UPDATE inventory_adjustment_request SET approval_status='APPROVED',applied_movement_id=?,applied_by=?,applied_at=?,
                   version=version+1 WHERE id=?""",movement,creator,at,request)
               insert("UPDATE inventory_discrepancy SET state='CLOSED',updated_at=?,version=version+1 WHERE id=?",at,discrepancy)
               insert("UPDATE stocktake_session SET state='CLOSED',closed_by=?,closed_at=?,updated_at=?,version=version+1 WHERE id=?",creator,at,at,session)
               return movement
           }
           val shortage=applyStocktakeDelta(BigDecimal("-2"),16)
           val before=desk.stockCostCoverage(org,0).records.single{it.movementId==shortage}
           assertEquals("SHORTAGE_COST_REQUIRED",before.costState)
           assertEquals("-2",before.adjustmentDelta)
           assertEquals("10.123456",before.adjustmentExpectedQuantity)
           assertEquals("8.123456",before.adjustmentCountedQuantity)
           assertNull(before.carryingAmount)
           val flowStore=FinanceStockFlowStore(jdbc)
           assertNull(flowStore.candidate(org,shortage,creator))
           val cost=checkNotNull(flowStore.candidate(org,shortage,journalRecorder))
           assertEquals("ADJUSTMENT",cost.movementType)
           assertEquals(stockMovement,cost.sourceMovementId)
           val flowId=UUID.randomUUID()
           rejectedOpening{flowStore.record(journalRecorder,cost.copy(amount="0.01"),flowId,UUID.randomUUID(),
               "SYNTHETIC-STOCKTAKE-COST",t.plusHours(17),"wrong-stocktake-cost")}
           flowStore.record(journalRecorder,cost,flowId,UUID.randomUUID(),"SYNTHETIC-STOCKTAKE-COST",t.plusHours(17),"synthetic-stocktake-cost")
           val valued=desk.stockCostCoverage(org,0).records.single{it.movementId==shortage}
           assertEquals("SHORTAGE_COST_ALLOCATED",valued.costState)
           assertEquals(flowId,valued.flowId)
           assertEquals(cost.amount,valued.carryingAmount)
           assertNull(valued.consumptionJournalId)
           assertEquals(0,(stockValue-cost.amount.toBigDecimal()).compareTo(jdbc.queryForObject(
               "SELECT remaining_amount FROM finance_stock_cost_input_layer WHERE organization_id=? AND movement_id=?",BigDecimal::class.java,org,stockMovement)))
           assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_stock_cost_input_layer WHERE organization_id=? AND movement_id=?",Long::class.java,org,shortage))
           val surplus=applyStocktakeDelta(BigDecimal("1"),18)
           val gain=desk.stockCostCoverage(org,0).records.single{it.movementId==surplus}
           assertEquals("SURPLUS_VALUATION_REQUIRED",gain.costState)
           assertEquals("1",gain.adjustmentDelta)
           assertNull(gain.carryingAmount)
           assertNull(flowStore.candidate(org,surplus,journalRecorder))
           assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_stock_cost_input_layer WHERE organization_id=? AND movement_id=?",Long::class.java,org,surplus))
           assertEquals(3L,jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE organization_id=? AND stock_item_id=?",Long::class.java,org,stockItem))
           val otherIncome=chart("OTHER_INCOME","SYNTH-STOCKTAKE-INCOME")
           val policy="SYNTH_STOCKTAKE_GL"
           approval("FINANCE_STOCKTAKE_POSTING",UUID.randomUUID(),1L,policy,bankPreparer,t.plusHours(17))
           fun prepare(movement:UUID,id:UUID,amount:BigDecimal,flow:UUID?,counterpart:UUID,reference:String,proof:UUID?,sha:String?,hour:Long){
               val source=jdbc.queryForMap("SELECT * FROM finance_stocktake_applied_adjustment WHERE organization_id=? AND movement_id=?",org,movement)
               insert("""INSERT INTO finance_stocktake_posting_proposal(id,operation_id,organization_id,adjustment_id,movement_id,
                   cost_flow_id,delta_quantity,amount,currency,period_id,inventory_account_id,counterpart_account_id,
                   valuation_reference,treatment_reference,evidence_id,evidence_sha256,subject_version,policy_key,policy_version,prepared_by_user_id,created_at)
                   VALUES(?,?,?,?,?,?,?,?,'EGP',?,?,?,?,?,?,?,1,?,1,?,?)""",
                   id,UUID.randomUUID(),org,source["adjustment_id"],movement,flow,source["delta_quantity"],amount,period,stockAsset,counterpart,
                   reference,"SYNTHETIC-APPROVED-STOCKTAKE-TREATMENT",proof,sha,policy,bankPreparer,t.plusHours(hour))
           }
           val posting=FinanceSettlementLedgerStore(jdbc)
           val shortageProposal=UUID.randomUUID()
           rejectedOpening{prepare(shortage,shortageProposal,BigDecimal("0.01"),flowId,expenseGl,"SYNTHETIC-STOCKTAKE-COST",null,null,17)}
           rejectedOpening{prepare(shortage,shortageProposal,cost.amount.toBigDecimal(),flowId,otherIncome,"SYNTHETIC-STOCKTAKE-COST",null,null,17)}
           prepare(shortage,shortageProposal,cost.amount.toBigDecimal(),flowId,expenseGl,"SYNTHETIC-STOCKTAKE-COST",null,null,17)
           assertNull(posting.source(org,"STOCKTAKE_ADJUSTMENT",shortageProposal))
           approval("FINANCE_STOCKTAKE_POSTING",shortageProposal,1L,policy,bankPreparer,t.plusHours(18))
           val lossSource=checkNotNull(posting.source(org,"STOCKTAKE_ADJUSTMENT",shortageProposal))
           val lossRequest=FinanceSettlementPost(UUID.randomUUID(),"STOCKTAKE_ADJUSTMENT",shortageProposal,"ST",period,expenseGl,stockAsset,lossSource.amount,"EGP")
           rejectedOpening{posting.insert(org,reviewer,lossRequest,lossSource,UUID.randomUUID(),t.plusHours(19),"wrong-stocktake-reviewer")}
           rejectedOpening{posting.insert(org,journalRecorder,lossRequest.copy(creditAccountId=otherIncome),lossSource,UUID.randomUUID(),t.plusHours(19),"wrong-stocktake-credit")}
           val lossJournal=UUID.randomUUID()
           posting.insert(org,journalRecorder,lossRequest,lossSource,lossJournal,t.plusHours(19),"synthetic-shortage-post")
           rejectedOpening{posting.insert(org,journalRecorder,lossRequest.copy(operationId=UUID.randomUUID()),lossSource,UUID.randomUUID(),t.plusHours(19),"duplicate-stocktake-post")}
           // The unvalued surplus keeps the item incomplete even after the shortage is posted.
           assertNull(currentItem().amounts)
           val loss=desk.stockCostCoverage(org,0).records.single{it.movementId==shortage}
           assertEquals("SHORTAGE_COST_POSTED",loss.costState);assertEquals(lossJournal,loss.adjustmentJournalId)
           val surplusProposal=UUID.randomUUID()
           val surplusAdjustment=checkNotNull(gain.adjustmentId)
           val proofSha="f".repeat(64)
           val wrongProof=evidence("FINANCE_STOCKTAKE_VALUATION",UUID.randomUUID(),proofSha)
           val proof=evidence("FINANCE_STOCKTAKE_VALUATION",surplusAdjustment,proofSha)
           rejectedOpening{prepare(surplus,surplusProposal,BigDecimal("11"),null,otherIncome,"SYNTHETIC-DOCUMENTED-SURPLUS",wrongProof,proofSha,19)}
           rejectedOpening{prepare(surplus,surplusProposal,BigDecimal("11"),null,sales,"SYNTHETIC-DOCUMENTED-SURPLUS",proof,proofSha,19)}
           prepare(surplus,surplusProposal,BigDecimal("11"),null,otherIncome,"SYNTHETIC-DOCUMENTED-SURPLUS",proof,proofSha,19)
           assertNull(posting.source(org,"STOCKTAKE_ADJUSTMENT",surplusProposal))
           assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_stock_cost_root WHERE organization_id=? AND movement_id=?",Long::class.java,org,surplus))
           // An approved proposal without delivery must not be postable, even through direct SQL.
           val absentDelivery=connection.setSavepoint()
           try {
               approval("FINANCE_STOCKTAKE_POSTING",surplusProposal,1L,policy,bankPreparer,t.plusHours(20))
               val unserved=checkNotNull(posting.source(org,"STOCKTAKE_ADJUSTMENT",surplusProposal))
               val unservedPost=FinanceSettlementPost(UUID.randomUUID(),"STOCKTAKE_ADJUSTMENT",surplusProposal,"ST",period,stockAsset,otherIncome,unserved.amount,"EGP")
               rejectedOpening{posting.insert(org,journalRecorder,unservedPost,unserved,UUID.randomUUID(),t.plusHours(21),"unserved-surplus")}
           } finally {connection.rollback(absentDelivery);connection.releaseSavepoint(absentDelivery)}
           approval("FINANCE_STOCKTAKE_POSTING",surplusProposal,1L,policy,bankPreparer,t.plusHours(20)){approvalId->
               insert("""INSERT INTO finance_stocktake_review_delivery(approval_request_id,reviewer_user_id,organization_id,
                   proposal_id,subject_version,evidence_id,evidence_sha256,delivered_at) VALUES(?,?,?,?,1,?,?,?)""",
                   approvalId,reviewer,org,surplusProposal,proof,proofSha,t.plusHours(19).plusMinutes(30))
           }
           val gainSource=checkNotNull(posting.source(org,"STOCKTAKE_ADJUSTMENT",surplusProposal))
           val gainRequest=FinanceSettlementPost(UUID.randomUUID(),"STOCKTAKE_ADJUSTMENT",surplusProposal,"ST",period,stockAsset,otherIncome,gainSource.amount,"EGP")
           val gainJournal=UUID.randomUUID()
           posting.insert(org,journalRecorder,gainRequest,gainSource,gainJournal,t.plusHours(21),"synthetic-surplus-post")
           val gained=desk.stockCostCoverage(org,0).records.single{it.movementId==surplus}
           assertEquals("SURPLUS_COST_POSTED",gained.costState);assertEquals(gainJournal,gained.adjustmentJournalId)
           assertEquals("11",gained.carryingAmount);assertEquals(gainJournal,gained.journalId)
           assertEquals(0,BigDecimal("11").compareTo(jdbc.queryForObject("SELECT remaining_amount FROM finance_stock_cost_input_layer WHERE organization_id=? AND movement_id=?",BigDecimal::class.java,org,surplus)))
           val reconciledItem=currentItem()
           assertEquals("VALUED",reconciledItem.valuationState)
           assertEquals(0L,reconciledItem.unpostedCount)
           assertEquals(0L,reconciledItem.mismatchCount)
           val expectedRemaining=stockValue-cost.amount.toBigDecimal()+BigDecimal("11")
           assertEquals(0,expectedRemaining.compareTo(reconciledItem.amounts!!.single().amount.toBigDecimal()))
           val reconciled=currentValuation().accounts.single{it.inventoryAccountId==stockAsset&&it.currency=="EGP"}
           assertEquals(0,expectedRemaining.compareTo(reconciled.knownCarryingAmount.toBigDecimal()))
           assertEquals(0,BigDecimal.ZERO.compareTo(reconciled.differenceToKnown.toBigDecimal()))
           val balances=desk.balances(org,period,true,true,false)
           assertEquals(0,BigDecimal("11").compareTo(balances.rows.single{it.accountId==otherIncome}.periodCredit.toBigDecimal()))
           assertEquals(FinancePeriodReadinessCheck("PERIOD_END_INVENTORY","PASS",0),inventoryCheck())
           assertEquals(3L,jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE organization_id=? AND stock_item_id=?",Long::class.java,org,stockItem))
       } finally {connection.rollback(stocktakeCostSavepoint);connection.releaseSavepoint(stocktakeCostSavepoint)}
       rejectedOpening{insert("UPDATE finance_gl_opening_journal SET source_reference='MUTATED-REFERENCE' WHERE id=?",openingId)}
       rejectedOpening{
           insert("""INSERT INTO finance_gl_period(id,organization_id,date_start,date_end,state,approved_company_period_reference,created_at)
               VALUES(?,?,?,?,'OPEN','SYNTHETIC-BEFORE-CUTOVER',?)""",
               UUID.randomUUID(),org,day.minusDays(30),day.minusDays(16),t.plusHours(16))
       }
       val initial=desk.balances(org,period,true,true,false)
       assertEquals("RECORDED_OPENING_PLUS_PRIOR_MOVEMENTS",initial.openingBasis)
       assertEquals(listOf("EGP"),initial.recordedOpeningCurrencies)
       assertTrue(initial.totals.single().balanced)
       assertEquals(0,initial.rows.single{it.accountId==fixed}.openingDebit.toBigDecimal().compareTo(BigDecimal("250")))
       assertEquals(0,initial.rows.single{it.accountId==fixed}.periodDebit.toBigDecimal().signum())
       assertEquals(0,initial.rows.single{it.accountId==stockAsset}.openingDebit.toBigDecimal().compareTo(stockValue))
       assertEquals(0,initial.rows.single{it.accountId==stockAsset}.periodDebit.toBigDecimal().signum())
       assertEquals(0,initial.totals.single().recognizedResult.toBigDecimal().compareTo(balances.totals.single().recognizedResult.toBigDecimal()))
       assertEquals(9L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))
       assertEquals(9,desk.ledger(org,period,0,true,true,includeOpening=true).journals.size)
       val openingCarry=desk.balances(org,nextPeriod,true,true,false)
       assertEquals(0,openingCarry.rows.single{it.accountId==fixed}.closingDebit.toBigDecimal().compareTo(BigDecimal("250")))
       assertTrue(openingCarry.totals.single().balanced)
       assertFalse(openingCarry.isCompanyWideTrialBalance)
       val position=initial.positions.single()
       assertTrue(position.equationBalances)
       assertEquals(0,position.equity.toBigDecimal().compareTo(BigDecimal("585.50")))
       assertEquals(0,position.cumulativeRecognizedResult.toBigDecimal().compareTo(initial.totals.single().recognizedResult.toBigDecimal()))
       assertFalse(initial.isCompleteBalanceSheet)
       assertFalse(initial.isCompleteCashFlowStatement)
       assertEquals(setOf("BANK_ASSET","CASH_ASSET"),initial.treasury.map{it.accountKind}.toSet())
       initial.treasury.forEach{treasury->
           val account=initial.rows.single{it.accountKind==treasury.accountKind}
           assertTrue(treasury.movementBalances)
           assertEquals(0,treasury.debits.toBigDecimal().compareTo(account.periodDebit.toBigDecimal()))
           assertEquals(0,treasury.credits.toBigDecimal().compareTo(account.periodCredit.toBigDecimal()))
           val sources=initial.treasurySources.filter{it.accountKind==treasury.accountKind}
           assertEquals(0,sources.fold(BigDecimal.ZERO){sum,s->sum+s.debits.toBigDecimal()}.compareTo(treasury.debits.toBigDecimal()))
           assertEquals(0,sources.fold(BigDecimal.ZERO){sum,s->sum+s.credits.toBigDecimal()}.compareTo(treasury.credits.toBigDecimal()))
       }
       assertTrue(initial.treasurySources.none{it.sourceKind in setOf("OPENING_BALANCE","IMPREST_EXPENSE","AR","AP")})
       val flow=initial.cashFlow.single()
       assertTrue(flow.reconcilesToLedger)
       assertEquals("EGP",flow.currency)
       assertTrue(initial.treasurySources.filter{it.sourceKind=="BANK_VOID"}.isNotEmpty())
       assertTrue(initial.treasurySources.filter{it.sourceKind=="BANK_VOID"}.all{it.category=="ACCOUNTING_ADJUSTMENT"})
       assertTrue(initial.treasurySources.filter{it.sourceKind in setOf("EMPLOYEE_FUNDING","EMPLOYEE_RETURN")}.all{it.category=="UNCLASSIFIED"})
       assertEquals(0,flow.categories.single{it.category=="UNCLASSIFIED"}.net.toBigDecimal().compareTo(return30-funding80))
       assertEquals(0,flow.categories.single{it.category=="ACCOUNTING_ADJUSTMENT"}.net.toBigDecimal().compareTo(-bank100))
       assertEquals(0,flow.totalMovement.toBigDecimal().compareTo(flow.closingNet.toBigDecimal()-flow.carriedNet.toBigDecimal()))
       assertTrue(openingCarry.treasurySources.isEmpty())
       assertTrue(openingCarry.cashFlow.single().categories.isEmpty())
       assertTrue(openingCarry.cashFlow.single().reconcilesToLedger)
       assertTrue(openingCarry.treasury.all{it.netMovement.toBigDecimal().signum()==0&&it.movementBalances})
       // The historical source is not another invoice or sales/expense journal.
       val historicalAr=jdbc.queryForMap("""SELECT id,ledger_fingerprint_sha256 FROM finance_gl_opening_obligation
           WHERE organization_id=? AND opening_journal_id=? AND source_kind='AR'""",org,openingId)
       val historicalAp=jdbc.queryForMap("""SELECT id,ledger_fingerprint_sha256 FROM finance_gl_opening_obligation
           WHERE organization_id=? AND opening_journal_id=? AND source_kind='AP'""",org,openingId)
       val arId=historicalAr["id"] as UUID;val apId=historicalAp["id"] as UUID
       assertEquals(0,initial.rows.single{it.accountId==receivable}.openingDebit.toBigDecimal().compareTo(BigDecimal("200")))
       assertEquals(0,initial.rows.single{it.accountId==payable}.openingCredit.toBigDecimal().compareTo(money))
       assertEquals(1L,jdbc.queryForObject("SELECT count(*) FROM finance_ar_issued_invoice WHERE organization_id=?",Long::class.java,org))
       assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM finance_ap_posted_journal WHERE organization_id=?",Long::class.java,org))
       assertTrue(desk.exposure(org,"AR",day,0).records.any{it.journalId==arId&&it.openingDocumentReference=="SYNTHETIC-OLD-AR"})
       assertTrue(desk.exposure(customer,"AR",day,0).records.isEmpty())
       val importedArReceipt=recordBankAllocation(actualBankIds[0],bank100,allocationRecorder,arId,
           historicalAr["ledger_fingerprint_sha256"] as String,t.plusHours(17))
       val apProposal=UUID.randomUUID()
       insert("""INSERT INTO finance_cash_voucher_proposal(id,operation_id,organization_id,cashbox_id,source_kind,
           source_journal_id,direction,currency,amount,source_ledger_sha256,voucher_reference,reason_reference,
           approval_subject_version,policy_key,prepared_by_user_id,created_at)
           VALUES(?,?,?,?,'AP',?,'PAYMENT','EGP',?,?,?,?,505,?,?,?)""",apProposal,UUID.randomUUID(),org,cashbox,apId,cash50,
           historicalAp["ledger_fingerprint_sha256"] as String,"SYNTH-OLD-AP-CASH","SYNTHETIC-SUPPLIER-PAYMENT",voucherPolicy,creator,t.plusHours(16))
       val apEvidence=evidence("FINANCE_CASH_VOUCHER",apProposal,"7".repeat(64))
       val apApproval=approval("FINANCE_CASH_VOUCHER",apProposal,505,voucherPolicy,creator,t.plusHours(16))
       val apRecord=UUID.randomUUID()
       insert("""INSERT INTO finance_cash_voucher_record(id,operation_id,organization_id,proposal_id,cashbox_id,source_kind,
           source_journal_id,direction,amount,currency,approval_request_id,custody_evidence_id,recorded_by_user_id,recorded_at,correlation_id)
           VALUES(?,?,?,?,?,'AP',?,'PAYMENT',?,'EGP',?,?,?,?,'synthetic-old-supplier-payment')""",
           apRecord,UUID.randomUUID(),org,apProposal,cashbox,apId,cash50,apApproval,apEvidence,cashCustodian,t.plusHours(17))
       fun postHistorical(kind:String,type:String,sourceId:UUID,debit:UUID,credit:UUID,expected:BigDecimal) {
           val source=checkNotNull(settlementStore.source(org,type,sourceId))
           assertEquals(debit,source.debitAccountId);assertEquals(credit,source.creditAccountId)
           assertEquals(0,source.amount.toBigDecimal().compareTo(expected))
           val request=FinanceSettlementPost(UUID.randomUUID(),type,sourceId,kind,period,debit,credit,source.amount,"EGP")
           settlementStore.insert(org,journalRecorder,request,source,UUID.randomUUID(),t.plusHours(18),"synthetic-historical-settlement")
       }
       postHistorical("AR","BANK_ALLOCATION",importedArReceipt,bankGl,receivable,bank100)
       postHistorical("AP","CASH_VOUCHER",apRecord,payable,cashGl,cash50)
       val afterCutover=desk.balances(org,period,true,true,false)
       assertTrue(afterCutover.totals.single().balanced)
       assertEquals(0,afterCutover.totals.single().recognizedResult.toBigDecimal().compareTo(initial.totals.single().recognizedResult.toBigDecimal()))
       assertEquals(0,afterCutover.rows.single{it.accountId==payable}.closingCredit.toBigDecimal().compareTo(bank100))
       assertEquals(0,desk.exposure(org,"AR",day,0).records.single{it.journalId==arId}.outstanding!!.toBigDecimal().compareTo(bank100))
       assertEquals(0,desk.exposure(org,"AP",day,0).records.single{it.journalId==apId}.outstanding!!.toBigDecimal().compareTo(bank100))
       assertEquals(0,jdbc.queryForObject("SELECT cash_on_hand FROM finance_cashbox_balance WHERE organization_id=? AND cashbox_id=?",BigDecimal::class.java,org,cashbox)!!.signum())
       assertTrue(afterCutover.cashFlow.single().reconcilesToLedger)
       // The new source shares the same bank/cash capacity, with no double recognition.
       rejectedOpening{recordBankAllocation(actualBankIds[1],money,alternativeRecorder,arId,historicalAr["ledger_fingerprint_sha256"] as String,t.plusHours(19))}
       assertEquals(11L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))
       val historicalCustody=checkNotNull(jdbc.queryForObject("""SELECT id FROM finance_gl_opening_employee_obligation
           WHERE organization_id=? AND opening_journal_id=? AND draft_kind='FINANCIAL_IMPREST'""",UUID::class.java,org,openingId))
       val historicalAdvance=checkNotNull(jdbc.queryForObject("""SELECT id FROM finance_gl_opening_employee_obligation
           WHERE organization_id=? AND opening_journal_id=? AND draft_kind='EMPLOYEE_ADVANCE'""",UUID::class.java,org,openingId))
       assertEquals(1L,jdbc.queryForObject("SELECT count(*) FROM finance_employee_funding_record WHERE organization_id=?",Long::class.java,org))
       assertNull(settlementStore.source(org,"EMPLOYEE_FUNDING",historicalCustody))
       assertEquals(0,initial.rows.single{it.accountId==advanceGl}.openingDebit.toBigDecimal().compareTo(bank100))
       assertEquals(0,initial.rows.single{it.accountId==custodyGl}.openingDebit.toBigDecimal().compareTo(BigDecimal("60")))
       rejectedOpening{recordEmployeeSettlement("IMPREST_RECEIPTS_ACCEPTED",null,BigDecimal("60.000001"),historicalCustody,t.plusHours(19))}
       rejectedOpening{recordEmployeeSettlement("IMPREST_RECEIPTS_ACCEPTED",null,expense20,historicalAdvance,t.plusHours(19))}
       val oldReceipts=recordEmployeeSettlement("IMPREST_RECEIPTS_ACCEPTED",null,expense20,historicalCustody,t.plusHours(19))
       val oldSource=checkNotNull(settlementStore.source(org,"IMPREST_EXPENSE",oldReceipts))
       assertEquals(historicalCustody,oldSource.employeeFundingRecordId)
       assertEquals(custodyGl,oldSource.creditAccountId)
       assertEquals("COST",oldSource.requiredDebitKind)
       settlementStore.insert(org,journalRecorder,FinanceSettlementPost(UUID.randomUUID(),"IMPREST_EXPENSE",oldReceipts,
           "EI",period,expenseGl,custodyGl,oldSource.amount,"EGP",accountingTreatmentRef="SYNTHETIC-FIRST-COST-RECOGNITION"),
           oldSource,UUID.randomUUID(),t.plusHours(20),"historical-custody-receipts")
       assertEquals(0,BigDecimal("40").compareTo(jdbc.queryForObject("SELECT remaining_amount FROM finance_employee_custody_balance WHERE organization_id=? AND id=?",
           BigDecimal::class.java,org,historicalCustody)))
       assertEquals(0,desk.balances(org,period,true,true,false).rows.single{it.accountId==custodyGl}.closingDebit.toBigDecimal().compareTo(BigDecimal("40")))
       assertEquals(12L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))

       // Financing is independently approved bank credit, not customer receipt or income.
       val capitalSource=UUID.randomUUID()
       insert("""INSERT INTO finance_financing_source(id,operation_id,organization_id,source_kind,agreement_reference,
           funder_reference,currency,authorized_amount,control_account_id,authorization_reference,registered_by_user_id,registered_at)
           VALUES(?,?,?,'OWNER_CAPITAL','SYNTH-CAPITAL','Synthetic funder','EGP',100,?,'SYNTH-FINANCE-AUTH',?,?)""",
           capitalSource,UUID.randomUUID(),org,equity,creator,t)
       val loanSource=UUID.randomUUID()
       val loanAccount=chart("OTHER_LIABILITY","FINANCING-LOAN")
       insert("""INSERT INTO finance_financing_source(id,operation_id,organization_id,source_kind,agreement_reference,
           funder_reference,currency,authorized_amount,control_account_id,authorization_reference,registered_by_user_id,registered_at)
           VALUES(?,?,?,'OWNER_LOAN','SYNTH-LOAN','Synthetic lender','EGP',100,?,'SYNTH-FINANCE-AUTH',?,?)""",
           loanSource,UUID.randomUUID(),org,loanAccount,creator,t)
       fun recordFinancing(sourceId:UUID,bankLine:UUID,amount:BigDecimal,approvalType:String="FINANCE_FINANCING_RECEIPT",movement:String="RECEIPT"):UUID{
           val proposal=UUID.randomUUID();val hash="8".repeat(64);val proof=evidence("FINANCE_FINANCING_RECEIPT",proposal,hash)
           val policy="FINANCE_FINANCING_RECEIPT"
           if(movement=="PRINCIPAL_REPAY")insert("""INSERT INTO finance_financing_receipt_draft(id,operation_id,organization_id,financing_source_id,
               bank_statement_line_id,amount,currency,prepared_by_user_id,created_at,movement_kind)
               VALUES(?,?,?,?,?,?,'EGP',?,?,?)""",proposal,UUID.randomUUID(),org,sourceId,bankLine,amount,issuer,t.plusHours(19),movement)
           insert("""INSERT INTO finance_financing_receipt_proposal(id,operation_id,organization_id,financing_source_id,bank_statement_line_id,
               evidence_id,evidence_sha256,amount,currency,review_version,policy_key,prepared_by_user_id,created_at,movement_kind)
               VALUES(?,?,?,?,?,?,?,?,'EGP',1234,?,?,?,?)""",proposal,UUID.randomUUID(),org,sourceId,bankLine,proof,hash,amount,policy,issuer,t.plusHours(19),movement)
           val approved=approval(approvalType,proposal,1234,policy,issuer,t.plusHours(20))
           val receipt=UUID.randomUUID()
           insert("""INSERT INTO finance_financing_receipt_record(id,operation_id,organization_id,proposal_id,financing_source_id,bank_statement_line_id,
               evidence_id,approval_request_id,amount,currency,recorded_by_user_id,recorded_at,correlation_id,movement_kind)
               VALUES(?,?,?,?,?,?,?,?,?,'EGP',?,?,'synthetic-financing-receipt',?)""",receipt,UUID.randomUUID(),org,proposal,sourceId,bankLine,proof,approved,amount,bankImporter,t.plusHours(if(movement=="RECEIPT")21L else 23L),movement)
           return receipt
       }
       val beforeFinancing=desk.balances(org,period,true,true,false)
       val priorMatch=jdbc.queryForObject("SELECT match_sha256 FROM finance_bank_reconciliation_snapshot WHERE organization_id=? AND intake_id=?",String::class.java,org,intake)
       approval("FINANCE_FINANCING_RECEIPT",UUID.randomUUID(),1234,"FINANCE_FINANCING_RECEIPT",issuer,t.plusHours(20))
       rejectedOpening{recordFinancing(capitalSource,actualBankIds[2],expense20)}
       rejectedOpening{recordFinancing(capitalSource,actualBankIds[0],expense20)}
       rejectedOpening{recordFinancing(capitalSource,actualBankIds[1],expense20,"FINANCE_EMPLOYEE_SETTLEMENT")}
       rejectedOpening{recordFinancing(capitalSource,actualBankIds[1],BigDecimal("100.000001"))}
       val receipt=recordFinancing(capitalSource,actualBankIds[1],BigDecimal("40"))
       val receiptTwo=recordFinancing(loanSource,actualBankIds[1],BigDecimal("60"))
       val capitalBalance=jdbc.queryForMap("SELECT recorded_amount,posted_amount,remaining_authorized_amount FROM finance_financing_receipt_balance WHERE organization_id=? AND id=?",org,capitalSource)
       assertEquals(0,BigDecimal("40").compareTo(capitalBalance["recorded_amount"] as BigDecimal))
       assertEquals(0,(capitalBalance["posted_amount"] as BigDecimal).signum())
       assertEquals(0,BigDecimal("60").compareTo(capitalBalance["remaining_authorized_amount"] as BigDecimal))
       assertNotEquals(priorMatch,jdbc.queryForObject("SELECT match_sha256 FROM finance_bank_reconciliation_snapshot WHERE organization_id=? AND intake_id=?",String::class.java,org,intake))
       assertEquals(0,bank100.compareTo(jdbc.queryForObject("SELECT sum(amount) FROM finance_bank_committed_usage WHERE organization_id=? AND bank_statement_line_id=?",BigDecimal::class.java,org,actualBankIds[1])))
       rejectedOpening{recordFinancing(loanSource,actualBankIds[1],BigDecimal("0.000001"))}
       rejectedOpening{recordBankAllocation(actualBankIds[1],expense20,alternativeRecorder,arId,historicalAr["ledger_fingerprint_sha256"] as String,t.plusHours(22))}
       fun postFinancing(id:UUID,kind:String,account:UUID,amount:BigDecimal){
           val s=checkNotNull(settlementStore.source(org,"FINANCING_RECEIPT",id))
           assertEquals(kind,s.sourceKind);assertEquals(bankGl,s.debitAccountId);assertEquals(account,s.creditAccountId)
           assertEquals(0,amount.compareTo(s.amount.toBigDecimal()))
           val req=FinanceSettlementPost(UUID.randomUUID(),"FINANCING_RECEIPT",id,kind,period,bankGl,account,s.amount,"EGP")
           rejectedOpening{settlementStore.insert(org,journalRecorder,req.copy(creditAccountId=sales),s,UUID.randomUUID(),t.plusHours(22),"wrong-financing-class")}
           settlementStore.insert(org,journalRecorder,req,s,UUID.randomUUID(),t.plusHours(22),"synthetic-financing-posting")
           rejectedOpening{settlementStore.insert(org,journalRecorder,req.copy(operationId=UUID.randomUUID()),s,UUID.randomUUID(),t.plusHours(22),"duplicate-financing-posting")}
       }
           val loanRepayBank=UUID.randomUUID()
           insert("""INSERT INTO finance_bank_account_register(id,organization_id,currency,bank_name,masked_account_reference,
               company_approval_reference,state,created_at)
               VALUES(?,?,'EGP','Synthetic loan repayment bank',?,'SYNTHETIC-BANK-APPROVAL','APPROVED',?)""",loanRepayBank,org,"EG****"+loanRepayBank.toString().take(8),t)
           val loanRepayGl=treasury("BANK_ASSET","LOAN-REPAYMENT-BANK",loanRepayBank)
           val loanRepayProposal=UUID.randomUUID()
           val loanRepaySha="4".repeat(64)
           val loanRepayEvidence=evidence("FINANCE_BANK_STATEMENT_INTAKE",loanRepayProposal,loanRepaySha)
           val loanRepayAmount=BigDecimal("250.000000")
           val loanRepayPart=FinanceBankIntakeSourceLine("SYNTH-LOAN-REPAY-"+loanRepayProposal,day,FinanceBankFlow.DEBIT,"EGP",loanRepayAmount,"5".repeat(64))
           val loanRepayDigest=FinanceBankIntakeRules.validate(FinanceBankIntakeSource(org,loanRepayBank,loanRepayEvidence,loanRepaySha,"EGP",day,day,
               loanRepayAmount,BigDecimal.ZERO,listOf(loanRepayPart),true,true)).sourceLinesSha256
           connection.createStatement().use{it.execute("SET CONSTRAINTS ALL DEFERRED")}
           insert("""INSERT INTO finance_bank_statement_intake_proposal(id,operation_id,organization_id,account_id,statement_evidence_id,
               statement_sha256,statement_lines_sha256,date_start,date_end,opening_balance,closing_balance,expected_line_count,source_version,
               policy_key,prepared_by_user_id,created_at) VALUES(?,?,?,?,?,?,?,?,?,250,0,1,910,?,?,?)""",
               loanRepayProposal,UUID.randomUUID(),org,loanRepayBank,loanRepayEvidence,loanRepaySha,loanRepayDigest,day,day,intakePolicy,bankPreparer,t)
           insert("""INSERT INTO finance_bank_statement_intake_proposal_line(id,organization_id,proposal_id,line_number,external_transaction_id,
               booked_on,flow,currency,amount,original_line_sha256) VALUES(?,?,?,1,?,?,'DEBIT','EGP',?,?)""",
               UUID.randomUUID(),org,loanRepayProposal,loanRepayPart.externalTransactionId,day,loanRepayAmount,loanRepayPart.originalLineSha256)
           connection.createStatement().use{it.execute("SET CONSTRAINTS ALL IMMEDIATE");it.execute("SET CONSTRAINTS ALL DEFERRED")}
           val loanRepayApproval=approval("FINANCE_BANK_STATEMENT_INTAKE",loanRepayProposal,910,intakePolicy,bankPreparer)
           val loanRepayIntake=UUID.randomUUID();val loanRepayLine=UUID.randomUUID()
           insert("""INSERT INTO finance_bank_statement_intake(id,operation_id,organization_id,proposal_id,account_id,
               approval_request_id,statement_sha256,statement_lines_sha256,statement_evidence_id,currency,date_start,date_end,opening_balance,
               closing_balance,expected_line_count,imported_by_user_id,imported_at,correlation_id)
               VALUES(?,?,?,?,?,?,?,?,?,'EGP',?,?,250,0,1,?,?,'synthetic-loan-repayment-bank')""",
               loanRepayIntake,UUID.randomUUID(),org,loanRepayProposal,loanRepayBank,loanRepayApproval,loanRepaySha,loanRepayDigest,loanRepayEvidence,day,day,bankImporter,t.plusHours(3))
           insert("""INSERT INTO finance_bank_statement_intake_line(id,organization_id,intake_id,account_id,external_transaction_id,
               booked_on,flow,currency,amount,original_line_sha256) VALUES(?,?,?,?,?,?,'DEBIT','EGP',?,?)""",
               loanRepayLine,org,loanRepayIntake,loanRepayBank,loanRepayPart.externalTransactionId,day,loanRepayAmount,loanRepayPart.originalLineSha256)
           connection.createStatement().use{it.execute("SET CONSTRAINTS ALL IMMEDIATE");it.execute("SET CONSTRAINTS ALL DEFERRED")}

       rejectedOpening{recordFinancing(loanSource,loanRepayLine,BigDecimal("1"),movement="PRINCIPAL_REPAY")}
       postFinancing(receipt,"FC",equity,BigDecimal("40"))
       postFinancing(receiptTwo,"FL",loanAccount,BigDecimal("60"))
       val afterFinancing=desk.balances(org,period,true,true,false)
       assertTrue(afterFinancing.totals.single().balanced)
       assertEquals(0,afterFinancing.totals.single().recognizedResult.toBigDecimal().compareTo(beforeFinancing.totals.single().recognizedResult.toBigDecimal()))
       assertEquals(0,afterFinancing.cashFlow.single().categories.single{it.category=="FINANCING"}.net.toBigDecimal().compareTo(bank100))
       assertTrue(afterFinancing.cashFlow.single().reconcilesToLedger)
       assertEquals(0,BigDecimal("40").compareTo(jdbc.queryForObject("SELECT posted_amount FROM finance_financing_receipt_balance WHERE organization_id=? AND id=?",BigDecimal::class.java,org,capitalSource)))
       assertEquals(14L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))

       fun principal(column:String)=checkNotNull(jdbc.queryForObject(
           "SELECT "+column+" FROM finance_financing_receipt_balance WHERE organization_id=? AND id=?",
           BigDecimal::class.java,org,loanSource))
       assertEquals(0,BigDecimal("60").compareTo(principal("repayable_amount")))
       rejectedOpening{recordFinancing(capitalSource,loanRepayLine,BigDecimal("1"),movement="PRINCIPAL_REPAY")}
       rejectedOpening{recordFinancing(loanSource,actualBankIds[1],BigDecimal("1"),movement="PRINCIPAL_REPAY")}
       rejectedOpening{recordFinancing(loanSource,loanRepayLine,BigDecimal("60.000001"),movement="PRINCIPAL_REPAY")}
       val firstRepayment=recordFinancing(loanSource,loanRepayLine,BigDecimal("25"),movement="PRINCIPAL_REPAY")
       assertEquals(0,BigDecimal("35").compareTo(principal("repayable_amount")))
       assertEquals(0,BigDecimal("60").compareTo(principal("posted_principal_outstanding")))
       rejectedOpening{recordFinancing(loanSource,loanRepayLine,BigDecimal("35.000001"),movement="PRINCIPAL_REPAY")}
       val finalRepayment=recordFinancing(loanSource,loanRepayLine,BigDecimal("35"),movement="PRINCIPAL_REPAY")
       assertEquals(0,principal("repayable_amount").signum())
       fun postRepayment(id:UUID,amount:BigDecimal){
           val s=checkNotNull(settlementStore.source(org,"FINANCING_REPAYMENT",id))
           assertEquals("FL",s.sourceKind);assertEquals(loanAccount,s.debitAccountId);assertEquals(loanRepayGl,s.creditAccountId)
           assertEquals(0,amount.compareTo(s.amount.toBigDecimal()))
           val req=FinanceSettlementPost(UUID.randomUUID(),"FINANCING_REPAYMENT",id,"FL",period,loanAccount,loanRepayGl,s.amount,"EGP")
           rejectedOpening{settlementStore.insert(org,journalRecorder,req.copy(debitAccountId=expenseGl),s,UUID.randomUUID(),t.plusHours(23),"wrong-principal-expense")}
           settlementStore.insert(org,journalRecorder,req,s,UUID.randomUUID(),t.plusHours(23),"synthetic-loan-principal")
       }
       postRepayment(firstRepayment,BigDecimal("25"))
       assertEquals(0,BigDecimal("35").compareTo(principal("posted_principal_outstanding")))
       postRepayment(finalRepayment,BigDecimal("35"))
       assertEquals(0,principal("posted_principal_outstanding").signum())
       assertEquals(0,BigDecimal("40").compareTo(principal("remaining_authorized_amount")))
       val repaid=desk.balances(org,period,true,true,false)
       assertTrue(repaid.totals.single().balanced)
       assertEquals(0,repaid.totals.single().recognizedResult.toBigDecimal().compareTo(beforeFinancing.totals.single().recognizedResult.toBigDecimal()))
       assertEquals(0,BigDecimal("40").compareTo(repaid.cashFlow.single().categories.single{it.category=="FINANCING"}.net.toBigDecimal()))
       assertTrue(repaid.cashFlow.single().reconcilesToLedger)
       assertEquals(16L,jdbc.queryForObject("SELECT journal_count FROM finance_gl_period_close_source WHERE organization_id=? AND period_id=?",Long::class.java,org,period))
       val integrity=jdbc.queryForMap("""SELECT journal_count,checked_journal_count,invalid_journal_count,structurally_balanced
           FROM finance_gl_period_integrity WHERE organization_id=? AND period_id=?""",org,period)
       assertEquals(16L,(integrity["journal_count"] as Number).toLong())
       assertEquals(16L,(integrity["checked_journal_count"] as Number).toLong())
       assertEquals(0L,(integrity["invalid_journal_count"] as Number).toLong())
       assertEquals(true,integrity["structurally_balanced"])
       val readiness=FinancePeriodReadinessStore(jdbc)
       val observed=t.plusDays(60).toInstant()
       val restricted=checkNotNull(readiness.restricted(org,period,observed))
       assertFalse(restricted.fullPostedScope)
       assertNull(restricted.journalCount)
       assertNull(restricted.snapshotSha256)
       assertTrue(restricted.controlDifferences.isEmpty())
       assertEquals(listOf("FULL_POSTED_SCOPE"),restricted.checks.map{it.code})
       val closingBalances=desk.balances(org,period,true,true,true)
       val diagnostic=checkNotNull(readiness.read(org,period,observed,closingBalances))
       assertTrue(diagnostic.fullPostedScope)
       assertEquals(16L,diagnostic.journalCount)
       assertEquals("PASS",diagnostic.checks.single{it.code=="POSTED_JOURNAL_INTEGRITY"}.state)
       assertEquals("PASS",diagnostic.checks.single{it.code=="POSTED_TRIAL_BALANCE"}.state)
       assertEquals("PASS",diagnostic.checks.single{it.code=="PERIOD_END_INVENTORY"}.state)
       val reconciliation = jdbc.queryForList("SELECT * FROM finance_period_source_reconciliation(?, ?, ?)",
           org, period, observed.atOffset(ZoneOffset.UTC))
       assertEquals(setOf("PERIOD_END_AP", "PERIOD_END_AR", "PERIOD_END_EMPLOYEE", "PERIOD_END_PAYROLL", "PERIOD_END_TREASURY"),
           reconciliation.map { it["control_code"] }.toSet())
       assertTrue(reconciliation.filter { it["control_code"] in setOf("PERIOD_END_AP", "PERIOD_END_AR", "PERIOD_END_TREASURY") }
           .all { (it["source_count"] as Number).toLong() > 0 })
       assertTrue(diagnostic.sourceEvidenceSha256?.matches(Regex("[0-9a-f]{64}")) == true)
       assertEquals("REVIEW", diagnostic.checks.single { it.code == "PERIOD_END_BANK_BALANCE" }.state)
       assertEquals("REVIEW", diagnostic.checks.single { it.code == "PERIOD_END_CASH_COUNT" }.state)
       assertEquals("PASS", diagnostic.checks.single { it.code == "PERIOD_END_AR_CONTROL_ACCOUNT" }.state)
       val receivableBalance=closingBalances.rows.first { it.accountKind=="CUSTOMER_RECEIVABLE" }
       val mismatchedBalance=closingBalances.copy(rows=closingBalances.rows.map {
           if (it.accountId==receivableBalance.accountId && it.currency==receivableBalance.currency)
               it.copy(closingDebit=(it.closingDebit.toBigDecimal()+BigDecimal.ONE).toPlainString())
           else it
       })
       assertEquals("BLOCKED", FinancePeriodObligationBalances(jdbc).read(mismatchedBalance,observed)
           .checks.single { it.code=="PERIOD_END_AR_CONTROL_ACCOUNT" }.state)
       val otherReceivable = chart("CUSTOMER_RECEIVABLE", "SYNTH-OTHER-AR-CONTROL")
       val movedBalance = mismatchedBalance.copy(rows = mismatchedBalance.rows + receivableBalance.copy(
           accountId = otherReceivable, accountCode = "SYNTH-OTHER-AR-CONTROL",
           closingDebit = "0", closingCredit = "1",
       ))
       val movedDiagnostic = checkNotNull(readiness.read(org, period, observed, movedBalance))
       val controlCode = "PERIOD_END_AR_CONTROL_ACCOUNT"
       assertEquals(FinancePeriodReadinessCheck(controlCode, "BLOCKED", 2),
           movedDiagnostic.checks.single { it.code == controlCode })
       val byAccount = movedDiagnostic.controlDifferences.filter { it.checkCode == controlCode }.associateBy { it.accountCode }
       assertEquals(setOf(receivableBalance.accountCode, "SYNTH-OTHER-AR-CONTROL"), byAccount.keys)
       val originalControl = byAccount.getValue(receivableBalance.accountCode)
       assertEquals("EGP", originalControl.currency)
       val expected = receivableBalance.closingDebit.toBigDecimal() - receivableBalance.closingCredit.toBigDecimal()
       assertEquals(0, expected.compareTo(originalControl.expectedBalance.toBigDecimal()))
       assertEquals(0, (expected + BigDecimal.ONE).compareTo(checkNotNull(originalControl.postedBalance).toBigDecimal()))
       assertEquals(0, BigDecimal.ONE.compareTo(checkNotNull(originalControl.difference).toBigDecimal()))
       assertEquals(FinancePeriodControlDifference(controlCode, "EGP", "SYNTH-OTHER-AR-CONTROL", "0", "-1", "-1"),
           byAccount.getValue("SYNTH-OTHER-AR-CONTROL"))
       assertTrue(jdbc.queryForList("SELECT * FROM finance_period_source_reconciliation(?, ?, ?)",
           UUID.randomUUID(), period, observed.atOffset(ZoneOffset.UTC)).isEmpty())
       assertFalse(diagnostic.canCertifyCompleteClose)
     } finally { connection.rollback() }
   }
 }
}
