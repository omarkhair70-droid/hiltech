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

class AssetAccountingPostgresContractTest {
    @Test
    fun approvedAssetTreatmentPostsDepreciationAndClearsRetiredCostExactlyOnce() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,password).locations("filesystem:$migrations").load().migrate()

        DriverManager.getConnection(url,user,password).use { db ->
            db.installAssetFixture()
            val org = UUID.randomUUID()
            val asset = UUID.randomUUID()
            val secondAsset = UUID.randomUUID()
            val thirdAsset = UUID.randomUUID()
            val fourthAsset = UUID.randomUUID()
            val source = UUID.randomUUID()
            val opening = UUID.randomUUID()
            val period = UUID.randomUUID()
            val cost = UUID.randomUUID()
            val contra = UUID.randomUUID()
            val expense = UUID.randomUUID()
            val disposalLoss = UUID.randomUUID()
            val disposalGain = UUID.randomUUID()
            val revenue = UUID.randomUUID()
            val secondRevenue = UUID.randomUUID()
            val receivable = UUID.randomUUID()
            val tax = UUID.randomUUID()
            val preparer = UUID.randomUUID()
            val reviewer = UUID.randomUUID()
            val poster = UUID.randomUUID()
            val binding = UUID.randomUUID()
            val now = OffsetDateTime.parse("2026-12-02T12:00:00Z")
            val date = now.toLocalDate()
            db.change("INSERT INTO asset VALUES(?,?,'ACTIVE'),(?,?,'ACTIVE'),(?,?,'ACTIVE'),(?,?,'ACTIVE')",
                asset,org,secondAsset,org,thirdAsset,org,fourthAsset,org)
            db.change("INSERT INTO finance_ap_posted_journal VALUES(?,?)",source,org)
            db.change("INSERT INTO finance_asset_cost_source VALUES(?,'AP',?,1,?,100,'EGP',?,?)",org,source,cost,now.minusDays(5),source)
            db.change("INSERT INTO finance_gl_opening_journal VALUES(?,?,'EGP')",opening,org)
            db.change("INSERT INTO finance_gl_opening_journal_line VALUES(?,?,2,?,'CREDIT',40)",org,opening,contra)
            db.change("INSERT INTO finance_asset_cost_source VALUES(?,'OPENING',?,1,?,100,'EGP',?,?)",
                org,opening,cost,now.minusDays(5),opening)
            db.change("INSERT INTO finance_gl_period VALUES(?,?,?,?,'OPEN','Asset proof period',?)",period,org,date.minusDays(1),date.plusDays(7),now)
            for ((id,kind) in listOf(cost to "FIXED_ASSET",contra to "ACCUMULATED_DEPRECIATION",expense to "EXPENSE",
                disposalLoss to "EXPENSE",disposalGain to "OTHER_INCOME",revenue to "SALES_REVENUE",secondRevenue to "SALES_REVENUE",
                receivable to "CUSTOMER_RECEIVABLE",tax to "TAX_PAYABLE")) {
                db.change("INSERT INTO finance_gl_account VALUES(?,?,?,'APPROVED','EGP')",id,org,kind)
            }
            db.change("""
                INSERT INTO approval_authority_binding VALUES(?,?,?,1,'USER','FINANCE_ASSET_ACCOUNTING_REVIEWER',true,?,NULL)
            """,binding,org,reviewer,now.minusDays(1))
            db.change("""
                INSERT INTO approval_policy_version VALUES(?,'FINANCE_ASSET_ACCOUNTING_REVIEW',1,'ACTIVE',
                    true,'SINGLE','FINANCE_ASSET_ACCOUNTING_REVIEWER',?,NULL)
            """,org,now.minusDays(1))

            fun proposal(action: String, amount: Int? = null, assetId: UUID = asset, residual: Int = 10,
                         original: UUID? = null, openingGross: Int? = null, openingContra: Int? = null,
                         openingCreditLine: Int = 2, fromOpening: Boolean = openingGross!=null,
                         saleJournal: UUID? = null, gainAccount: UUID = disposalGain): Pair<UUID,UUID> {
                val id = UUID.randomUUID()
                val approval = UUID.randomUUID()
                val capitalization = action=="CAPITALIZE"
                db.change("""
                    INSERT INTO finance_asset_accounting_proposal(id,organization_id,operation_id,asset_id,period_id,action,effective_on,
                        source_kind,source_journal_id,source_line_number,cost_account_id,contra_account_id,depreciation_account_id,
                        retirement_account_id,residual_amount,depreciation_amount,document_reference,reason,policy_version,
                        reviewer_binding_id,reviewer_binding_version,prepared_by,prepared_at,original_depreciation_id,
                        opening_gross_amount,opening_contra_line_number,opening_accumulated_amount,sale_journal_id,sale_gain_account_id)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'Asset policy proof','Verified fixed asset treatment',1,?,1,?,?,?,?,?,?,?,?)
                """,id,org,UUID.randomUUID(),assetId,period,action,date,
                    (if(fromOpening) "OPENING" else "AP").takeIf{capitalization},(if(fromOpening) opening else source).takeIf{capitalization},
                    1.takeIf{capitalization},cost.takeIf{capitalization},contra.takeIf{capitalization},expense.takeIf{capitalization},
                    disposalLoss.takeIf{capitalization},residual.takeIf{capitalization},amount,binding,preparer,now,original,
                    openingGross,openingCreditLine.takeIf { openingContra!=null },openingContra,saleJournal,
                    gainAccount.takeIf { saleJournal!=null })
                db.change("""
                    INSERT INTO approval_request VALUES(?,?,'FINANCE_ASSET_ACCOUNTING','FINANCE_ASSET_ACCOUNTING_REVIEW',
                        ?,1,1,?,'APPROVED',?)
                """,approval,org,id,preparer,now.plusMinutes(1))
                db.change("INSERT INTO approval_decision VALUES(?,'APPROVE',1,?,?)",approval,reviewer,now.plusMinutes(1))
                return id to approval
            }

            fun post(approved: Pair<UUID,UUID>, journal: UUID = UUID.randomUUID(), actor: UUID = poster) =
                db.change("""
                    INSERT INTO finance_asset_accounting_posted(id,organization_id,operation_id,proposal_id,approval_request_id,
                        posted_by,posted_at,correlation_id) VALUES(?,?,?,?,?,?,?,'contract')
                """,journal,org,UUID.randomUUID(),approved.first,approved.second,actor,now.plusMinutes(2))

            val recognition = UUID.randomUUID()
            reject { post(proposal("CAPITALIZE",residual=110)) }
            val capitalize = proposal("CAPITALIZE")
            reject { post(capitalize,actor=preparer) }
            reject { post(capitalize,actor=reviewer) }
            assertEquals(1,post(capitalize,recognition))
            assertEquals(emptyList<Triple<UUID,String,Int>>(),db.lines(recognition))
            reject { post(proposal("CAPITALIZE",assetId=secondAsset)) }
            reject { post(proposal("DEPRECIATE",91)) }
            val depreciation = UUID.randomUUID()
            val depreciate = proposal("DEPRECIATE",35)
            db.change("INSERT INTO finance_gl_period_close VALUES(?,?)",org,period)
            reject { post(depreciate) }
            db.change("DELETE FROM finance_gl_period_close")
            assertEquals(1,post(depreciate,depreciation))
            assertEquals(listOf(Triple(expense,"DEBIT",35),Triple(contra,"CREDIT",35)),db.lines(depreciation))
            reject { post(proposal("DEPRECIATE",5)) }

            val reversal = UUID.randomUUID()
            val correction = proposal("DEPR_REVERSAL",original=depreciation)
            reject { post(proposal("DEPR_REVERSAL",original=recognition)) }
            reject { post(proposal("DEPR_REVERSAL",assetId=secondAsset,original=depreciation)) }
            reject { post(correction,actor=reviewer) }
            db.change("INSERT INTO finance_gl_period_close VALUES(?,?)",org,period)
            reject { post(correction) }
            db.change("DELETE FROM finance_gl_period_close")
            assertEquals(1,post(correction,reversal))
            assertEquals(listOf(Triple(contra,"DEBIT",35),Triple(expense,"CREDIT",35)),db.lines(reversal))
            reject { post(proposal("DEPR_REVERSAL",original=depreciation)) }
            val replacement = UUID.randomUUID()
            assertEquals(1,post(proposal("DEPRECIATE",25),replacement))

            val retirement = UUID.randomUUID()
            val outcome = UUID.randomUUID()
            val request = UUID.randomUUID()
            val retire = proposal("DERECOGNIZE")
            reject { post(retire) }
            db.change("UPDATE asset SET lifecycle_state='RETIRED' WHERE id=?",asset)
            db.change("INSERT INTO asset_retirement_request VALUES(?,?,'SALE')",request,org)
            db.change("INSERT INTO asset_retirement_outcome VALUES(?,?,?,?,'RETIRED',NULL,?)",outcome,asset,org,request,now.plusMinutes(1))
            reject { post(retire) }
            db.change("UPDATE asset_retirement_request SET proposed_disposition='SCRAP' WHERE id=?",request)
            assertEquals(1,post(retire,retirement))
            assertEquals(listOf(Triple(contra,"DEBIT",25),Triple(disposalLoss,"DEBIT",75),Triple(cost,"CREDIT",100)),db.lines(retirement))
            reject { post(proposal("DERECOGNIZE")) }
            reject { post(proposal("DEPR_REVERSAL",original=replacement)) }

            reject { post(proposal("CAPITALIZE",assetId=secondAsset,fromOpening=true)) }
            reject { post(proposal("CAPITALIZE",assetId=secondAsset,openingGross=60,openingContra=20,openingCreditLine=1)) }
            val cutover = proposal("CAPITALIZE",assetId=secondAsset,openingGross=60,openingContra=25)
            reject { post(cutover,actor=preparer) }
            val openingBinding = UUID.randomUUID()
            assertEquals(1,post(cutover,openingBinding))
            assertEquals(emptyList<Triple<UUID,String,Int>>(),db.lines(openingBinding))
            assertEquals(listOf(60,25),db.assetBasis(secondAsset))
            reject { post(proposal("CAPITALIZE",assetId=thirdAsset,openingGross=41,openingContra=15)) }
            reject { post(proposal("CAPITALIZE",assetId=thirdAsset,openingGross=40,openingContra=16)) }
            assertEquals(1,post(proposal("CAPITALIZE",assetId=thirdAsset,openingGross=40,openingContra=15)))
            assertEquals(listOf(40,15),db.assetBasis(thirdAsset))
            assertEquals(listOf("DEBIT:100","CREDIT:40"),db.openingAllocations(opening))
            reject { post(proposal("CAPITALIZE",assetId=fourthAsset,openingGross=1,residual=0)) }
            reject { post(proposal("DEPRECIATE",26,assetId=secondAsset)) }
            val afterOpening = UUID.randomUUID()
            assertEquals(1,post(proposal("DEPRECIATE",15,assetId=secondAsset),afterOpening))
            assertEquals(listOf(Triple(expense,"DEBIT",15),Triple(contra,"CREDIT",15)),db.lines(afterOpening))
            assertEquals(listOf(60,40),db.assetBasis(secondAsset))

            fun registerSale(assetId: UUID, net: Int, taxAmount: Int, secondNet: Int = 0): UUID {
                val invoice = UUID.randomUUID()
                val journal = UUID.randomUUID()
                val saleRequest = UUID.randomUUID()
                db.change("INSERT INTO finance_ar_issued_invoice VALUES(?,?,'ASSET-TEST')",invoice,org)
                db.change("INSERT INTO finance_ar_posted_journal VALUES(?,?,?,?,?,?)",
                    journal,org,invoice,"EGP",now.minusMinutes(5),net+taxAmount)
                db.change("""
                    INSERT INTO finance_ar_posted_journal_line VALUES(?,?,1,?,'DEBIT',?),(?,?,2,?,'CREDIT',?),(?,?,3,?,'CREDIT',?)
                """,org,journal,receivable,net+taxAmount,org,journal,revenue,net-secondNet,org,journal,tax,taxAmount)
                if (secondNet>0) db.change("INSERT INTO finance_ar_posted_journal_line VALUES(?,?,4,?,'CREDIT',?)",
                    org,journal,secondRevenue,secondNet)
                db.change("UPDATE asset SET lifecycle_state='RETIRED' WHERE id=?",assetId)
                db.change("INSERT INTO asset_retirement_request VALUES(?,?,'SALE')",saleRequest,org)
                db.change("INSERT INTO asset_retirement_outcome VALUES(?,?,?,?,'RETIRED',?,?)",
                    UUID.randomUUID(),assetId,org,saleRequest,journal,now.plusMinutes(1))
                return journal
            }
            val gainInvoice = registerSale(secondAsset,30,6,secondNet=18)
            val lossInvoice = registerSale(thirdAsset,20,4)
            reject { post(proposal("SALE_RETIREMENT",assetId=secondAsset,saleJournal=lossInvoice)) }
            reject { post(proposal("SALE_RETIREMENT",assetId=secondAsset,saleJournal=gainInvoice,gainAccount=expense)) }
            val gainProposal = proposal("SALE_RETIREMENT",assetId=secondAsset,saleJournal=gainInvoice)
            reject { post(gainProposal,actor=reviewer) }
            db.change("INSERT INTO finance_gl_period_close VALUES(?,?)",org,period)
            reject { post(gainProposal) }
            db.change("DELETE FROM finance_gl_period_close")
            val saleGain = UUID.randomUUID()
            assertEquals(1,post(gainProposal,saleGain))
            assertEquals(listOf(Triple(contra,"DEBIT",40),Triple(revenue,"DEBIT",12),Triple(secondRevenue,"DEBIT",18),Triple(cost,"CREDIT",60),
                Triple(disposalGain,"CREDIT",10)),db.lines(saleGain))
            reject { post(proposal("SALE_RETIREMENT",assetId=secondAsset,saleJournal=gainInvoice)) }
            val saleLoss = UUID.randomUUID()
            assertEquals(1,post(proposal("SALE_RETIREMENT",assetId=thirdAsset,saleJournal=lossInvoice),saleLoss))
            assertEquals(listOf(Triple(contra,"DEBIT",15),Triple(revenue,"DEBIT",20),Triple(cost,"CREDIT",40),
                Triple(disposalLoss,"DEBIT",5)),db.lines(saleLoss))
            assertEquals(listOf(30,36),db.saleAmounts(gainInvoice))
            assertEquals(listOf(20,24),db.saleAmounts(lossInvoice))
        }
    }

    private fun Connection.installAssetFixture() {
        createStatement().use { st ->
            st.execute("""
                CREATE TEMP TABLE asset(id uuid,organization_id uuid,lifecycle_state text);
                CREATE TEMP TABLE finance_ap_posted_journal(id uuid,organization_id uuid);
                CREATE TEMP TABLE finance_gl_opening_journal(id uuid,organization_id uuid,currency text);
                CREATE TEMP TABLE finance_gl_opening_journal_line(organization_id uuid,journal_id uuid,
                    line_number int,gl_account_id uuid,side text,amount numeric);
                CREATE TEMP TABLE finance_ar_issued_invoice(id uuid,organization_id uuid,invoice_number text);
                CREATE TEMP TABLE finance_ar_posted_journal(id uuid,organization_id uuid,issued_invoice_id uuid,currency text,
                    posted_at timestamptz,gross_amount numeric);
                CREATE TEMP TABLE finance_ar_posted_journal_line(organization_id uuid,journal_id uuid,line_number int,gl_account_id uuid,
                    side text,amount numeric);
                CREATE TEMP TABLE finance_asset_cost_source (LIKE public.finance_asset_cost_source);
                CREATE TEMP TABLE finance_gl_period (LIKE public.finance_gl_period);
                CREATE TEMP TABLE finance_gl_period_close(organization_id uuid,period_id uuid);
                CREATE TEMP TABLE finance_gl_account(id uuid,organization_id uuid,account_kind text,state text,currency text);
                CREATE TEMP TABLE asset_retirement_request(id uuid,organization_id uuid,proposed_disposition text);
                CREATE TEMP TABLE asset_retirement_outcome(id uuid,asset_id uuid,organization_id uuid,request_id uuid,
                    result text,finance_sale_journal_id uuid,recorded_at timestamptz);
                CREATE TEMP TABLE approval_authority_binding(id uuid,organization_id uuid,principal_user_id uuid,version bigint,
                    principal_type text,authority_key text,active boolean,effective_from timestamptz,effective_to timestamptz);
                CREATE TEMP TABLE approval_policy_version(organization_id uuid,policy_key text,version_number int,lifecycle_state text,
                    approval_required boolean,step_mode text,authority_key text,effective_from timestamptz,effective_to timestamptz);
                CREATE TEMP TABLE approval_request(id uuid,organization_id uuid,subject_type text,policy_key text,
                    subject_id uuid,subject_version bigint,policy_version int,requester_user_id uuid,state text,completed_at timestamptz);
                CREATE TEMP TABLE approval_decision(approval_request_id uuid,decision text,subject_version bigint,actor_user_id uuid,decided_at timestamptz);
                CREATE TEMP TABLE finance_asset_accounting_proposal (LIKE public.finance_asset_accounting_proposal INCLUDING ALL);
                CREATE TEMP TABLE finance_asset_accounting_posted (LIKE public.finance_asset_accounting_posted INCLUDING ALL);
                CREATE TRIGGER asset_test_post BEFORE INSERT ON finance_asset_accounting_posted
                    FOR EACH ROW EXECUTE FUNCTION public.guard_finance_asset_accounting_posting();
            """)
            for (view in listOf("finance_asset_opening_contra_source","finance_asset_sale_proceeds","finance_asset_accounting_history",
                "finance_asset_opening_allocation","finance_asset_accounting_basis","finance_asset_accounting_ready","finance_asset_accounting_line")) {
                val definition = st.executeQuery("SELECT pg_get_viewdef('public.$view'::regclass)").use {
                    it.next()
                    it.getString(1)
                }.replace("public.","pg_temp.")
                st.execute("CREATE TEMP VIEW $view AS $definition")
            }
        }
    }

    private fun Connection.assetBasis(asset: UUID) =
        prepareStatement("SELECT gross_amount,accumulated FROM finance_asset_accounting_basis WHERE asset_id=?").use { q ->
            q.setObject(1,asset)
            q.executeQuery().use { r -> check(r.next()); listOf(r.getInt(1),r.getInt(2)) }
        }

    private fun Connection.openingAllocations(journal: UUID) =
        prepareStatement("SELECT side,amount FROM finance_asset_opening_allocation WHERE journal_id=? ORDER BY line_number").use { q ->
            q.setObject(1,journal)
            q.executeQuery().use { r -> buildList { while (r.next()) add("${r.getString(1)}:${r.getInt(2)}") } }
        }

    private fun Connection.saleAmounts(journal: UUID) =
        prepareStatement("SELECT net_proceeds,gross_amount FROM finance_asset_sale_proceeds WHERE id=?").use { q ->
            q.setObject(1,journal)
            q.executeQuery().use { r -> check(r.next()); listOf(r.getInt(1),r.getInt(2)) }
        }

    private fun Connection.change(sql: String,vararg args: Any?): Int = prepareStatement(sql).use { statement ->
        args.forEachIndexed { index,value -> statement.setObject(index+1,value) }
        statement.executeUpdate()
    }

    private fun Connection.lines(journal: UUID) = prepareStatement("""
        SELECT gl_account_id,side,amount FROM finance_asset_accounting_line WHERE journal_id=? ORDER BY line_number
    """).use { statement ->
        statement.setObject(1,journal)
        statement.executeQuery().use { rows ->
            buildList {
                while (rows.next()) add(Triple(rows.getObject(1,UUID::class.java),rows.getString(2),rows.getBigDecimal(3).intValueExact()))
            }
        }
    }

    private fun reject(action: () -> Unit) {
        assertEquals("23514",assertThrows(SQLException::class.java) { action() }.sqlState)
    }
}
