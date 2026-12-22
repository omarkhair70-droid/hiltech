package com.hiltech.server.warehouse

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.nio.file.Path
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.util.UUID

class AssetRetirementPostgresContractTest {
    @Test
    fun approvedDisposalLeavesAnImmutableOriginalAndReleasesActualCustody() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val migrations = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url, user, password).locations("filesystem:$migrations").load().migrate()
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.autoCommit = false
            try {
                val db = JdbcTemplate(SingleConnectionDataSource(connection, true))
                val org = UUID.randomUUID()
                val preparer = UUID.randomUUID()
                val reviewer = UUID.randomUUID()
                val warehouse = UUID.randomUUID()
                val storage = UUID.randomUUID()
                val config = UUID.randomUUID()
                val asset = UUID.randomUUID()
                val original = UUID.randomUUID()
                val at = OffsetDateTime.parse("2026-11-28T09:00:00Z")
                val suffix = org.toString().take(8)
                db.update("""
                    INSERT INTO organization(id,organization_code,legal_name,display_name,organization_type,status,created_at)
                    VALUES(?,?,'Synthetic company','Synthetic company','HILTECH','ACTIVE',?)
                """, org, "RETIRE-$suffix", at)
                listOf(preparer, reviewer).forEach { actor ->
                    db.update("""
                        INSERT INTO user_identity(id,auth_provider,auth_subject,status,created_at)
                        VALUES(?,'asset-contract',?,'ACTIVE',?)
                    """, actor, actor.toString(), at)
                }
                db.update("INSERT INTO warehouse(id,organization_id,code,name) VALUES(?,?,'RETIRE','Synthetic warehouse')", warehouse, org)
                db.update("""
                    INSERT INTO storage_location(id,organization_id,warehouse_id,code,name,kind,lifecycle_state)
                    VALUES(?,?,?,'RETIRE-A','Synthetic storage','WAREHOUSE','ACTIVE')
                """, storage, org, warehouse)
                db.update("""
                    INSERT INTO config_revision(id,scope_type,scope_organization_id,family,code,name,lifecycle_state,
                        revision_number,created_at,created_by,activated_at,activated_by)
                    VALUES(?,'ORGANIZATION',?,'asset-types','RETIRE-TEST','Synthetic equipment','ACTIVE',1,?,?,?,?)
                """, config, org, at, preparer, at, preparer)
                db.update("INSERT INTO asset_type_definition(config_revision_id) VALUES(?)", config)
                db.update("""
                    INSERT INTO asset(id,organization_id,asset_code,asset_type_definition_id,asset_type_revision,ownership_type_code,
                        lifecycle_state,condition_state,created_at,created_by,warehouse_id)
                    VALUES(?,?,'RETIRE-ITEM',?,1,'OWNED','ACTIVE','DAMAGED',?,?,?)
                """, asset, org, config, at, preparer, warehouse)
                db.update("""
                    INSERT INTO asset_movement(id,asset_id,organization_id,movement_type,to_storage_location_id,
                        occurred_at,recorded_at,recorded_by,source_operation_id,condition_at_transfer,correlation_id)
                    VALUES(?,?,?,'REGISTER_INITIAL_LOCATION',?,?,?,?,?,'DAMAGED','synthetic-retirement')
                """, original, asset, org, storage, at, at, preparer, UUID.randomUUID())
                val binding = UUID.randomUUID()
                val policy = "ASSET_RETIREMENT_REVIEW"
                val authority = "ASSET_RETIREMENT_REVIEWER"
                db.update("""
                    INSERT INTO approval_authority_binding(id,organization_id,authority_key,principal_type,
                        principal_user_id,effective_from,active,created_by_user_id,created_at)
                    VALUES(?,?,?,'USER',?,?,true,?,?)
                """, binding, org, authority, reviewer, at, preparer, at)
                db.update("""
                    INSERT INTO approval_policy_version(id,organization_id,policy_key,version_number,lifecycle_state,
                        approval_required,step_mode,authority_key,reason_required,effective_from,created_by_user_id,created_at)
                    VALUES(?,?,?,1,'ACTIVE',true,'SINGLE',?,false,?,?,?)
                """, UUID.randomUUID(), org, policy, authority, at, preparer, at)
                fun prepare(version: Long): UUID = UUID.randomUUID().also { req ->
                    db.update("""
                        INSERT INTO asset_retirement_request(id,organization_id,asset_id,asset_version,storage_location_id,custody_movement_id,
                            observed_condition,proposed_disposition,assessment,created_by,created_at,review_version,policy_version,
                            reviewer_binding_id,reviewer_binding_version)
                        VALUES(?,?,?,?,?,?,'UNFIT','SCRAP','Recorded physical assessment',?,?,7,1,?,1)
                    """, req, org, asset, version, storage, original, preparer, at.plusHours(1), binding)
                }
                fun outcome(req: UUID, state: String): UUID = UUID.randomUUID().also { id ->
                    db.update("""
                        INSERT INTO asset_retirement_outcome(id,request_id,organization_id,asset_id,result,reference,notes,recorded_by,recorded_at,correlation_id)
                        VALUES(?,?,?,?,?,'SIGNED-SYNTHETIC','Disposition details',?,?,'synthetic-retirement')
                    """, id, req, org, asset, state, preparer, at.plusHours(3))
                }
                fun state() = db.queryForObject("SELECT lifecycle_state FROM asset WHERE id=?", String::class.java, asset)
                val first = prepare(2)
                assertEquals("RETIREMENT_REQUESTED", state())
                val savepoint = connection.setSavepoint()
                assertThrows(DataIntegrityViolationException::class.java) { outcome(first, "RETIRED") }
                connection.rollback(savepoint)
                outcome(first, "CANCELLED")
                assertEquals("ACTIVE", state())
                val req = prepare(4)
                val approval = UUID.randomUUID()
                val step = UUID.randomUUID()
                val assignment = UUID.randomUUID()
                val decided = at.plusHours(2)
                db.update("""
                    INSERT INTO approval_request(id,organization_id,subject_type,subject_id,subject_version,policy_key,
                        policy_version,requester_user_id,state,reason_code,created_at,completed_at)
                    VALUES(?,?,?, ?,7,?,1,?,'APPROVED','ASSET_RETIREMENT_REVIEW',?,?)
                """, approval, org, ASSET_RETIREMENT_SUBJECT, req, policy, preparer, at.plusHours(1), decided)
                db.update("""
                    INSERT INTO approval_step(id,approval_request_id,sequence_number,mode,authority_key,state)
                    VALUES(?,?,1,'SINGLE',?,'COMPLETED')
                """, step, approval, authority)
                db.update("""
                    INSERT INTO approval_assignment(id,approval_request_id,approval_step_id,principal_type,principal_user_id,state,assigned_at,acted_at)
                    VALUES(?,?,?,'USER',?,'ACTED',?,?)
                """, assignment, approval, step, reviewer, at.plusHours(1), decided)
                db.update("""
                    INSERT INTO approval_decision(id,approval_request_id,approval_assignment_id,actor_user_id,decision,decided_at,subject_version,operation_id)
                    VALUES(?,?,?,?,'APPROVE',?,7,?)
                """, UUID.randomUUID(), approval, assignment, reviewer, decided, UUID.randomUUID())
                val movement = outcome(req, "RETIRED")
                assertEquals("RETIRED", state())
                assertNull(db.queryForObject("SELECT current_storage_location_id FROM asset_custody_projection WHERE asset_id=?", UUID::class.java, asset))
                assertEquals(movement, db.queryForObject("SELECT source_movement_id FROM asset_custody_projection WHERE asset_id=?", UUID::class.java, asset))
                assertEquals(original, db.queryForObject("SELECT prior_custody_movement_id FROM asset_movement WHERE id=?", UUID::class.java, movement))
                assertEquals(2, db.queryForObject("SELECT count(*) FROM asset_movement WHERE asset_id=?", Int::class.java, asset))
            } finally {
                connection.rollback()
            }
        }
    }
}
