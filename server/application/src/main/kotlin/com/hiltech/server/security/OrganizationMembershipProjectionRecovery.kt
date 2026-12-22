package com.hiltech.server.security

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

internal fun reconcileOrganizationMemberships(args: List<String>) {
    require(args.size == 1) { "Usage: reconcile-organization-memberships <organization-id>" }
    val organizationId = UUID.fromString(args.single())
    fun required(name: String) = requireNotNull(System.getenv(name)?.takeIf { it.isNotBlank() }) {
        "$name must be configured in the deployment environment."
    }
    require(System.getenv("HILTECH_FGA_ENABLED").equals("true", ignoreCase = true)) {
        "OpenFGA must be enabled for this deployment."
    }
    val properties = HiltechOpenFgaProperties(
        enabled = true,
        apiUrl = required("HILTECH_FGA_API_URL"),
        storeId = required("HILTECH_FGA_STORE_ID"),
        authorizationModelId = required("HILTECH_FGA_MODEL_ID"),
        authnMethod = System.getenv("HILTECH_FGA_AUTHN_METHOD") ?: "none",
        presharedKey = System.getenv("HILTECH_FGA_PRESHARED_KEY") ?: "",
    )
    properties.validateEnabledConfiguration()
    val dataSource = DriverManagerDataSource(
        required("HILTECH_DB_URL"), required("HILTECH_DB_USER"), required("HILTECH_DB_PASSWORD"),
    )
    val jdbc = JdbcTemplate(dataSource)
    val bridge = JdbcRoleTeamAuthorizationProjectionBridge(jdbc, JdbcAuthorizationProjectionIntentWriter(jdbc, properties))
    val transaction = TransactionTemplate(DataSourceTransactionManager(dataSource))
    val count = requireNotNull(transaction.execute {
        val now = Instant.now()
        val timestamp = now.atOffset(ZoneOffset.UTC)
        val memberships = jdbc.query(
            """
            SELECT m.id
            FROM organization_membership m
            JOIN organization o ON o.id = m.organization_id
            JOIN user_identity u ON u.id = m.user_identity_id
            WHERE m.organization_id = ?
              AND m.state = 'ACTIVE' AND o.status = 'ACTIVE' AND u.status = 'ACTIVE'
              AND m.valid_from <= ? AND (m.valid_until IS NULL OR m.valid_until >= ?)
              AND NOT EXISTS (
                SELECT 1 FROM authorization_relation_projection p
                WHERE p.subject_type = 'user' AND p.subject_id = m.user_identity_id::text
                  AND p.relation = 'member' AND p.object_type = 'organization' AND p.object_id = o.id::text
              )
            ORDER BY m.id
            FOR UPDATE OF m
            """.trimIndent(),
            { rs, _ -> rs.getObject(1, UUID::class.java) }, organizationId, timestamp, timestamp,
        )
        memberships.forEach { bridge.syncOrganizationMembership(it, now) }
        memberships.size
    })
    println("Queued $count missing organization membership projections.")
}
