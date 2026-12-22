package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

class SupplierCreditRevisionPostgresContractTest {
    @Test
    fun replacingAnUnpostedDocumentReusesItsCapacityWithoutMutatingHistory() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url=System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password=System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,password).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url,user,password).use { db ->
            db.createStatement().use { st ->
                st.execute("""
                    CREATE TEMP TABLE finance_supplier_credit_note_intake (LIKE public.finance_supplier_credit_note_intake INCLUDING ALL);
                    CREATE TEMP TABLE finance_ap_posted_journal (id uuid,organization_id uuid);
                    CREATE TEMP TABLE procurement_supplier_return_response (organization_id uuid,id uuid,recorded_at timestamptz);
                    CREATE TEMP TABLE finance_supplier_credit_note_source (LIKE public.finance_supplier_credit_note_source INCLUDING ALL);
                    CREATE TEMP TABLE finance_supplier_credit_note_revisable (organization_id uuid,id uuid);
                """)
                val current=st.executeQuery("SELECT pg_get_viewdef('public.finance_supplier_credit_note_current'::regclass)").use {
                    it.next()
                    it.getString(1).replace("public.finance_supplier_credit_note_intake","pg_temp.finance_supplier_credit_note_intake")
                }
                st.execute("CREATE TEMP VIEW finance_supplier_credit_note_current AS $current")
                st.execute("""CREATE TRIGGER supplier_credit_note_guard BEFORE INSERT ON finance_supplier_credit_note_intake
                      FOR EACH ROW EXECUTE FUNCTION public.guard_supplier_credit_note_intake()""")
            }
            fun write(sql:String,vararg values:Any?)=db.prepareStatement(sql).use { st ->
                values.forEachIndexed { i,v -> st.setObject(i+1,v) }
                st.executeUpdate()
            }
            val org=UUID.randomUUID()
            val supplier=UUID.randomUUID()
            val response=UUID.randomUUID()
            val payable=UUID.randomUUID()
            val author=UUID.randomUUID()
            write("INSERT INTO finance_ap_posted_journal VALUES(?,?)",payable,org)
            write("INSERT INTO procurement_supplier_return_response VALUES(?,?,now())",org,response)
            write("""
                INSERT INTO finance_supplier_credit_note_source(organization_id,response_id,payable_journal_id,
                  supplier_organization_id,currency,invoice_gross,promised_quantity) VALUES(?,?,?,?,'EGP',125,8)
            """,org,response,payable,supplier)
            fun note(id:UUID,revises:UUID?=null,who:UUID=author,quantity:Int=8,net:Int=120,reference:String="SUP-CN") = write("""
                INSERT INTO finance_supplier_credit_note_intake(id,operation_id,organization_id,response_id,payable_journal_id,
                  supplier_organization_id,currency,quantity,net_amount,tax_amount,credit_note_reference,credit_note_line_reference,
                  recorded_by,recorded_at,correlation_id,revises_id,revision_reason)
                VALUES(?,?,?,?,?,?,'EGP',?,?,0,?,'01',?,now(),'test',?,?)
            """,id,UUID.randomUUID(),org,response,payable,supplier,quantity,net,reference,who,revises,
                "Record amount from corrected document".takeIf { revises!=null })
            val original=UUID.randomUUID()
            val revision=UUID.randomUUID()
            assertEquals(1,note(original))
            assertEquals("23505",assertThrows(SQLException::class.java) { note(UUID.randomUUID(), reference="SUP-cn") }.sqlState)
            assertEquals("23514",assertThrows(SQLException::class.java) { note(revision,original) }.sqlState)
            write("INSERT INTO finance_supplier_credit_note_revisable VALUES(?,?)",org,original)
            assertEquals("23514",assertThrows(SQLException::class.java) { note(revision,original,UUID.randomUUID()) }.sqlState)
            assertEquals("23514",assertThrows(SQLException::class.java) { note(revision,original,quantity=9) }.sqlState)
            assertEquals(1,note(revision,original,net=116))
            assertEquals("23505",assertThrows(SQLException::class.java) { note(UUID.randomUUID(),original) }.sqlState)
            db.createStatement().use { st ->
                st.executeQuery("SELECT id,net_amount FROM finance_supplier_credit_note_current").use {
                    assertEquals(true,it.next())
                    assertEquals(revision,it.getObject(1,UUID::class.java))
                    assertEquals(116,it.getInt(2))
                    assertEquals(false,it.next())
                }
                st.executeQuery("SELECT count(*) FROM finance_supplier_credit_note_intake").use {
                    it.next()
                    assertEquals(2,it.getInt(1))
                }
            }
        }
    }
}
