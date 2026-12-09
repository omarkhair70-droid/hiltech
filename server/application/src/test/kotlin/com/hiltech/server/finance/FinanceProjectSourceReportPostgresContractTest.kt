package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID

class FinanceProjectSourceReportPostgresContractTest {
 @Test fun billingKeepsContractCertificateInvoiceAndReceiptStagesDistinct() {
  assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
  val url=System.getenv("HILTECH_DB_URL")?:"jdbc:postgresql://localhost:5432/hiltech"
  val user=System.getenv("HILTECH_DB_USER")?:"hiltech"
  val pass=System.getenv("HILTECH_DB_PASSWORD")?:"hiltech"
  val root=Path.of(System.getenv("HILTECH_REPO_ROOT")?:".").toAbsolutePath()
  val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")?:root.resolve("database/migrations").toString()
  Flyway.configure().dataSource(url,user,pass).locations("filesystem:$migrations").load().migrate()
  DriverManager.getConnection(url,user,pass).use { c ->
   val jdbc=JdbcTemplate(SingleConnectionDataSource(c,true))
   jdbc.execute("""
       CREATE TEMP TABLE commercial_finance_award_source(organization_id uuid,project_id uuid,opportunity_id uuid,
         contract_id uuid,currency char(3),total_price numeric);
       CREATE TEMP TABLE commercial_contract(id uuid,organization_id uuid,opportunity_id uuid,contract_code text,state text,
         effective_date date,end_date date);
       CREATE TEMP TABLE commercial_service_renewal(opportunity_id uuid,source_contract_id uuid);
       CREATE TEMP TABLE commercial_project_issued_variation_value(organization_id uuid,project_id uuid,contract_id uuid,
         currency char(3),signed_contract_value_change numeric);
       CREATE TEMP TABLE project_progress_certificate_release(organization_id uuid,project_id uuid,certificate_id uuid,published_at timestamptz);
       CREATE TEMP TABLE project_progress_certificate(id uuid,organization_id uuid,project_id uuid,opportunity_id uuid,currency char(3),
         certificate_reference text,gross_value numeric,due_percentage numeric,deduction numeric,tax_amount numeric,billable_amount numeric);
       CREATE TEMP TABLE finance_ar_invoice_candidate(id uuid,organization_id uuid,project_id uuid,opportunity_id uuid,
         signed_contract_id uuid,currency char(3),progress_certificate_id uuid);
       CREATE TEMP TABLE finance_ar_issued_invoice(id uuid,organization_id uuid,candidate_id uuid,currency char(3),invoice_number text,gross_amount numeric);
       CREATE TEMP TABLE finance_ar_posted_journal(id uuid,organization_id uuid,issued_invoice_id uuid,currency char(3),gross_amount numeric);
       CREATE TEMP TABLE finance_ap_ar_source_balance(organization_id uuid,journal_id uuid,currency char(3),source_kind text,
         allocated_amount numeric,outstanding_amount numeric,reversed boolean,gross_amount numeric);
   """.trimIndent())
   for (view in listOf("finance_project_billing_certificate","finance_project_billing_contract")) {
       val sql=jdbc.queryForObject("SELECT pg_get_viewdef('public.$view'::regclass)",String::class.java)!!
       jdbc.execute("CREATE TEMP VIEW $view AS "+sql.replace("public.","pg_temp."))
   }
   val org=UUID.randomUUID()
   val project=UUID.randomUUID()
   val opportunity=UUID.randomUUID()
   val contract=UUID.randomUUID()
   val prior=UUID.randomUUID()
   val certificate=UUID.randomUUID()
   val draft=UUID.randomUUID()
   val invoice=UUID.randomUUID()
   val journal=UUID.randomUUID()
   jdbc.update("INSERT INTO commercial_finance_award_source VALUES (?,?,?,?,'EGP',1000)",org,project,opportunity,contract)
   jdbc.update("""
       INSERT INTO commercial_contract VALUES (?,?,?,'Renewal','SIGNED','2026-12-01','2027-12-01'),
       (?,?,?,'Original','SIGNED','2025-12-02','2026-12-02')
   """.trimIndent(),contract,org,opportunity,prior,org,UUID.randomUUID())
   jdbc.update("INSERT INTO commercial_service_renewal VALUES (?,?)",opportunity,prior)
   jdbc.update("INSERT INTO commercial_project_issued_variation_value VALUES (?,?,?,'EGP',25)",org,project,contract)
   jdbc.update("INSERT INTO project_progress_certificate VALUES (?,?,?,?,'EGP','CERT-2026',105,100,5,0,100)",
       certificate,org,project,opportunity)
   jdbc.update("INSERT INTO project_progress_certificate_release VALUES (?,?,?,'2026-12-03T00:00:00Z')",
       org,project,certificate)
   assertEquals("CERTIFICATE_RELEASED",readProjectBilling(jdbc,org,project,0).certificates.single().billingState)
   jdbc.update("INSERT INTO finance_ar_invoice_candidate VALUES (?,?,?,?,?,'EGP',?)",draft,org,project,opportunity,contract,certificate)
   assertEquals("CANDIDATE_DRAFT",readProjectBilling(jdbc,org,project,0).certificates.single().billingState)
   jdbc.update("INSERT INTO finance_ar_issued_invoice VALUES (?,?,?,'EGP','INV-001',100)",invoice,org,draft)
   assertEquals("INVOICE_ISSUED",readProjectBilling(jdbc,org,project,0).certificates.single().billingState)
   jdbc.update("INSERT INTO finance_ar_posted_journal VALUES (?,?,?,'EGP',100)",journal,org,invoice)
   jdbc.update("INSERT INTO finance_ap_ar_source_balance VALUES (?,?,'EGP','AR',45,55,false,100)",org,journal)
   val result=readProjectBilling(jdbc,org,project,0)
   val term=result.contracts.single()
   assertEquals("OVERLAP",term.renewalDates)
   assertEquals(listOf("1000","25","100","100","100","45","55"),listOf(term.awardedAmount,term.signedVariations,
       term.certifiedAmount,term.issuedAmount,term.postedAmount,term.allocatedAmount,term.outstandingAmount))
   val billed=result.certificates.single()
   assertEquals(listOf("RECEIVABLE_POSTED","INV-001","5","45","55"),listOf(billed.billingState,billed.invoiceNumber,
       billed.deduction,billed.allocatedAmount,billed.outstandingAmount))
   assertEquals(journal,billed.journalId)
   jdbc.update("UPDATE finance_ap_ar_source_balance SET allocated_amount=110,outstanding_amount=-10 WHERE journal_id=?",journal)
   val exception=readProjectBilling(jdbc,org,project,0)
   assertEquals(1L,exception.contracts.single().invoiceExceptions)
   assertEquals(null,exception.contracts.single().allocatedAmount)
   assertEquals("REVIEW_REQUIRED",exception.certificates.single().billingState)
   assertEquals(null,exception.certificates.single().outstandingAmount)
   assertTrue(readProjectBilling(jdbc,UUID.randomUUID(),project,0).contracts.isEmpty())
  }
 }

 @Test fun projectCashAndPostedArApHaveOnlyVerifiedSourceJoinPaths() {
  assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
  val url=System.getenv("HILTECH_DB_URL")?:"jdbc:postgresql://localhost:5432/hiltech"
  val user=System.getenv("HILTECH_DB_USER")?:"hiltech"
  val pass=System.getenv("HILTECH_DB_PASSWORD")?:"hiltech"
  val root=Path.of(System.getenv("HILTECH_REPO_ROOT")?:".").toAbsolutePath()
  val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")
    ?:root.resolve("database/migrations").toString()
  Flyway.configure().dataSource(url,user,pass)
    .locations("filesystem:$migrations").load().migrate()
  DriverManager.getConnection(url,user,pass).use {c->
   c.autoCommit=false
   try {
    val jdbc=JdbcTemplate(SingleConnectionDataSource(c,true))
    assertNotNull(jdbc.queryForObject(
      "SELECT to_regclass('public.finance_project_source_event_current')",
      String::class.java))
    assertTrue(jdbc.queryForObject(
      "SELECT COUNT(*) FROM finance_project_source_event WHERE organization_id=?",
      Long::class.java,UUID.randomUUID())==0L)
    val source=jdbc.queryForObject(
      """SELECT definition FROM pg_views WHERE schemaname='public'
         AND viewname='finance_project_source_event'""",
      String::class.java)
    assertTrue(source?.contains("finance_ar_posted_journal")==true)
    assertTrue(source?.contains("finance_ap_posted_journal")==true)
    assertTrue(source?.contains("finance_expense_reimbursement_record")==true)
    assertTrue(source?.contains("procurement_purchase_requirement")==true)
    val current=jdbc.queryForObject(
      """SELECT definition FROM pg_views WHERE schemaname='public'
         AND viewname='finance_project_source_event_current'""",
      String::class.java)
    assertTrue(current?.contains("finance_stock_project_consumption")==true)
    assertTrue(current?.contains("finance_settlement_gl_journal")==true)
   } finally {c.rollback()}
  }
 }

 @Test fun contributionTakesOnlyRevenueAndExpenseAndKeepsReversalInItsFiscalPeriod() {
  assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
  val url=System.getenv("HILTECH_DB_URL")?:"jdbc:postgresql://localhost:5432/hiltech"
  val user=System.getenv("HILTECH_DB_USER")?:"hiltech"
  val pass=System.getenv("HILTECH_DB_PASSWORD")?:"hiltech"
  val root=Path.of(System.getenv("HILTECH_REPO_ROOT")?:".").toAbsolutePath()
  val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")?:root.resolve("database/migrations").toString()
  Flyway.configure().dataSource(url,user,pass).locations("filesystem:$migrations").load().migrate()
  DriverManager.getConnection(url,user,pass).use { c ->
   val jdbc=JdbcTemplate(SingleConnectionDataSource(c,true))
   val org=UUID.randomUUID()
   val project=UUID.randomUUID()
   val other=UUID.randomUUID()
   val jan=UUID.randomUUID()
   val feb=UUID.randomUUID()
   val ar=UUID.randomUUID()
   val ap=UUID.randomUUID()
   val stock=UUID.randomUUID()
   val reversal=UUID.randomUUID()
   val bank=UUID.randomUUID()
   val foreign=UUID.randomUUID()
   val revenue=UUID.randomUUID()
   val expense=UUID.randomUUID()
   val inventory=UUID.randomUUID()
   val tax=UUID.randomUUID()
   jdbc.execute("""
       CREATE TEMP TABLE finance_project_source_event_current(organization_id uuid,project_id uuid,period_id uuid,
         currency varchar(3),source_kind text,journal_id uuid,source_status text,reversal_journal_id uuid);
       CREATE TEMP TABLE finance_ap_journal_reversal(id uuid,organization_id uuid,target_period_id uuid,currency varchar(3));
       CREATE TEMP TABLE finance_gl_account(id uuid,organization_id uuid,account_kind text);
       CREATE TEMP TABLE finance_gl_period(organization_id uuid,id uuid,date_start date,date_end date);
       CREATE TEMP TABLE finance_ar_posted_journal_line(organization_id uuid,journal_id uuid,line_number int,gl_account_id uuid,side text,amount numeric);
       CREATE TEMP TABLE finance_ap_posted_journal_line(LIKE finance_ar_posted_journal_line);
       CREATE TEMP TABLE finance_ap_journal_reversal_line(organization_id uuid,reversal_id uuid,line_number int,gl_account_id uuid,side text,amount numeric);
       CREATE TEMP TABLE finance_settlement_gl_journal_line(LIKE finance_ar_posted_journal_line);
       CREATE TEMP TABLE finance_asset_accounting_history(organization_id uuid,id uuid,sale_journal_id uuid,
         period_id uuid,currency varchar(3),action text);
       CREATE TEMP TABLE finance_asset_accounting_line(LIKE finance_ar_posted_journal_line);
   """.trimIndent())
   val definition = jdbc.queryForObject("SELECT pg_get_viewdef('public.finance_project_posted_contribution_line'::regclass)",String::class.java)!!
   jdbc.execute("CREATE TEMP VIEW finance_project_posted_contribution_line AS " + definition.replace("public.","pg_temp."))
   jdbc.update("""INSERT INTO finance_gl_period VALUES (?,?,'2026-01-01','2026-01-31'),(?,?,'2026-02-01','2026-02-28')""",org,jan,org,feb)
   jdbc.update("INSERT INTO finance_gl_account VALUES (?,?,'SALES_REVENUE'),(?,?,'EXPENSE'),(?,?,'INVENTORY_ASSET'),(?,?,'TAX_PAYABLE')",
       revenue,org,expense,org,inventory,org,tax,org)
   jdbc.update("""
       INSERT INTO finance_project_source_event_current VALUES
       (?,?,?,'EGP','AR_RECEIVABLE',?,'POSTED',NULL),
       (?,?,?,'EGP','AP_PAYABLE',?,'REVERSED',?),
       (?,?,?,'EGP','STOCK_CONSUMPTION',?,'GL_STOCK_COST_POSTED_SOURCE_CHANGED',NULL),
       (?,?,?,'EGP','BANK_ALLOCATION',?,'POSTED',NULL),
       (?,?,?,'USD','AR_RECEIVABLE',?,'POSTED',NULL),
       (?,?,?,'EUR','AR_RECEIVABLE',?,'POSTED',NULL)
   """.trimIndent(),org,project,jan,ar,org,project,jan,ap,reversal,org,project,jan,stock,
       org,project,jan,bank,org,project,jan,foreign,org,other,jan,UUID.randomUUID())
   jdbc.update("INSERT INTO finance_ap_journal_reversal VALUES (?,?,?,'EGP')",reversal,org,feb)
   jdbc.update("INSERT INTO finance_ar_posted_journal_line VALUES (?,?,1,?,'CREDIT',100),(?,?,2,?,'CREDIT',14),(?,?,1,?,'CREDIT',50)",
       org,ar,revenue,org,ar,tax,org,foreign,revenue)
   jdbc.update("INSERT INTO finance_ap_posted_journal_line VALUES (?,?,1,?,'DEBIT',10),(?,?,2,?,'DEBIT',25)",org,ap,expense,org,ap,inventory)
   jdbc.update("INSERT INTO finance_ap_journal_reversal_line VALUES (?,?,1,?,'CREDIT',10)",org,reversal,expense)
   jdbc.update("INSERT INTO finance_settlement_gl_journal_line VALUES (?,?,1,?,'DEBIT',25),(?,?,1,?,'DEBIT',40)",org,stock,expense,org,bank,expense)
   val rows=postedProjectContribution(jdbc,org,project)
   assertEquals(3,rows.size)
   assertEquals(FinanceProjectPostedContribution(jan,"2026-01-01","2026-01-31","EGP","100","35","65",3,1),
       rows.single { it.periodId == jan && it.currency == "EGP" })
   assertEquals(FinanceProjectPostedContribution(feb,"2026-02-01","2026-02-28","EGP","0","-10","10",1,0),
       rows.single { it.periodId == feb })
   assertEquals("50",rows.single { it.currency == "USD" }.contribution)
   assertTrue(postedProjectContribution(jdbc,UUID.randomUUID(),project).isEmpty())

   val disposal = UUID.randomUUID()
   jdbc.update("INSERT INTO finance_asset_accounting_history VALUES (?,?,?,?,'EGP','SALE_RETIREMENT')",org,disposal,ar,feb)
   jdbc.update("INSERT INTO finance_asset_accounting_line VALUES (?,?,2,?,'DEBIT',100),(?,?,4,?,'DEBIT',20)",
       org,disposal,revenue,org,disposal,expense)
   val withSale = postedProjectContribution(jdbc,org,project)
   assertEquals(rows.single { it.periodId==jan && it.currency=="EGP" },
       withSale.single { it.periodId==jan && it.currency=="EGP" })
   assertEquals(FinanceProjectPostedContribution(feb,"2026-02-01","2026-02-28","EGP","-100","-10","-90",2,0),
       withSale.single { it.periodId==feb })
  }
 }

}
