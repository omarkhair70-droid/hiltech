package com.hiltech.server.inbox

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.DriverManager

class ContractSlaInboxPostgresTest {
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
                      event_type varchar,event_number integer,recorded_at timestamptz,recorded_by uuid);
                    CREATE TEMP TABLE service_contract_sla_policy(id uuid,organization_id uuid,project_id uuid,escalation_owner uuid);
                    CREATE TEMP TABLE inbox_item(LIKE public.inbox_item INCLUDING ALL);
                    CREATE TEMP TABLE sla_inbox_fixture AS SELECT gen_random_uuid() AS org, gen_random_uuid() AS project,
                      gen_random_uuid() AS ticket,gen_random_uuid() AS policy,gen_random_uuid() AS owner,gen_random_uuid() AS manager;
                    INSERT INTO service_contract_sla_policy SELECT policy,org,project,owner FROM sla_inbox_fixture;
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'RESPONSE_ESCALATED',1,
                      '2026-11-12T08:00:00Z',manager FROM sla_inbox_fixture;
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
                      '2026-11-13T08:00:00Z',manager FROM sla_inbox_fixture
                """)
                assertEquals(0L, project())
                st.execute("""
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'ESCALATION_ACKNOWLEDGED',3,
                      '2026-11-14T08:00:00Z',owner FROM sla_inbox_fixture
                """)
                assertEquals(1L, project())
                assertEquals(0L, project())
                assertEquals(1L, count("SELECT count(*) FROM inbox_item WHERE state='RESOLVED' AND source_version=3 AND version=2"))
                st.execute("""
                    INSERT INTO service_contract_sla_event SELECT gen_random_uuid(),org,project,ticket,policy,'RESOLUTION_ESCALATED',4,
                      '2026-11-15T08:00:00Z',manager FROM sla_inbox_fixture
                """)
                assertEquals(1L, project())
                assertEquals(1L, count("SELECT count(*) FROM inbox_item WHERE state='OPEN' AND source_version=4"))
            }
        }
    }
}
