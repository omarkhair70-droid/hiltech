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
import java.time.OffsetDateTime
import java.util.UUID

class SupplierClaimPostgresContractTest {
    @Test
    fun approvedSupplierClaimConsumesClearingAndOnlyActualBankCreditOrApprovedWriteOffSettlesIt() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,password).locations("filesystem:$migrations").load().migrate()

        DriverManager.getConnection(url,user,password).use { db ->
            isolatedInputs(db)
            val org = UUID.randomUUID()
            val supplier = UUID.randomUUID()
            val reversal = UUID.randomUUID()
            val credit = UUID.randomUUID()
            val note = UUID.randomUUID()
            val payable = UUID.randomUUID()
            val period = UUID.randomUUID()
            val clearing = UUID.randomUUID()
            val receivable = UUID.randomUUID()
            val expense = UUID.randomUUID()
            val bank = UUID.randomUUID()
            val wrongBank = UUID.randomUUID()
            val register = UUID.randomUUID()
            val creditLine = UUID.randomUUID()
            val preparer = UUID.randomUUID()
            val reviewer = UUID.randomUUID()
            val operator = UUID.randomUUID()
            val binding = UUID.randomUUID()
            val at = OffsetDateTime.parse("2026-11-28T10:00:00Z")
            val day = at.toLocalDate()
            db.update("INSERT INTO organization VALUES(?,?)",supplier,"Test supplier")
            db.update("INSERT INTO finance_supplier_credit_note_intake VALUES(?,?,?,?)",note,org,supplier,"CN-ORIGINAL")
            db.update("INSERT INTO finance_supplier_credit_posted VALUES(?,?,?)",credit,org,note)
            db.update("INSERT INTO finance_ap_posted_journal VALUES(?,?)",payable,org)
            db.update("INSERT INTO finance_gl_period VALUES(?,?,?,?,'OPEN')",period,org,day.minusDays(7),day.plusDays(2))
            listOf(clearing to "OTHER_ASSET",receivable to "SUPPLIER_RECEIVABLE",expense to "EXPENSE",bank to "BANK_ASSET",wrongBank to "BANK_ASSET")
                .forEach { (id,kind) ->
                    db.update("INSERT INTO finance_gl_account VALUES(?,?,?,?,'APPROVED','EGP',?)",
                        id,org,kind,kind,if(id==bank) register else null)
                }
            db.update("""
                INSERT INTO finance_supplier_credit_adjustment_journal VALUES(?,?,?,?,?,'REVERSE',100,'EGP',?)
            """,reversal,org,credit,payable,clearing,at.minusHours(4))
            db.update("INSERT INTO finance_bank_statement_intake_line VALUES(?,?,?,?,?,'EGP',60)",creditLine,org,register,day,"a".repeat(64))
            db.update("""
                INSERT INTO approval_authority_binding VALUES(?,?,?,1,'USER','FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEWER',true,?,NULL)
            """,binding,org,reviewer,at.minusDays(1))
            db.update("""
                INSERT INTO approval_policy_version VALUES(?,'FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEW',1,'ACTIVE',
                    true,'SINGLE','FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEWER',?,NULL)
            """,org,at.minusDays(1))

            fun proposal(action: String, account: UUID, amount: Int, bankLine: UUID? = null, originalRefund: UUID? = null): Pair<UUID,UUID> {
                val proposed = UUID.randomUUID()
                val approval = UUID.randomUUID()
                db.update("""
                    INSERT INTO finance_supplier_claim_proposal(id,organization_id,operation_id,reversal_id,action,period_id,
                        account_id,bank_line_id,amount,document_reference,document_on,reason,policy_version,reviewer_binding_id,
                        reviewer_binding_version,prepared_by,prepared_at,original_refund_id)
                    VALUES(?,?,?,?,?,?,?,?,?,'Contract proof',?,'Supported commercial claim',1,?,1,?,?,?)
                """,proposed,org,UUID.randomUUID(),reversal.takeUnless { action=="DISPATCH_LOSS" },action,period,account,bankLine,amount,day,binding,preparer,at,originalRefund)
                db.update("""
                    INSERT INTO approval_request VALUES(?,?,'FINANCE_SUPPLIER_COMMERCIAL_CLAIM','FINANCE_SUPPLIER_COMMERCIAL_CLAIM_REVIEW',
                        ?,1,1,?,'APPROVED',?)
                """,approval,org,proposed,preparer,at.plusMinutes(1))
                db.update("INSERT INTO approval_decision VALUES(?,'APPROVE',1,?,?)",approval,reviewer,at.plusMinutes(1))
                return proposed to approval
            }

            fun post(journal: UUID, approved: Pair<UUID,UUID>, actor: UUID = operator) =
                db.update("INSERT INTO finance_supplier_claim_posted VALUES(?,?,?,?,?,?,?,'contract')",
                    journal,org,UUID.randomUUID(),approved.first,approved.second,actor,at.plusMinutes(2))

            val recognition = UUID.randomUUID()
            val request = proposal("RECOGNIZE",receivable,100)
            reject { post(recognition,proposal("RECOGNIZE",receivable,99)) }
            reject { post(recognition,proposal("RECOGNIZE",clearing,100)) }
            reject { post(recognition,request,preparer) }
            reject { post(recognition,request,reviewer) }
            db.update("INSERT INTO finance_gl_period_close VALUES(?,?)",org,period)
            reject { post(recognition,request) }
            db.update("DELETE FROM finance_gl_period_close")
            assertEquals(1,post(recognition,request))
            assertEquals(listOf(Triple(receivable,"DEBIT",100),Triple(clearing,"CREDIT",100)),db.lines(recognition))
            reject { post(UUID.randomUUID(),proposal("RECOGNIZE",receivable,100)) }

            val refund = UUID.randomUUID()
            reject { post(refund,proposal("REFUND",wrongBank,55,creditLine)) }
            reject { post(refund,proposal("REFUND",bank,61,creditLine)) }
            assertEquals(1,post(refund,proposal("REFUND",bank,55,creditLine)))
            assertEquals(listOf(Triple(bank,"DEBIT",55),Triple(receivable,"CREDIT",55)),db.lines(refund))
            reject { post(UUID.randomUUID(),proposal("REFUND",bank,5,creditLine)) }

            val writeOff = UUID.randomUUID()
            reject { post(writeOff,proposal("WRITE_OFF",expense,46)) }
            assertEquals(1,post(writeOff,proposal("WRITE_OFF",expense,45)))
            assertEquals(listOf(Triple(expense,"DEBIT",45),Triple(receivable,"CREDIT",45)),db.lines(writeOff))
            reject { post(UUID.randomUUID(),proposal("WRITE_OFF",expense,1)) }
            val correction = UUID.randomUUID()
            reject { post(correction,proposal("VOID_REFUND",receivable,54,creditLine,refund)) }
            reject { post(correction,proposal("VOID_REFUND",receivable,55,creditLine,recognition)) }
            val corrected = proposal("VOID_REFUND",receivable,55,creditLine,refund)
            reject { post(correction,corrected,reviewer) }
            assertEquals(1,post(correction,corrected))
            assertEquals(listOf(Triple(receivable,"DEBIT",55),Triple(bank,"CREDIT",55)),db.lines(correction))
            reject { post(UUID.randomUUID(),proposal("VOID_REFUND",receivable,55,creditLine,refund)) }
            db.createStatement().use { st ->
                st.executeQuery("SELECT available_amount FROM finance_supplier_claim_source").use { rows ->
                    assertEquals(true,rows.next())
                    assertEquals(55,rows.getBigDecimal(1).intValueExact())
                }
                st.executeQuery("SELECT remaining_credit FROM finance_supplier_payment_return_bank_source").use { rows ->
                    assertEquals(true,rows.next())
                    assertEquals(60,rows.getBigDecimal(1).intValueExact())
                }
            }
            assertEquals(1,post(UUID.randomUUID(),proposal("REFUND",bank,55,creditLine)))
            db.createStatement().use { st ->
                st.executeQuery("SELECT available_amount FROM finance_supplier_claim_source").use { rows ->
                    assertEquals(true,rows.next())
                    assertEquals(0,rows.getBigDecimal(1).signum())
                    assertEquals(false,rows.next())
                }
            }

            val response = UUID.randomUUID()
            val dispatch = UUID.randomUUID()
            val original = UUID.randomUUID()
            val item = UUID.randomUUID()
            val inventory = UUID.randomUUID()
            db.update("INSERT INTO stock_item VALUES(?,?)",item,org)
            db.update("INSERT INTO finance_gl_account VALUES(?,?,?,'INVENTORY_ASSET','APPROVED','EGP',NULL)",
                inventory,org,"ORIGINAL_INVENTORY")
            db.update("""
                INSERT INTO pending_dispatch_loss(organization_id,response_id,supplier_organization_id,refused_at,
                    dispatch_movement_id,dispatched_at,stock_item_id,source_movement_id,payable_journal_id,inventory_account_id,
                    currency,acquisition_posted_at,quantity,amount)
                VALUES(?,?,?,?,?,?,?,?,?,?,'EGP',?,2,38)
            """,org,response,supplier,at.minusHours(1),dispatch,at.minusDays(2),item,original,payable,inventory,at.minusDays(3))
            fun loss(amount: Int, quantity: Int = 2, account: UUID = expense): Pair<UUID,UUID> {
                val prepared = proposal("DISPATCH_LOSS",account,amount)
                db.update("""
                    INSERT INTO finance_supplier_dispatch_loss_source(organization_id,proposal_id,response_id,dispatch_movement_id,
                        source_movement_id,payable_journal_id,inventory_account_id,stock_item_id,supplier_organization_id,quantity,currency)
                    VALUES(?,?,?,?,?,?,?,?,?,?,'EGP')
                """,org,prepared.first,response,dispatch,original,payable,inventory,item,supplier,quantity)
                return prepared
            }
            val lossJournal = UUID.randomUUID()
            reject { post(lossJournal,loss(37)) }
            reject { post(lossJournal,loss(38,quantity=1)) }
            reject { post(lossJournal,loss(38,account=clearing)) }
            val lossApproval = loss(38)
            reject { post(lossJournal,lossApproval,preparer) }
            reject { post(lossJournal,lossApproval,reviewer) }
            db.update("INSERT INTO finance_gl_period_close VALUES(?,?)",org,period)
            reject { post(lossJournal,lossApproval) }
            db.update("DELETE FROM finance_gl_period_close")
            assertEquals(1,post(lossJournal,lossApproval))
            assertEquals(listOf(Triple(expense,"DEBIT",38),Triple(inventory,"CREDIT",38)),db.lines(lossJournal))
            reject { post(UUID.randomUUID(),loss(38)) }
            db.createStatement().use { st ->
                st.executeQuery("SELECT response_id,dispatch_movement_id,quantity FROM finance_supplier_dispatch_loss_posted").use { rows ->
                    assertEquals(true,rows.next())
                    assertEquals(response,rows.getObject(1,UUID::class.java))
                    assertEquals(dispatch,rows.getObject(2,UUID::class.java))
                    assertEquals(2,rows.getBigDecimal(3).intValueExact())
                    assertEquals(false,rows.next())
                }
            }

        }
    }

    private fun isolatedInputs(db: Connection) {
        db.createStatement().use { st ->
            st.execute("""
                CREATE TEMP TABLE organization(id uuid,display_name text);
                CREATE TEMP TABLE stock_item(id uuid,organization_id uuid);
                CREATE TEMP TABLE finance_supplier_credit_note_intake(id uuid,organization_id uuid,supplier_organization_id uuid,credit_note_reference text);
                CREATE TEMP TABLE finance_ap_posted_journal(id uuid,organization_id uuid);
                CREATE TEMP TABLE finance_gl_period(id uuid,organization_id uuid,date_start date,date_end date,state text);
                CREATE TEMP TABLE finance_gl_period_close(organization_id uuid,period_id uuid);
                CREATE TEMP TABLE finance_gl_account(id uuid,organization_id uuid,account_code text,account_kind text,state text,currency text,
                    treasury_bank_account_id uuid);
                CREATE TEMP TABLE finance_supplier_credit_posted(id uuid,organization_id uuid,note_id uuid);
                CREATE TEMP TABLE finance_supplier_credit_adjustment_posted(organization_id uuid,credit_id uuid,action text);
                CREATE TEMP TABLE finance_supplier_credit_adjustment_journal(id uuid,organization_id uuid,credit_id uuid,payable_journal_id uuid,
                    account_id uuid,action text,carrying_amount numeric,currency text,posted_at timestamptz);
                CREATE TEMP TABLE finance_bank_statement_intake_line(id uuid,organization_id uuid,account_id uuid,booked_on date,
                    original_line_sha256 text,currency text,amount numeric);
                CREATE TEMP TABLE approval_authority_binding(id uuid,organization_id uuid,principal_user_id uuid,version bigint,
                    principal_type text,authority_key text,active boolean,effective_from timestamptz,effective_to timestamptz);
                CREATE TEMP TABLE approval_policy_version(organization_id uuid,policy_key text,version_number int,lifecycle_state text,
                    approval_required boolean,step_mode text,authority_key text,effective_from timestamptz,effective_to timestamptz);
                CREATE TEMP TABLE approval_request(id uuid,organization_id uuid,subject_type text,policy_key text,
                    subject_id uuid,subject_version bigint,policy_version int,requester_user_id uuid,state text,completed_at timestamptz);
                CREATE TEMP TABLE approval_decision(approval_request_id uuid,decision text,subject_version bigint,actor_user_id uuid,decided_at timestamptz);
                CREATE TEMP TABLE finance_supplier_claim_proposal (LIKE public.finance_supplier_claim_proposal INCLUDING ALL);
                CREATE TEMP TABLE finance_supplier_claim_posted (LIKE public.finance_supplier_claim_posted INCLUDING ALL);
                CREATE TEMP TABLE finance_supplier_dispatch_loss_source (LIKE public.finance_supplier_dispatch_loss_source INCLUDING ALL);
                CREATE TEMP TABLE pending_dispatch_loss (LIKE public.finance_supplier_dispatch_loss_candidate);
                CREATE TRIGGER claim_test_post BEFORE INSERT ON finance_supplier_claim_posted
                    FOR EACH ROW EXECUTE FUNCTION public.guard_supplier_claim_posting();
            """)
            for (suffix in listOf("dispatch_loss_posted","dispatch_loss_ready","journal","line","source","correction","basis")) {
                if (suffix=="basis") st.execute("""
                    CREATE TEMP VIEW finance_supplier_payment_return_bank_source AS
                    SELECT b.*,b.amount-coalesce((SELECT sum(CASE WHEN j.action='VOID_REFUND' THEN -j.amount ELSE j.amount END) FROM finance_supplier_claim_journal j
                        WHERE j.organization_id=b.organization_id AND j.bank_line_id=b.id AND j.action IN ('REFUND','VOID_REFUND')),0) AS remaining_credit
                    FROM finance_bank_statement_intake_line b
                """)
                if (suffix=="dispatch_loss_ready") st.execute("""
                    CREATE TEMP VIEW finance_supplier_dispatch_loss_candidate AS
                    SELECT pending.* FROM pending_dispatch_loss pending
                    WHERE NOT EXISTS (SELECT 1 FROM finance_supplier_dispatch_loss_posted posted
                        WHERE posted.organization_id=pending.organization_id AND posted.response_id=pending.response_id)
                """)
                val name = when {
                    suffix=="correction" -> "finance_supplier_refund_correction_source"
                    suffix.startsWith("dispatch_loss_") -> "finance_supplier_$suffix"
                    else -> "finance_supplier_claim_$suffix"
                }
                val definition = st.executeQuery("SELECT pg_get_viewdef('public.$name'::regclass)").use { row ->
                    row.next()
                    row.getString(1).replace("public.","pg_temp.")
                }
                st.execute("CREATE TEMP VIEW $name AS $definition")
            }
        }
    }

    private fun Connection.update(sql: String,vararg args: Any?): Int = prepareStatement(sql).use { command ->
        args.forEachIndexed { index,value -> command.setObject(index+1,value) }
        command.executeUpdate()
    }

    private fun Connection.lines(journal: UUID) = prepareStatement("""
        SELECT gl_account_id,side,amount FROM finance_supplier_claim_line WHERE journal_id=? ORDER BY line_number
    """).use { command ->
        command.setObject(1,journal)
        command.executeQuery().use { rows ->
            buildList {
                while (rows.next()) add(Triple(rows.getObject(1,UUID::class.java),rows.getString(2),rows.getBigDecimal(3).intValueExact()))
            }
        }
    }

    private fun reject(action: () -> Unit) {
        assertEquals("23514",assertThrows(SQLException::class.java) { action() }.sqlState)
    }
}
