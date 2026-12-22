package com.hiltech.server.warehouse

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

class SupplierReplacementPostgresContractTest {
    @Test fun replacementWithoutSourceCannotCreateReceivingOrStockMovement() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST")=="1")
        val url=System.getenv("HILTECH_DB_URL")?:"jdbc:postgresql://localhost:5432/hiltech"
        val user=System.getenv("HILTECH_DB_USER")?:"hiltech"
        val pass=System.getenv("HILTECH_DB_PASSWORD")?:"hiltech"
        val migrations=System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT")?:".","database","migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url,user,pass).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url,user,pass).use { c ->
            c.autoCommit=false
            try {
                val id=UUID.randomUUID()
                val save=c.setSavepoint()
                assertThrows(SQLException::class.java) {
                    c.prepareStatement("""INSERT INTO procurement_supplier_replacement_receipt(id,operation_id,organization_id,response_id,
                        supplier_organization_id,receiving_record_id,quantity,condition_received,delivery_document_reference,
                        delivery_line_reference,recorded_by,recorded_at,correlation_id)
                        VALUES(?,?,?,?,?,?,1,'GOOD','SYNTHETIC','1',?,now(),'synthetic-replacement-rejected')""").use { ps ->
                        ps.setObject(1,id)
                        for(i in 2..5) ps.setObject(i,UUID.randomUUID())
                        ps.setObject(6,id)
                        ps.setObject(7,UUID.randomUUID())
                        ps.executeUpdate()
                    }
                }
                c.rollback(save)
                listOf("receiving_record","receiving_line","stock_movement").forEach { table ->
                    c.prepareStatement("SELECT count(*) FROM $table WHERE id=?").use { ps ->
                        ps.setObject(1,id)
                        ps.executeQuery().use { rs -> rs.next();assertEquals(0L,rs.getLong(1)) }
                    }
                }
            } finally { c.rollback() }
        }
    }
}
