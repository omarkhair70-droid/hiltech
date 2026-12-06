package com.hiltech.server.finance

import com.hiltech.server.approval.ApprovalEngineService
import com.hiltech.server.approval.ApprovalReadService
import com.hiltech.server.approval.JdbcApprovalPersistence
import com.hiltech.server.audit.AuditEventWriter
import com.hiltech.server.operationalaccess.OperationalAuthorityOrigin
import com.hiltech.server.operationalaccess.OperationalAuthorityPort
import com.hiltech.server.operationalaccess.OperationalAuthorityProof
import com.hiltech.server.operationalaccess.OperationalResponsibility
import com.hiltech.server.platform.IdempotentCommandExecutor
import com.hiltech.server.platform.ProductApiException
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.mock.env.MockEnvironment
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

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
                verifyPostedSourceAccess(JdbcTemplate(SingleConnectionDataSource(connection, true)))
            } finally {
                connection.rollback()
            }
        }
    }

    private fun verifyPostedSourceAccess(jdbc: JdbcTemplate) {
        val rows = jdbc.query("""
            SELECT j.organization_id,j.id,j.invoice_id,p.prepared_by,p.action,j.original_id
            FROM finance_service_payable_posted j JOIN finance_service_payable_proposal p
                ON p.organization_id=j.organization_id AND p.id=j.proposal_id
            WHERE p.policy_reference IN ('APPROVED-SVC-TREATMENT','APPROVED-SVC-REVERSAL')
        """.trimIndent(), { row, _ ->
            PostedFixture(row.getObject(1, UUID::class.java), row.getObject(2, UUID::class.java),
                row.getObject(3, UUID::class.java), row.getObject(4, UUID::class.java), row.getString(5),
                row.getObject(6, UUID::class.java))
        })
        assertEquals(setOf("RECOGNIZE", "REVERSE"), rows.map { it.action }.toSet())
        val seed = rows.first()
        val clock = Clock.fixed(Instant.parse("2026-12-10T12:05:00Z"), ZoneOffset.UTC)
        val approvals = JdbcApprovalPersistence(jdbc)
        val environment = MockEnvironment()
            .withProperty("hiltech.finance.ap-ar-balances.enabled", "true")
            .withProperty("hiltech.finance.ap-reporting.enabled", "true")
        val authority = object : OperationalAuthorityPort {
            override fun current(actor: UUID, organizationId: UUID, responsibility: OperationalResponsibility, at: Instant) =
                if (organizationId == seed.organization && actor == seed.reader)
                    OperationalAuthorityProof(seed.reader, organizationId, responsibility.name, 1, OperationalAuthorityOrigin.OPERATIONAL)
                else null
        }
        val desk = FinanceAccountingDeskService(jdbc, approvals, environment, clock, authority)
        val service = FinanceServicePayable(jdbc, FinanceServicePayableSubject(jdbc, approvals, clock), approvals,
            Mockito.mock(ApprovalReadService::class.java), Mockito.mock(ApprovalEngineService::class.java),
            Mockito.mock(IdempotentCommandExecutor::class.java), AuditEventWriter.NOOP, clock, environment, authority, desk)
        rows.forEach { posted ->
            val result = service.postedSource(seed.reader, seed.organization, posted.journal)
            assertEquals(posted.invoice, result.document.id)
            assertEquals(posted.action, result.action)
            assertEquals(posted.journal, result.journalId)
            assertEquals(posted.original, result.originalId)
            assertFalse(result.canPost)
        }
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ProductApiException::class.java) {
            service.postedSource(seed.reader, UUID.randomUUID(), seed.journal)
        }.status)
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ProductApiException::class.java) {
            service.postedSource(UUID.randomUUID(), seed.organization, seed.journal)
        }.status)
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ProductApiException::class.java) {
            service.postedSource(seed.reader, seed.organization, UUID.randomUUID())
        }.status)
    }

    private data class PostedFixture(
        val organization: UUID, val journal: UUID, val invoice: UUID, val reader: UUID,
        val action: String, val original: UUID?,
    )
}
