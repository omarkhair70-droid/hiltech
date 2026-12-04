package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

class SupplierCreditAdjustmentPostgresContractTest {
    @Test
    fun reversesTheExactCreditAndClearsItsCostWithSeparateCurrentApprovals() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url, user, password).locations("filesystem:$migrations").load().migrate()

        DriverManager.getConnection(url, user, password).use { db ->
            prepareIsolatedSources(db)
            val org = UUID.randomUUID()
            val supplier = UUID.randomUUID()
            val original = UUID.randomUUID()
            val payable = UUID.randomUUID()
            val note = UUID.randomUUID()
            val period = UUID.randomUUID()
            val ap = UUID.randomUUID()
            val inventory = UUID.randomUUID()
            val tax = UUID.randomUUID()
            val clearing = UUID.randomUUID()
            val expense = UUID.randomUUID()
            val wrongCurrency = UUID.randomUUID()
            val preparer = UUID.randomUUID()
            val reviewer = UUID.randomUUID()
            val operator = UUID.randomUUID()
            val binding = UUID.randomUUID()
            val at = OffsetDateTime.parse("2026-11-28T10:00:00Z")
            val day = at.toLocalDate()

            db.update("INSERT INTO organization VALUES(?,?)", supplier, "Test supplier")
            db.update("INSERT INTO finance_supplier_credit_note_intake VALUES(?,?,?,?)", note, org, supplier, "CN-001")
            db.update("INSERT INTO finance_ap_posted_journal VALUES(?,?)", payable, org)
            db.update("INSERT INTO finance_gl_period(id,organization_id,state,date_start,date_end) VALUES(?,?,'OPEN',?,?)", period, org, day.minusDays(7), day.plusDays(2))
            listOf(
                ap to "SUPPLIER_PAYABLE", inventory to "INVENTORY_ASSET", tax to "TAX_RECOVERABLE",
                clearing to "OTHER_ASSET", expense to "EXPENSE", wrongCurrency to "EXPENSE",
            ).forEach { (id, kind) ->
                db.update("INSERT INTO finance_gl_account(id,organization_id,account_code,account_name,account_kind,currency,state) VALUES(?,?,?,?,?,?,'APPROVED')",
                    id, org, id.toString(), kind, kind, if (id == wrongCurrency) "USD" else "EGP")
            }
            db.update("""
                INSERT INTO finance_supplier_credit_posted VALUES(?,?,?,?,?,?,?,'EGP',100,14)
            """, original, org, note, payable, ap, tax, at.minusHours(1))
            db.update("""
                INSERT INTO approval_authority_binding VALUES(?,?,?,1,'USER',?,true,?,NULL)
            """, binding, org, reviewer, "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEWER", at.minusDays(1))
            db.update("""
                INSERT INTO approval_policy_version VALUES(?, ?,1,'ACTIVE',true,'SINGLE',?,?,NULL)
            """, org, "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEW", "FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEWER", at.minusDays(1))

            fun proposal(action: String, account: UUID, reference: String, date: LocalDate = day): Pair<UUID, UUID> {
                val id = UUID.randomUUID()
                val approval = UUID.randomUUID()
                db.update("""
                    INSERT INTO finance_supplier_credit_adjustment_proposal VALUES(?,?,?,?,?,?,?,?,?,'Vendor correction terms',1,1,?,1,?,?)
                """, id, UUID.randomUUID(), org, original, action, period, account, reference, date, binding, preparer, at)
                db.update("""
                    INSERT INTO approval_request VALUES(?,?,'FINANCE_SUPPLIER_CREDIT_ADJUSTMENT','FINANCE_SUPPLIER_CREDIT_ADJUSTMENT_REVIEW',
                        ?,1,1,?,'APPROVED',?)
                """, approval, org, id, preparer, at.plusMinutes(1))
                db.update("INSERT INTO approval_decision VALUES(?,'APPROVE',1,?,?)", approval, reviewer, at.plusMinutes(1))
                return id to approval
            }

            fun post(id: UUID, proposal: Pair<UUID, UUID>, action: String, actor: UUID = operator) = db.update("""
                INSERT INTO finance_supplier_credit_adjustment_posted VALUES(?,?,?,?,?,?,?,?,?,?,'contract')
            """, id, UUID.randomUUID(), org, proposal.first, original, action, period, proposal.second, actor, at.plusMinutes(2))

            val reversal = UUID.randomUUID()
            val reversalRequest = proposal("REVERSE", clearing, "Vendor debit note")
            assertRejected { post(reversal, reversalRequest, "REVERSE", preparer) }
            assertRejected { post(reversal, reversalRequest, "REVERSE", reviewer) }
            assertRejected { post(reversal, proposal("REVERSE", inventory, "Duplicate inventory"), "REVERSE") }
            assertRejected { post(reversal, proposal("REVERSE", wrongCurrency, "Foreign currency"), "REVERSE") }
            assertRejected { post(reversal, proposal("REVERSE", expense, "Future document", day.plusDays(1)), "REVERSE") }
            db.update("INSERT INTO finance_gl_period_close VALUES(?,?)", org, period)
            assertRejected { post(reversal, reversalRequest, "REVERSE") }
            db.update("DELETE FROM finance_gl_period_close")
            db.update("UPDATE approval_authority_binding SET version=2")
            assertRejected { post(reversal, reversalRequest, "REVERSE") }
            db.update("UPDATE approval_authority_binding SET version=1")
            assertEquals(1, post(reversal, reversalRequest, "REVERSE"))
            assertRejected { post(UUID.randomUUID(), proposal("REVERSE", expense, "Second reversal"), "REVERSE") }
            assertEquals(listOf(Triple(clearing, "DEBIT", 100), Triple(ap, "CREDIT", 114), Triple(tax, "DEBIT", 14)), db.lines(reversal))

            val close = UUID.randomUUID()
            assertRejected { post(close, proposal("CLEAR_EXPENSE", clearing, "Invalid retention"), "CLEAR_EXPENSE") }
            val clearRequest = proposal("CLEAR_EXPENSE", expense, "Write-off approval")
            assertEquals(1, post(close, clearRequest, "CLEAR_EXPENSE"))
            assertRejected { post(UUID.randomUUID(), proposal("CLEAR_EXPENSE", expense, "Second write-off"), "CLEAR_EXPENSE") }
            assertEquals(listOf(Triple(expense, "DEBIT", 100), Triple(clearing, "CREDIT", 100)), db.lines(close))
            assertRejected { db.update("DELETE FROM finance_supplier_credit_adjustment_posted WHERE id=?", reversal) }
        }
    }

    private fun prepareIsolatedSources(db: Connection) {
        db.createStatement().use { st ->
            st.execute("""
                CREATE TEMP TABLE organization(id uuid,display_name text);
                CREATE TEMP TABLE finance_supplier_credit_note_intake(id uuid,organization_id uuid,supplier_organization_id uuid,credit_note_reference text);
                CREATE TEMP TABLE finance_ap_posted_journal(id uuid,organization_id uuid);
                CREATE TEMP TABLE finance_ap_journal_reversal(organization_id uuid,original_journal_id uuid);
                CREATE TEMP TABLE finance_gl_period(id uuid,organization_id uuid,date_start date,date_end date,state text,
                    approved_company_period_reference text,created_at timestamptz);
                CREATE TEMP TABLE finance_gl_period_close(organization_id uuid,period_id uuid);
                CREATE TEMP TABLE finance_gl_account(id uuid,organization_id uuid,account_code text,account_name text,account_kind text,currency text,state text,
                    approved_company_chart_reference text,created_at timestamptz,treasury_bank_account_id uuid,treasury_cashbox_id uuid);
                CREATE TEMP TABLE finance_supplier_credit_posted(id uuid,organization_id uuid,note_id uuid,payable_journal_id uuid,
                    payable_account_id uuid,tax_account_id uuid,posted_at timestamptz,currency text,carrying_amount numeric,tax_amount numeric);
                CREATE TEMP TABLE approval_authority_binding(id uuid,organization_id uuid,principal_user_id uuid,version bigint,
                    principal_type text,authority_key text,active boolean,effective_from timestamptz,effective_to timestamptz);
                CREATE TEMP TABLE approval_policy_version(organization_id uuid,policy_key text,version_number int,lifecycle_state text,
                    approval_required boolean,step_mode text,authority_key text,effective_from timestamptz,effective_to timestamptz);
                CREATE TEMP TABLE approval_request(id uuid,organization_id uuid,subject_type text,policy_key text,
                    subject_id uuid,subject_version bigint,policy_version int,requester_user_id uuid,state text,completed_at timestamptz);
                CREATE TEMP TABLE approval_decision(approval_request_id uuid,decision text,subject_version bigint,actor_user_id uuid,decided_at timestamptz);
                CREATE TEMP TABLE finance_supplier_credit_adjustment_proposal (LIKE public.finance_supplier_credit_adjustment_proposal INCLUDING ALL);
                CREATE TEMP TABLE finance_supplier_credit_adjustment_posted (LIKE public.finance_supplier_credit_adjustment_posted INCLUDING ALL);
                CREATE TRIGGER post_guard BEFORE INSERT ON finance_supplier_credit_adjustment_posted
                    FOR EACH ROW EXECUTE FUNCTION public.guard_supplier_credit_adjustment_posting();
                CREATE TRIGGER immutable_guard BEFORE UPDATE OR DELETE ON finance_supplier_credit_adjustment_posted
                    FOR EACH ROW EXECUTE FUNCTION public.finance_ap_reject_snapshot_mutation();
            """)
            listOf("source", "basis", "journal", "line").forEach { suffix ->
                val view = "finance_supplier_credit_adjustment_$suffix"
                val definition = st.executeQuery("SELECT pg_get_viewdef('public.$view'::regclass)").use {
                    it.next()
                    it.getString(1).replace("public.", "pg_temp.")
                }
                st.execute("CREATE TEMP VIEW $view AS $definition")
            }
        }
    }

    private fun Connection.update(sql: String, vararg data: Any?): Int = prepareStatement(sql).use { statement ->
        data.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }

    private fun Connection.lines(journal: UUID) = prepareStatement("""
        SELECT gl_account_id,side,amount FROM finance_supplier_credit_adjustment_line WHERE journal_id=? ORDER BY line_number
    """).use { statement ->
        statement.setObject(1, journal)
        statement.executeQuery().use { rows ->
            buildList {
                while (rows.next()) add(Triple(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getBigDecimal(3).intValueExact()))
            }
        }
    }

    private fun assertRejected(action: () -> Unit) {
        assertEquals("23514", assertThrows(SQLException::class.java) { action() }.sqlState)
    }
}
