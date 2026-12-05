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
