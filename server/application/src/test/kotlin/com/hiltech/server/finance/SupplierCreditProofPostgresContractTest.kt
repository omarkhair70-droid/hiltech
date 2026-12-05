package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID

class SupplierCreditProofPostgresContractTest {
    @Test
    fun decisionRequiresEveryPageFromTheSameReviewerAndPinnedDocument() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url=System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password=System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,password).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url,user,password).use { c ->
            c.createStatement().use { st ->
                // Use the production receipt shape and keys without seeding approval principals.
                st.execute("""CREATE TEMP TABLE finance_supplier_credit_review_page
                    (LIKE public.finance_supplier_credit_review_page INCLUDING ALL)""")
            }
            val review=UUID.randomUUID()
            val approval=UUID.randomUUID()
            val actor=UUID.randomUUID()
            val other=UUID.randomUUID()
            val evidence=UUID.randomUUID()
            val digest="a".repeat(64)
            fun seen(hash:String=digest):Boolean = c.prepareStatement(
                "SELECT public.supplier_credit_document_seen(?,?,?,CAST(? AS char(64)))"
            ).use { ps ->
                ps.setObject(1,approval); ps.setObject(2,actor); ps.setObject(3,evidence); ps.setString(4,hash)
                ps.executeQuery().use { rs -> rs.next(); rs.getBoolean(1) }
            }
            fun read(reader:UUID,page:Int) {
                c.prepareStatement("""INSERT INTO finance_supplier_credit_review_page
                    VALUES(?,?,?,?,?,?,2,now())""").use { ps ->
                    ps.setObject(1,approval); ps.setObject(2,reader); ps.setObject(3,review)
                    ps.setObject(4,evidence); ps.setString(5,digest); ps.setInt(6,page); ps.executeUpdate()
                }
            }
            assertFalse(seen())
            read(actor,0)
            read(other,1)
            assertFalse(seen())
            read(actor,1)
            assertTrue(seen())
            assertFalse(seen("b".repeat(64)))
        }
    }
}
