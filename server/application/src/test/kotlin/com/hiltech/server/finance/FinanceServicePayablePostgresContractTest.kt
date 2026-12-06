package com.hiltech.server.finance

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager

class FinanceServicePayablePostgresContractTest {
    @Test
    fun acceptedServicePostsSettlesAndReversesWithExactProjectAndControlBalances() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url, user, password).locations("filesystem:$migrations").load().migrate()
        val scenario = checkNotNull(javaClass.getResourceAsStream("/finance/purchased-service-payables.sql"))
            .bufferedReader().use { it.readText() }
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { it.execute(scenario) }
            } finally {
                connection.rollback()
            }
        }
    }
}
