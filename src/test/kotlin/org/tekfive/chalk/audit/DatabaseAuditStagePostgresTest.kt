package org.tekfive.chalk.audit

import com.zaxxer.hikari.HikariConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.db.DatabaseHandle
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class DatabaseAuditStagePostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "audit_stage_test_" + UUID.randomUUID().toString().replace("-", "")
    private lateinit var handle: DatabaseHandle
    private lateinit var stage: DatabaseAuditStage

    @BeforeEach
    fun install() {
        adminSql("CREATE SCHEMA $schema")
        val config = HikariConfig()
        config.jdbcUrl = url
        config.username = user
        config.password = password
        config.schema = schema
        handle = DatabaseHandle.open(config)
        stage = DatabaseAuditStage(handle, AuditFixtures.newAead())
        stage.install()
    }

    @AfterEach
    fun cleanup() {
        if (::handle.isInitialized) {
            handle.close()
        }
        adminSql("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    private fun adminSql(sql: String) {
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun drainAll(): List<AuditEntry> {
        val delivered = mutableListOf<AuditEntry>()
        stage.drain { delivered.add(it) }
        return delivered
    }

    @Test
    fun `confirmed entries are delivered once, in creation order, with every field intact`() {
        val first = AuditFixtures.changed("change", "level-1", JsonObject(mapOf("name" to "Restricted", "rank" to 2)))
        val second = AuditFixtures.changed("change", "level-2")
        stage.hold(second, StagedState.CONFIRMED)
        stage.hold(first, StagedState.CONFIRMED)

        assertEquals(listOf(first, second), drainAll())
        assertEquals(emptyList<AuditEntry>(), drainAll())
    }

    @Test
    fun `a pending entry is delivered only after it is confirmed, and never after it is discarded`() {
        val kept = AuditFixtures.changed("change", "level-1")
        val dropped = AuditFixtures.changed("change", "level-2")
        stage.hold(kept, StagedState.PENDING)
        stage.hold(dropped, StagedState.PENDING)

        assertEquals(emptyList<AuditEntry>(), drainAll())
        assertEquals(listOf(kept, dropped), stage.findPending(Instant.now().plusSeconds(60)))
        assertEquals(emptyList<AuditEntry>(), stage.findPending(Instant.now().minusSeconds(60)))

        stage.confirm(kept.entryId)
        stage.discard(dropped.entryId)
        stage.confirm(dropped.entryId)

        assertEquals(listOf(kept), drainAll())
        assertEquals(0, stage.backlog().pending)
    }

    @Test
    fun `an entry stays held when delivery fails`() {
        val entry = AuditFixtures.changed("change", "level-1")
        stage.hold(entry, StagedState.CONFIRMED)

        assertThrows(IllegalStateException::class.java) { stage.drain { error("chain unreachable") } }

        assertEquals(1, stage.backlog().confirmed)
        assertEquals(listOf(entry), drainAll())
    }

    @Test
    fun `a rejected entry is set aside without holding up later entries and can be requeued`() {
        val unknown = AuditFixtures.changed("unknown", "level-1")
        val known = AuditFixtures.changed("change", "level-2")
        stage.hold(unknown, StagedState.CONFIRMED)
        stage.hold(known, StagedState.CONFIRMED)

        val delivered = mutableListOf<AuditEntry>()
        stage.drain { entry ->
            if (entry.chain == "unknown") {
                throw AuditEntryRejectedException("synthetic rejection")
            }
            delivered.add(entry)
        }

        assertEquals(listOf(known), delivered)
        assertEquals(1, stage.backlog().rejected)
        assertEquals(1, stage.requeueRejected())
        assertEquals(listOf(unknown), drainAll())
    }

    @Test
    fun `an entry held inside a transaction that rolls back is still held`() {
        val entry = AuditFixtures.changed("change", "level-1")

        assertThrows(IllegalStateException::class.java) {
            handle.transaction {
                stage.hold(entry, StagedState.PENDING)
                throw IllegalStateException("synthetic failure")
            }
        }

        assertEquals(listOf(entry), stage.findPending(Instant.now().plusSeconds(60)))
    }

    @Test
    fun `stored content is not readable and cannot be swapped between entries`() {
        val first = AuditFixtures.changed("change", "level-1", JsonObject(mapOf("name" to "synthetic-secret-name")))
        val second = AuditFixtures.changed("change", "level-2")
        stage.hold(first, StagedState.CONFIRMED)
        stage.hold(second, StagedState.CONFIRMED)

        var stored = ""
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { statement ->
                val rows = statement.executeQuery("SELECT content FROM $schema.audit_stage_entries")
                while (rows.next()) {
                    stored += String(rows.getBytes(1), Charsets.ISO_8859_1)
                }
            }
        }
        assertFalse(stored.contains("synthetic-secret-name"))

        adminSql(
            "UPDATE $schema.audit_stage_entries SET content = " +
                "(SELECT content FROM $schema.audit_stage_entries WHERE entry_id = '${second.entryId}') " +
                "WHERE entry_id = '${first.entryId}'",
        )
        assertEquals(listOf(second), drainAll())
        assertEquals(1, stage.backlog().rejected)
    }
}
