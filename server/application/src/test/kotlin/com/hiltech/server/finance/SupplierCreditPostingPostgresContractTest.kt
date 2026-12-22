package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.time.OffsetDateTime
import java.util.UUID

class SupplierCreditPostingPostgresContractTest {
    @Test
    fun exactStockAndTaxPostOnceWithinOpenPeriodAndAvailablePayable() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url=System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password=System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,password).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url,user,password).use { c ->
            c.createStatement().use { st ->
                // Pin the boundary inputs for the production posting trigger.
                // Warehouse, intake and approval sources have separate contract tests.
                st.execute("""
                    CREATE TEMP TABLE finance_ap_posted_journal(id uuid,organization_id uuid);
                    CREATE TEMP TABLE stock_item(id uuid,organization_id uuid);
                    CREATE TEMP TABLE finance_gl_period(id uuid,organization_id uuid,state text,date_start date,date_end date);
                    CREATE TEMP TABLE finance_gl_period_close(organization_id uuid,period_id uuid);
                    CREATE TEMP TABLE finance_supplier_instruction_control(organization_id uuid,payable_journal_id uuid,reserved_amount numeric,handoff_recorded boolean);
                    CREATE TEMP TABLE finance_supplier_credit_posting_basis (LIKE public.finance_supplier_credit_posting_basis INCLUDING ALL);
                    CREATE TEMP TABLE finance_supplier_credit_posted (LIKE public.finance_supplier_credit_posted INCLUDING ALL);
                    CREATE TRIGGER checked_credit BEFORE INSERT ON finance_supplier_credit_posted
                      FOR EACH ROW EXECUTE FUNCTION public.guard_supplier_credit_posting();
                """)
                val lines = st.executeQuery("SELECT pg_get_viewdef('public.finance_supplier_credit_posted_line'::regclass)").use {
                    it.next()
                    it.getString(1).replace("public.finance_supplier_credit_posted", "pg_temp.finance_supplier_credit_posted")
                }
                st.execute("CREATE TEMP VIEW credit_lines AS $lines")
            }
            fun exec(sql:String,vararg data:Any?)=c.prepareStatement(sql).use { ps ->
                data.forEachIndexed { i, value -> ps.setObject(i+1,value) }
                ps.executeUpdate()
            }
            val org=UUID.randomUUID()
            val note=UUID.randomUUID()
            val period=UUID.randomUUID()
            val payable=UUID.randomUUID()
            val item=UUID.randomUUID()
            val dispatch=UUID.randomUUID()
            val origin=UUID.randomUUID()
            val ap=UUID.randomUUID()
            val inventory=UUID.randomUUID()
            val tax=UUID.randomUUID()
            val reviewer=UUID.randomUUID()
            val preparer=UUID.randomUUID()
            val operator=UUID.randomUUID()
            val approval=UUID.randomUUID()
            val at=OffsetDateTime.parse("2026-11-30T09:00:00Z")
            exec("INSERT INTO finance_gl_period VALUES(?,?,'OPEN','2026-11-01','2026-11-30')",period,org)
            exec("INSERT INTO finance_ap_posted_journal VALUES(?,?)",payable,org)
            exec("INSERT INTO stock_item VALUES(?,?)",item,org)
            exec("""
                INSERT INTO finance_supplier_credit_posting_basis(organization_id,note_id,approval_request_id,payable_journal_id,
                  currency,quantity,net_amount,tax_amount,preparer,reviewer,approved_at,dispatch_movement_id,dispatch_quantity,
                  dispatched_at,stock_item_id,source_movement_id,inventory_account_id,payable_account_id,tax_account_id,
                  carrying_amount,outstanding_amount,prior_tax_credits,original_recoverable_tax)
                VALUES(?,?,?,?,'EGP',2,100,14,?,?,?, ?,3,?, ?,?,?,?, ?,100,120,0,30)
            """,org,note,approval,payable,preparer,reviewer,at.minusHours(1),dispatch,at.minusHours(2),item,origin,inventory,ap,tax)
            fun post(actor:UUID=operator, amount:Int=100, taxAmount:Int=14) = exec("""
                INSERT INTO finance_supplier_credit_posted VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,2,?,?,'EGP',?,?,'synthetic')
            """,UUID.randomUUID(),UUID.randomUUID(),org,note,approval,payable,period,dispatch,origin,item,ap,inventory,tax,amount,taxAmount,actor,at)
            assertEquals("23514",assertThrows(SQLException::class.java) { post(preparer) }.sqlState)
            assertEquals("23514",assertThrows(SQLException::class.java) { post(reviewer) }.sqlState)
            assertEquals("23514",assertThrows(SQLException::class.java) { post(amount=99) }.sqlState)
            assertEquals("23514",assertThrows(SQLException::class.java) { post(taxAmount=15) }.sqlState)
            exec("INSERT INTO finance_supplier_instruction_control VALUES(?,?,7,true)",org,payable)
            assertEquals("23514",assertThrows(SQLException::class.java) { post() }.sqlState)
            exec("DELETE FROM finance_supplier_instruction_control")
            exec("INSERT INTO finance_gl_period_close VALUES(?,?)",org,period)
            assertEquals("23514",assertThrows(SQLException::class.java) { post() }.sqlState)
            exec("DELETE FROM finance_gl_period_close")
            assertEquals(1,post())
            assertEquals("23505",assertThrows(SQLException::class.java) { post() }.sqlState)
            c.createStatement().use { st ->
                st.executeQuery("SELECT gl_account_id,side,amount FROM credit_lines ORDER BY line_number").use { rows ->
                    listOf(Triple(ap,"DEBIT",114),Triple(inventory,"CREDIT",100),Triple(tax,"CREDIT",14)).forEach { (account,side,value) ->
                        assertEquals(true,rows.next())
                        assertEquals(account,rows.getObject(1,UUID::class.java))
                        assertEquals(side,rows.getString(2))
                        assertEquals(0,BigDecimal(value).compareTo(rows.getBigDecimal(3)))
                    }
                    assertEquals(false,rows.next())
                }
            }
        }
    }
}
