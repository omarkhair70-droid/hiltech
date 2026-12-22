package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

class SupplierReplacementCostPostgresContractTest {
    @Test
    fun exactSamePeriodReplacementCarriesOriginalValueAndOnlyClosesFullySettledDispatch() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url, user, password).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { st ->
                st.execute("""
                    CREATE TEMP TABLE finance_supplier_replacement_source (LIKE public.finance_supplier_replacement_source);
                    CREATE TEMP TABLE finance_supplier_replacement_cost_current (LIKE public.finance_supplier_replacement_cost_current);
                    CREATE TEMP TABLE finance_stock_ap_acquisition_basis (LIKE public.finance_stock_ap_acquisition_basis);
                    CREATE TEMP TABLE finance_stock_cost_input_layer (LIKE public.finance_stock_cost_input_layer);
                    CREATE TEMP TABLE finance_stock_cost_resolved_movement (LIKE public.finance_stock_cost_resolved_movement);
                    CREATE TEMP TABLE finance_stock_cost_pool_event (LIKE public.finance_stock_cost_pool_event);
                    CREATE TEMP TABLE finance_supplier_credit_posted (LIKE public.finance_supplier_credit_posted);
                    CREATE TEMP TABLE finance_stock_cost_flow (LIKE public.finance_stock_cost_flow INCLUDING ALL);
                    CREATE TEMP TABLE finance_ap_posted_journal(id uuid,organization_id uuid);
                    CREATE TEMP TABLE stock_item(id uuid,organization_id uuid);
                    CREATE TEMP TABLE stock_movement(id uuid,organization_id uuid,recorded_at timestamptz,quantity numeric);
                    CREATE TEMP TABLE finance_gl_period(id uuid,organization_id uuid,state text,date_start date,date_end date);
                    CREATE TEMP TABLE finance_gl_period_close(organization_id uuid,period_id uuid);
                    CREATE TEMP TABLE replacement_fixture AS SELECT
                      gen_random_uuid() AS org,gen_random_uuid() AS payable,gen_random_uuid() AS original,gen_random_uuid() AS dispatch,
                      gen_random_uuid() AS receipt,gen_random_uuid() AS inventory,gen_random_uuid() AS item,gen_random_uuid() AS location,
                      gen_random_uuid() AS operator,gen_random_uuid() AS receiver,gen_random_uuid() AS shipper,gen_random_uuid() AS responder,
                      gen_random_uuid() AS period;
                    INSERT INTO finance_ap_posted_journal SELECT payable,org FROM replacement_fixture;
                    INSERT INTO stock_item SELECT item,org FROM replacement_fixture;
                    INSERT INTO stock_movement SELECT dispatch,org,'2026-11-10T08:00:00Z',3 FROM replacement_fixture;
                    INSERT INTO finance_gl_period SELECT period,org,'OPEN','2026-11-01','2026-11-30' FROM replacement_fixture;
                    INSERT INTO finance_supplier_replacement_source SELECT org,receipt,dispatch,original,item,'EA','RECEIVE',2,
                      '2026-11-12T08:00:00Z','2026-11-12T08:00:00Z',receiver,'2026-11-10T08:00:00Z','2026-11-10T08:00:00Z',
                      shipper,responder,location FROM replacement_fixture;
                    INSERT INTO finance_stock_ap_acquisition_basis(organization_id,movement_id,journal_id,posted_at,invoice_number)
                      SELECT org,original,payable,'2026-11-01T07:00:00Z','ORIGINAL-INVOICE' FROM replacement_fixture;
                    INSERT INTO finance_stock_cost_input_layer SELECT org,original,item,'EA',10,1000,'EGP',inventory,
                      original,payable,10,1000,0,0,10,1000 FROM replacement_fixture;
                """)
                fun shadowView(name: String, vararg sources: String) {
                    val sql = st.executeQuery("SELECT pg_get_viewdef('public.$name'::regclass)").use { rows ->
                        rows.next()
                        val definition = rows.getString(1)
                        sources.fold(definition) { text, source -> text.replace("public.$source", "pg_temp.$source") }
                    }
                    st.execute("CREATE TEMP VIEW $name AS $sql")
                }
                shadowView("finance_supplier_replacement_open_period", "finance_supplier_replacement_source", "finance_gl_period_close", "finance_gl_period")
                shadowView("finance_supplier_replacement_cost_candidate", "finance_supplier_replacement_source", "finance_stock_ap_acquisition_basis",
                    "finance_stock_cost_input_layer", "finance_supplier_replacement_open_period", "finance_stock_cost_flow", "stock_movement",
                    "finance_supplier_credit_posted", "finance_stock_cost_pool_event", "finance_stock_cost_resolved_movement", "finance_gl_period")
                shadowView("finance_supplier_dispatch_credit_coverage", "finance_supplier_replacement_cost_current", "finance_supplier_credit_posted",
                    "finance_stock_ap_acquisition_basis", "stock_movement")
                st.execute("""
                    CREATE TRIGGER test_replacement_guard BEFORE INSERT ON finance_stock_cost_flow
                      FOR EACH ROW EXECUTE FUNCTION public.guard_supplier_replacement_cost_flow();
                """)
                fun number(query: String) = st.executeQuery(query).use { rows -> if (rows.next()) rows.getInt(1) else null }
                fun proposedValue() = number("SELECT amount FROM finance_supplier_replacement_cost_candidate")
                assertEquals(200, proposedValue())
                st.execute("UPDATE finance_supplier_replacement_source SET occurred_at='2026-12-01T08:00:00Z'")
                assertEquals(null, proposedValue())
                st.execute("UPDATE finance_supplier_replacement_source SET occurred_at='2026-11-12T08:00:00Z'")
                st.execute("UPDATE finance_stock_cost_input_layer SET remaining_quantity=1")
                assertEquals(null, proposedValue())
                st.execute("UPDATE finance_stock_cost_input_layer SET remaining_quantity=10")
                fun post(actor: String) = st.executeUpdate("""
                    INSERT INTO finance_stock_cost_flow
                      SELECT gen_random_uuid(),gen_random_uuid(),org,receipt,original,original,payable,item,'EGP',inventory,2,200,
                        10,1000,10,1000,'Verified replacement',$actor,'2026-11-13T08:00:00Z','synthetic' FROM replacement_fixture
                """)
                listOf("receiver", "shipper", "responder").forEach { actor ->
                    assertEquals("23514", assertThrows(SQLException::class.java) { post(actor) }.sqlState)
                }
                st.execute("INSERT INTO finance_gl_period_close SELECT org,period FROM replacement_fixture")
                assertEquals(null, proposedValue())
                assertEquals("23514", assertThrows(SQLException::class.java) { post("operator") }.sqlState)
                st.execute("DELETE FROM finance_gl_period_close")
                assertEquals(1, post("operator"))
                assertEquals("23505", assertThrows(SQLException::class.java) { post("operator") }.sqlState)
                st.execute("""
                    INSERT INTO finance_supplier_replacement_cost_current SELECT f.*,x.dispatch,'2026-11-10T08:00:00Z','2026-11-10T08:00:00Z'
                      FROM finance_stock_cost_flow f CROSS JOIN replacement_fixture x
                """)
                assertEquals(null, number("SELECT amount FROM finance_supplier_dispatch_credit_coverage"))
                st.execute("""
                    INSERT INTO finance_supplier_credit_posted
                      SELECT gen_random_uuid(),gen_random_uuid(),org,gen_random_uuid(),gen_random_uuid(),payable,period,
                        dispatch,original,item,gen_random_uuid(),inventory,NULL,1,100,0,'EGP',operator,
                        '2026-11-13T08:00:00Z','synthetic' FROM replacement_fixture
                """)
                assertEquals(300, number("SELECT amount FROM finance_supplier_dispatch_credit_coverage WHERE has_replacement"))
            }
        }
    }
}
