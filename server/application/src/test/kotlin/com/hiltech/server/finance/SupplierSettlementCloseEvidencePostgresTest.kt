package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

class SupplierSettlementCloseEvidencePostgresTest {
    @Test
    fun aReturnedBankPaymentRequiresItsExactEvidenceAndDoesNotLeakIntoEarlierPeriods() {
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
                    CREATE TEMP TABLE finance_gl_period(id uuid,organization_id uuid,date_start date,date_end date);
                    CREATE TEMP TABLE finance_gl_period_close(organization_id uuid,period_id uuid,closed_at timestamptz);
                    CREATE TEMP TABLE finance_supplier_payment_return_posted(LIKE public.finance_supplier_payment_return_posted);
                    CREATE TEMP TABLE finance_supplier_payment_return_proposal(LIKE public.finance_supplier_payment_return_proposal);
                    CREATE TEMP TABLE approval_request(id uuid,organization_id uuid,state text,subject_type text,subject_id uuid,subject_version bigint);
                    CREATE TEMP TABLE finance_bank_statement_intake_line(id uuid,organization_id uuid,original_line_sha256 char(64),
                      flow text,currency char(3),amount numeric);
                    CREATE TEMP TABLE finance_settlement_gl_journal(id uuid,organization_id uuid,source_type text,source_kind text,
                      source_journal_id uuid,amount numeric,currency char(3),credit_account_id uuid,debit_account_id uuid);
                    CREATE TEMP TABLE finance_gl_period_journal_integrity(LIKE public.finance_gl_period_journal_integrity);
                    CREATE TEMP TABLE finance_bank_committed_usage(LIKE public.finance_bank_committed_usage);
                    CREATE TEMP TABLE close_fixture AS SELECT
                      gen_random_uuid() AS org,gen_random_uuid() AS prior,gen_random_uuid() AS period,gen_random_uuid() AS event,
                      gen_random_uuid() AS proposal,gen_random_uuid() AS payable,gen_random_uuid() AS original,gen_random_uuid() AS line,
                      gen_random_uuid() AS bank_gl,gen_random_uuid() AS ap_gl,gen_random_uuid() AS approval,gen_random_uuid() AS operator;
                    INSERT INTO finance_gl_period SELECT prior,org,'2026-10-01','2026-10-31' FROM close_fixture;
                    INSERT INTO finance_gl_period SELECT period,org,'2026-11-01','2026-11-30' FROM close_fixture;
                    INSERT INTO finance_supplier_payment_return_posted
                      SELECT event,gen_random_uuid(),org,proposal,approval,payable,original,line,period,bank_gl,ap_gl,
                        40,'EGP',operator,'2026-11-13T08:00:00Z','synthetic' FROM close_fixture;
                    INSERT INTO finance_supplier_payment_return_proposal
                      SELECT proposal,gen_random_uuid(),org,gen_random_uuid(),line,40,'Verified bank return',
                        repeat('a',64),1,1,gen_random_uuid(),1,gen_random_uuid(),'2026-11-12T08:00:00Z' FROM close_fixture;
                    INSERT INTO approval_request SELECT approval,org,'APPROVED','FINANCE_SUPPLIER_PAYMENT_RETURN',proposal,1 FROM close_fixture;
                    INSERT INTO finance_bank_statement_intake_line SELECT line,org,repeat('a',64),'CREDIT','EGP',40 FROM close_fixture;
                    INSERT INTO finance_settlement_gl_journal SELECT original,org,'BANK_ALLOCATION','AP',payable,50,'EGP',bank_gl,ap_gl FROM close_fixture;
                    INSERT INTO finance_gl_period_journal_integrity
                      SELECT org,period,'SUPPLIER_PAYMENT_RETURN',event,'EGP','2026-11-13T08:00:00Z',2,40,40,0 FROM close_fixture;
                    INSERT INTO finance_bank_committed_usage SELECT org,line,40 FROM close_fixture;
                    CREATE TRIGGER verify_supplier_close BEFORE INSERT ON finance_gl_period_close
                      FOR EACH ROW EXECUTE FUNCTION public.guard_finance_close_supplier_settlement();
                """)
                fun evidence(period: String, at: String) = st.executeQuery("""
                    SELECT ev.* FROM close_fixture f CROSS JOIN LATERAL
                      public.finance_period_supplier_settlement_evidence(f.org,f.$period,'$at') ev
                """).use { rows ->
                    rows.next()
                    Triple(rows.getLong(1), rows.getLong(2), rows.getString(3))
                }
                val cutoff = "2026-12-01T08:00:00Z"
                val valid = evidence("period", cutoff)
                assertEquals(1L, valid.first)
                assertEquals(0L, valid.second)
                assertEquals(0L, evidence("prior", cutoff).first)
                assertEquals(0L, evidence("period", "2026-11-12T08:00:00Z").first)
                st.execute("UPDATE finance_bank_statement_intake_line SET original_line_sha256=repeat('b',64)")
                assertEquals(1L, evidence("period", cutoff).second)
                val closeSql = "INSERT INTO finance_gl_period_close SELECT org,period,'2026-12-01T08:00:00Z' FROM close_fixture"
                assertEquals("23514", assertThrows(SQLException::class.java) { st.executeUpdate(closeSql) }.sqlState)
                st.execute("UPDATE finance_bank_statement_intake_line SET original_line_sha256=repeat('a',64)")
                st.execute("UPDATE finance_gl_period_journal_integrity SET debit=39")
                assertEquals("23514", assertThrows(SQLException::class.java) { st.executeUpdate(closeSql) }.sqlState)
                st.execute("UPDATE finance_gl_period_journal_integrity SET debit=40")
                st.execute("UPDATE finance_supplier_payment_return_proposal SET bank_line_fingerprint=repeat('c',64)")
                st.execute("UPDATE finance_bank_statement_intake_line SET original_line_sha256=repeat('c',64)")
                val revised = evidence("period", cutoff)
                assertEquals(0L, revised.second)
                assertNotEquals(valid.third, revised.third)
                assertEquals(1, st.executeUpdate(closeSql))
            }
        }
    }
}
