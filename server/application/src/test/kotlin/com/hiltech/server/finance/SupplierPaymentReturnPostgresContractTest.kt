package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

class SupplierPaymentReturnPostgresContractTest {
    @Test
    fun recognizesPartialBankReturnOnlyAgainstItsIndependentDecisionAndLiveBankCredit() {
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
                    CREATE TEMP TABLE finance_supplier_payment_return_proposal (LIKE public.finance_supplier_payment_return_proposal INCLUDING ALL);
                    CREATE TEMP TABLE finance_supplier_payment_return_posted (LIKE public.finance_supplier_payment_return_posted INCLUDING ALL);
                    CREATE TEMP TABLE finance_supplier_payment_refundable_debit (LIKE public.finance_supplier_payment_refundable_debit);
                    CREATE TEMP TABLE finance_supplier_payment_return_bank_source (LIKE public.finance_supplier_payment_return_bank_source);
                    CREATE TEMP TABLE finance_ap_posted_journal(id uuid,organization_id uuid);
                    CREATE TEMP TABLE finance_bank_statement_intake_line(id uuid,organization_id uuid);
                    CREATE TEMP TABLE finance_gl_period(id uuid,organization_id uuid,state text,date_start date,date_end date);
                    CREATE TEMP TABLE finance_gl_period_close(organization_id uuid,period_id uuid);
                    CREATE TEMP TABLE approval_request(id uuid,organization_id uuid,subject_id uuid,subject_type text,
                      policy_key text,subject_version bigint,policy_version int,requester_user_id uuid,state text,completed_at timestamptz);
                    CREATE TEMP TABLE approval_decision(approval_request_id uuid,actor_user_id uuid,decision text,subject_version bigint);
                    CREATE TEMP TABLE approval_authority_binding(organization_id uuid,id uuid,principal_user_id uuid);
                    CREATE TEMP TABLE finance_gl_account(organization_id uuid,id uuid,state text,currency char(3),account_kind text,treasury_bank_account_id uuid);
                    CREATE TEMP TABLE return_fixture AS SELECT
                      gen_random_uuid() AS org,gen_random_uuid() AS payable,gen_random_uuid() AS event,
                      gen_random_uuid() AS original,gen_random_uuid() AS bank,gen_random_uuid() AS bank_gl,
                      gen_random_uuid() AS ap_gl,gen_random_uuid() AS line,gen_random_uuid() AS period,
                      gen_random_uuid() AS preparer,gen_random_uuid() AS reviewer,gen_random_uuid() AS operator,
                      gen_random_uuid() AS binding,gen_random_uuid() AS proposal,gen_random_uuid() AS approval;
                    INSERT INTO finance_ap_posted_journal SELECT payable,org FROM return_fixture;
                    INSERT INTO finance_bank_statement_intake_line SELECT line,org FROM return_fixture;
                    INSERT INTO finance_gl_period SELECT period,org,'OPEN','2026-11-01','2026-11-30' FROM return_fixture;
                    INSERT INTO finance_supplier_payment_refundable_debit SELECT org,event,payable,original,bank,bank_gl,ap_gl,
                      'EGP',100,'2026-11-10','DEBIT-1','Fixture supplier',100 FROM return_fixture;
                    INSERT INTO finance_supplier_payment_return_bank_source SELECT org,line,bank,'EGP','2026-11-11','CREDIT-2',
                      repeat('a',64),50 FROM return_fixture;
                    INSERT INTO finance_supplier_payment_return_proposal SELECT proposal,gen_random_uuid(),org,event,line,40,
                      'Verified partial return',repeat('a',64),900,7,binding,1,preparer,'2026-11-11T10:00:00Z' FROM return_fixture;
                    INSERT INTO approval_request SELECT approval,org,proposal,'FINANCE_SUPPLIER_PAYMENT_RETURN','FINANCE_SUPPLIER_PAYMENT_RETURN_REVIEW',
                      900,7,preparer,'APPROVED','2026-11-12T09:00:00Z' FROM return_fixture;
                    INSERT INTO approval_decision SELECT approval,reviewer,'APPROVE',900 FROM return_fixture;
                    INSERT INTO approval_authority_binding SELECT org,binding,reviewer FROM return_fixture;
                    INSERT INTO finance_gl_account SELECT org,bank_gl,'APPROVED','EGP','BANK_ASSET',bank FROM return_fixture;
                    INSERT INTO finance_gl_account SELECT org,ap_gl,'APPROVED','EGP','SUPPLIER_PAYABLE',NULL FROM return_fixture;
                    CREATE TRIGGER verify_return BEFORE INSERT ON finance_supplier_payment_return_posted
                      FOR EACH ROW EXECUTE FUNCTION public.guard_supplier_payment_return_posted();
                """)
                fun post(actor: String = "operator") = st.executeUpdate("""
                    INSERT INTO finance_supplier_payment_return_posted
                    SELECT gen_random_uuid(),gen_random_uuid(),org,proposal,approval,payable,original,line,period,bank_gl,ap_gl,40,
                      'EGP',$actor,'2026-11-13T09:00:00Z','synthetic-bank-return' FROM return_fixture
                """)
                fun reject(action: () -> Unit) = assertEquals("23514", assertThrows(SQLException::class.java) { action() }.sqlState)
                reject { post("preparer") }
                reject { post("reviewer") }
                st.execute("UPDATE finance_supplier_payment_return_bank_source SET remaining_credit=39")
                reject { post() }
                st.execute("UPDATE finance_supplier_payment_return_bank_source SET remaining_credit=50,original_line_sha256=repeat('b',64)")
                reject { post() }
                st.execute("UPDATE finance_supplier_payment_return_bank_source SET original_line_sha256=repeat('a',64)")
                st.execute("UPDATE finance_gl_period SET state='CLOSED'")
                reject { post() }
                st.execute("UPDATE finance_gl_period SET state='OPEN'")
                assertEquals(1, post())
                assertEquals("23505", assertThrows(SQLException::class.java) { post() }.sqlState)
                val ledger = st.executeQuery("SELECT pg_get_viewdef('public.finance_supplier_payment_return_line'::regclass)").use {
                    it.next()
                    it.getString(1).replace("public.finance_supplier_payment_return_posted", "pg_temp.finance_supplier_payment_return_posted")
                }
                st.execute("CREATE TEMP VIEW return_lines AS $ledger")
                st.executeQuery("""
                    SELECT count(*),sum(amount) FILTER(WHERE side='DEBIT' AND gl_account_id=bank_gl),
                      sum(amount) FILTER(WHERE side='CREDIT' AND gl_account_id=ap_gl)
                    FROM return_lines CROSS JOIN return_fixture
                """).use {
                    it.next()
                    assertEquals(2, it.getInt(1))
                    assertEquals(40, it.getInt(2))
                    assertEquals(40, it.getInt(3))
                }
            }
        }
    }
}
