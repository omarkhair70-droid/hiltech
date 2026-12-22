package com.hiltech.server.warehouse

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

class SupplierReturnDispatchPostgresContractTest {
    @Test fun dispatchCannotBeInsertedWithoutExactClaimAndIndependentReview() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url=System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val pass=System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,pass).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url,user,pass).use { c ->
            c.autoCommit=false
            try {
                c.createStatement().use { st ->
                    st.executeQuery("SELECT pg_get_functiondef('guard_supplier_return_dispatch()'::regprocedure)").use { rs ->
                        assertTrue(rs.next())
                        val definition=rs.getString(1)
                        assertTrue(definition.contains("approval_decision"))
                        assertTrue(definition.contains("reviewer_binding_version"))
                    }
                    st.executeQuery("SELECT pg_get_functiondef('project_supplier_return_movement()'::regprocedure)").use { rs ->
                        assertTrue(rs.next())
                        val definition=rs.getString(1)
                        assertTrue(definition.contains("current_reserved_stock"))
                        assertTrue(definition.contains("damaged_qty"))
                        assertTrue(definition.contains("quarantine_qty"))
                    }
                }
                val save=c.setSavepoint()
                assertThrows(SQLException::class.java) {
                    c.prepareStatement("""INSERT INTO procurement_supplier_return_dispatch(id,organization_id,claim_id,
                        operation_id,signed_handoff_reference,recorded_by,recorded_at,correlation_id)
                        VALUES(?,?,?,?,'SYNTHETIC-HANDOFF',?,now(),'synthetic-rejected')""").use { ps ->
                        for(i in 1..5) ps.setObject(i, UUID.randomUUID())
                        ps.executeUpdate()
                    }
                }
                c.rollback(save)
                c.createStatement().use { st ->
                    st.executeQuery("SELECT count(*) FROM stock_movement WHERE movement_type='SUPPLIER_RETURN' AND correlation_id='synthetic-rejected'").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(0L,rs.getLong(1))
                    }
                }
            } finally { c.rollback() }
        }
    }
}
