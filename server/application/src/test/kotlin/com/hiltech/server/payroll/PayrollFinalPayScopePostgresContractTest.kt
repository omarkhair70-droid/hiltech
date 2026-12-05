package com.hiltech.server.payroll

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager

class PayrollFinalPayScopePostgresContractTest {
    @Test
    fun authorizationBindsExactOffboardingAndLatestIndependentInputApprovalsToVerifiedDocument() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val path = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url, user, password).locations("filesystem:$path").load().migrate()
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { st ->
                st.execute("""
                    CREATE TEMP TABLE payroll_final_pay_scope (LIKE public.payroll_final_pay_scope);
                    CREATE TEMP TABLE offboarding_case (id uuid,organization_id uuid,employee_id uuid,version bigint,last_working_date date,started_at timestamptz);
                    CREATE TEMP TABLE payroll_period (id uuid,organization_id uuid,state text,cutoff_date date);
                    CREATE TEMP TABLE payroll_employee_input_snapshot (organization_id uuid,payroll_period_id uuid,employee_id uuid,employee_state text);
                    CREATE TEMP TABLE payroll_final_pay_document (LIKE public.payroll_final_pay_document);
                    CREATE TEMP TABLE payroll_source_record (id uuid,organization_id uuid,payroll_period_id uuid,source_domain text,
                      employee_id uuid,revision bigint,prepared_by_user_id uuid);
                    CREATE TEMP TABLE approval_request (id uuid,organization_id uuid,subject_id uuid,subject_version bigint,subject_type text,
                      policy_key text,policy_version integer,requester_user_id uuid,state text,completed_at timestamptz);
                    CREATE TEMP TABLE approval_decision (approval_request_id uuid,decision text,subject_version bigint,actor_user_id uuid);
                    CREATE TEMP TABLE approval_policy_version (organization_id uuid,policy_key text,version_number integer,lifecycle_state text,
                      approval_required boolean,step_mode text,reason_required boolean,authority_key text,effective_from timestamptz,effective_to timestamptz);
                    CREATE TEMP TABLE final_pay_fixture AS SELECT
                      gen_random_uuid() AS org,gen_random_uuid() AS period,gen_random_uuid() AS offboarding,gen_random_uuid() AS employee,
                      gen_random_uuid() AS document,gen_random_uuid() AS evidence,gen_random_uuid() AS compensation,gen_random_uuid() AS finance,
                      gen_random_uuid() AS policy,gen_random_uuid() AS author,gen_random_uuid() AS reviewer;
                    INSERT INTO offboarding_case SELECT offboarding,org,employee,3,'2026-11-15','2026-11-01T08:00:00Z' FROM final_pay_fixture;
                    INSERT INTO payroll_period SELECT period,org,'INPUTS_SNAPSHOTTED','2026-11-28' FROM final_pay_fixture;
                    INSERT INTO payroll_employee_input_snapshot SELECT org,period,employee,'OFFBOARDING' FROM final_pay_fixture;
                    INSERT INTO payroll_final_pay_document SELECT org,employee,document,2,evidence,repeat('a',64),
                      'Verified final pay authorization','2026-11-08T08:00:00Z','2026-11-04',NULL FROM final_pay_fixture;
                    INSERT INTO payroll_source_record SELECT compensation,org,period,'COMPENSATION',employee,1,author FROM final_pay_fixture;
                    INSERT INTO payroll_source_record SELECT finance,org,period,'FINANCE',employee,1,author FROM final_pay_fixture;
                    INSERT INTO payroll_source_record SELECT policy,org,period,'POLICY',NULL,1,author FROM final_pay_fixture;
                    INSERT INTO approval_policy_version SELECT org,'PAYROLL_SOURCE_REVIEW',1,'ACTIVE',true,'SINGLE',true,
                      'PAYROLL_SOURCE_REVIEWER','2026-11-01T08:00:00Z',NULL FROM final_pay_fixture;
                    INSERT INTO approval_request SELECT gen_random_uuid(),organization_id,id,1,'PAYROLL_SOURCE_RECORD','PAYROLL_SOURCE_REVIEW',
                      1,prepared_by_user_id,'APPROVED','2026-11-09T08:00:00Z' FROM payroll_source_record;
                    INSERT INTO approval_decision SELECT a.id,'APPROVE',1,f.reviewer FROM approval_request a CROSS JOIN final_pay_fixture f;
                    INSERT INTO payroll_final_pay_scope SELECT gen_random_uuid(),gen_random_uuid(),org,period,offboarding,employee,
                      3,'2026-11-15',1,document,2,evidence,repeat('a',64),compensation,finance,policy,19,1,
                      gen_random_uuid(),1,author,'2026-11-10T08:00:00Z' FROM final_pay_fixture;
                """)
                fun matches() = st.executeQuery("""
                    SELECT public.payroll_final_pay_scope_matches(ROW(s.*)::public.payroll_final_pay_scope) FROM payroll_final_pay_scope s
                """).use { rows ->
                    rows.next()
                    rows.getBoolean(1)
                }
                assertTrue(matches())
                st.execute("UPDATE offboarding_case SET version=4")
                assertFalse(matches())
                st.execute("UPDATE offboarding_case SET version=3")
                st.execute("UPDATE payroll_final_pay_document SET sha256=repeat('b',64)")
                assertFalse(matches())
                st.execute("UPDATE payroll_final_pay_document SET sha256=repeat('a',64)")
                st.execute("UPDATE payroll_employee_input_snapshot SET employee_state='ACTIVE'")
                assertFalse(matches())
                st.execute("UPDATE payroll_employee_input_snapshot SET employee_state='OFFBOARDING'")
                st.execute("UPDATE approval_decision SET actor_user_id=(SELECT author FROM final_pay_fixture)")
                assertFalse(matches())
                st.execute("UPDATE approval_decision SET actor_user_id=(SELECT reviewer FROM final_pay_fixture)")
                assertTrue(matches())
                st.execute("INSERT INTO payroll_source_record SELECT gen_random_uuid(),org,period,'FINANCE',employee,2,author FROM final_pay_fixture")
                assertFalse(matches())
            }
        }
    }
}
