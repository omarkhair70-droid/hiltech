package com.hiltech.server.inbox

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ContractSlaInboxPostgresTest {
    @Test
    fun deadlineRowsHaveDatabaseLimitsAndConcurrentHumanAndAutomaticEscalationsCannotDuplicate() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val path = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url, user, password).locations("filesystem:$path").load().migrate()
        val schema = "sla_deadline_" + UUID.randomUUID().toString().replace("-", "")
        val org = UUID.randomUUID()
        val project = UUID.randomUUID()
        val ticket = UUID.randomUUID()
        val policy = UUID.randomUUID()
        val actor = UUID.randomUUID()
        val executor = Executors.newSingleThreadExecutor()
        fun insert(kind: String, number: Int, recordedBy: UUID?, deadline: String?) = """
            INSERT INTO service_contract_sla_event(id,organization_id,project_id,ticket_id,policy_id,event_number,event_type,
                reason,recorded_by,recorded_at,occurred_at,automatic_deadline)
            VALUES(gen_random_uuid(),'$org','$project','$ticket','$policy',$number,'$kind','synthetic proof',
                ${recordedBy?.let { "'$it'" } ?: "NULL"},'2026-11-12T10:00:00Z','2026-11-12T10:00:00Z',
                ${deadline?.let { "'$it'" } ?: "NULL"})
        """
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { st ->
                try {
                    st.execute("""
                        CREATE SCHEMA $schema;
                        SET search_path TO $schema,public;
                        CREATE TABLE service_contract_sla_event(LIKE public.service_contract_sla_event INCLUDING ALL);
                        CREATE TABLE service_support_ticket(id uuid PRIMARY KEY,organization_id uuid,project_id uuid,created_at timestamptz);
                        CREATE TABLE service_contract_sla_policy(id uuid,organization_id uuid,project_id uuid,response_minutes int,resolution_minutes int);
                        INSERT INTO service_support_ticket VALUES('$ticket','$org','$project','2026-11-12T08:00:00Z');
                        INSERT INTO service_contract_sla_policy VALUES('$policy','$org','$project',30,60);
                        CREATE TRIGGER deadline_guard BEFORE INSERT ON service_contract_sla_event FOR EACH ROW
                            WHEN (NEW.event_type IN ('RESPONSE_ESCALATED','RESOLUTION_ESCALATED'))
                            EXECUTE FUNCTION public.guard_service_sla_deadline_escalation();
                    """)
                    for (sql in listOf(
                        insert("RESPONSE_ESCALATED", 1, null, "2026-11-12T08:20:00Z"),
                        insert("RESPONSE_ESCALATED", 1, null, "2026-11-12T10:00:00Z"),
                        insert("RESPONSE_ESCALATED", 1, null, null),
                        insert("RESPONSE_ESCALATED", 1, actor, "2026-11-12T08:30:00Z"),
                        insert("ESCALATION_ACKNOWLEDGED", 1, null, "2026-11-12T08:30:00Z"),
                    )) assertEquals("23514", assertThrows(SQLException::class.java) { st.execute(sql) }.sqlState)

                    connection.autoCommit = false
                    st.execute(insert("RESPONSE_ESCALATED", 1, null, "2026-11-12T08:30:00Z"))
                    val started = CountDownLatch(1)
                    val competing = executor.submit<String> {
                        DriverManager.getConnection(url, user, password).use { second ->
                            second.createStatement().use { writer ->
                                writer.execute("SET search_path TO $schema,public")
                                started.countDown()
                                assertThrows(SQLException::class.java) { writer.execute(insert("RESPONSE_ESCALATED", 2, actor, null)) }.sqlState
                            }
                        }
                    }
                    try {
                        check(started.await(5, TimeUnit.SECONDS))
                    } finally {
                        connection.commit()
                        connection.autoCommit = true
                    }
                    assertEquals("23514", competing.get(5, TimeUnit.SECONDS))
                    st.execute(insert("RESOLUTION_ESCALATED", 2, null, "2026-11-12T09:00:00Z"))
                    st.executeQuery("SELECT count(*) FROM service_contract_sla_event WHERE recorded_by IS NULL AND automatic_deadline IS NOT NULL").use {
                        it.next()
                        assertEquals(2, it.getInt(1))
                    }
                } finally {
                    st.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
                    executor.shutdownNow()
                }
            }
        }
    }

    @Test
    fun replaysProjectOnlyTheAccountableOwnerAndOnlyThatOwnerClosesTheNotice() {
        assumeTrue(System.getenv("HILTECH_DB_CONTRACT_TEST") == "1")
        val url = System.getenv("HILTECH_DB_URL") ?: "jdbc:postgresql://localhost:5432/hiltech"
        val user = System.getenv("HILTECH_DB_USER") ?: "hiltech"
        val password = System.getenv("HILTECH_DB_PASSWORD") ?: "hiltech"
        val path = System.getenv("HILTECH_MIGRATIONS_PATH")
            ?: Path.of(System.getenv("HILTECH_REPO_ROOT") ?: ".", "database", "migrations").toAbsolutePath().toString()
        Flyway.configure().dataSource(url, user, password).locations("filesystem:$path").load().migrate()
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { st ->
                st.execute("""
                    CREATE TEMP TABLE service_contract_sla_event(id uuid,organization_id uuid,project_id uuid,ticket_id uuid,policy_id uuid,
                      event_type varchar,event_number integer,recorded_at timestamptz,recorded_by uuid,automatic_deadline timestamptz,
                      acknowledges_escalation_id uuid);
                    CREATE TEMP TABLE service_contract_sla_policy(id uuid,organization_id uuid,project_id uuid,escalation_owner uuid);
                    CREATE TEMP TABLE inbox_item(LIKE public.inbox_item INCLUDING ALL);
                    CREATE TEMP TABLE sla_inbox_fixture AS SELECT gen_random_uuid() AS org, gen_random_uuid() AS project,
                      gen_random_uuid() AS ticket,gen_random_uuid() AS policy,gen_random_uuid() AS owner,gen_random_uuid() AS manager;
                    INSERT INTO service_contract_sla_policy SELECT policy,org,project,owner FROM sla_inbox_fixture;
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'RESPONSE_ESCALATED',1,
                      '2026-11-12T08:00:00Z',NULL,'2026-11-12T07:00:00Z',NULL FROM sla_inbox_fixture;
                """)
                val source = st.executeQuery("SELECT pg_get_viewdef('public.service_sla_owner_escalation'::regclass)").use {
                    it.next()
                    it.getString(1).replace("public.service_contract_sla_event", "pg_temp.service_contract_sla_event")
                        .replace("public.service_contract_sla_policy", "pg_temp.service_contract_sla_policy")
                }
                st.execute("CREATE TEMP VIEW service_sla_owner_escalation AS $source")
                fun count(sql: String) = st.executeQuery(sql).use { rows -> rows.next(); rows.getLong(1) }
                fun project(org: String = "org") = count(
                    "SELECT public.inbox_project_sla_owner_ticket($org,ticket,'synthetic') FROM sla_inbox_fixture",
                )
                assertEquals(0L, project("gen_random_uuid()"))
                assertEquals(1L, project())
                assertEquals(0L, project())
                assertEquals(1L, count("""
                    SELECT count(*) FROM inbox_item i CROSS JOIN sla_inbox_fixture f
                    WHERE i.organization_id=f.org AND i.state='OPEN' AND i.target_user_id=f.owner AND i.source_version=1
                """))
                st.execute("""
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'ESCALATION_ACKNOWLEDGED',2,
                      '2026-11-13T08:00:00Z',manager,NULL,NULL FROM sla_inbox_fixture
                """)
                assertEquals(0L, project())
                st.execute("""
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'RESOLUTION_ESCALATED',3,
                      '2026-11-14T08:00:00Z',manager,NULL,NULL FROM sla_inbox_fixture
                """)
                assertEquals(1L, project())
                assertEquals(2L, count("SELECT count(*) FROM inbox_item WHERE state='OPEN'"))
                st.execute("""
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'ESCALATION_ACKNOWLEDGED',4,
                      '2026-11-15T08:00:00Z',owner,NULL,e.id FROM sla_inbox_fixture f
                      JOIN service_contract_sla_event e ON e.ticket_id=f.ticket AND e.event_number=1
                """)
                assertEquals(1L, project())
                assertEquals(0L, project())
                assertEquals(1L, count("SELECT count(*) FROM inbox_item WHERE state='RESOLVED' AND source_version=4 AND version=2"))
                assertEquals(1L, count("SELECT count(*) FROM inbox_item WHERE state='OPEN' AND source_version=3"))
                st.execute("""
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'ESCALATION_ACKNOWLEDGED',5,
                      '2026-11-16T08:00:00Z',owner,NULL,NULL FROM sla_inbox_fixture
                """)
                assertEquals(1L, project())
                assertEquals(0L, count("SELECT count(*) FROM inbox_item WHERE state='OPEN'"))
            }
        }
    }
}
