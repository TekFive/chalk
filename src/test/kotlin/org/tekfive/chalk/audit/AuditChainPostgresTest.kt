package org.tekfive.chalk.audit

import com.zaxxer.hikari.HikariConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.db.DatabaseHandle
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class AuditChainPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "audit_test_" + UUID.randomUUID().toString().replace("-", "")
    private val aead = AuditFixtures.newAead()
    private lateinit var handle: DatabaseHandle
    private lateinit var chain: AuditChain

    @BeforeEach
    fun install() {
        adminSql("CREATE SCHEMA $schema")
        val config = HikariConfig()
        config.jdbcUrl = url
        config.username = user
        config.password = password
        config.schema = schema
        handle = DatabaseHandle.open(config)
        chain = AuditChain("change", handle, aead)
        chain.install()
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

    // Stands in for someone with direct database access who turns the append-only triggers off.
    private fun tamper(sql: String) {
        adminSql("ALTER TABLE $schema.change_entries DISABLE TRIGGER USER")
        adminSql("ALTER TABLE $schema.change_payloads DISABLE TRIGGER USER")
        adminSql(sql)
    }

    private fun appendThree(): List<AuditEntry> {
        val entries = listOf(
            AuditFixtures.changed("change", "level-1", JsonObject(mapOf("name" to "Internal", "rank" to 1))),
            AuditFixtures.changed("change", "level-2"),
            AuditFixtures.changed("change", "level-1", JsonObject(mapOf("name" to "Restricted", "rank" to 2))),
        )
        for (entry in entries) {
            chain.append(entry)
        }
        return entries
    }

    private fun brokenAt(): Long {
        val result = assertInstanceOf(AuditVerification.Broken::class.java, chain.verify())
        return result.sequence
    }

    @Test
    fun `appended entries read back unchanged and the chain verifies`() {
        val entries = appendThree()

        val result = assertInstanceOf(AuditVerification.Intact::class.java, chain.verify())
        assertEquals(3, result.entryCount)
        assertEquals(entries[0], chain.find(1))
        assertEquals(entries[1], chain.find(2))
        assertEquals(entries[2], chain.find(3))
        assertEquals(null, chain.find(4))
    }

    @Test
    fun `an entry delivered twice is stored once`() {
        val entry = AuditFixtures.changed("change", "level-1")

        assertEquals(1, chain.append(entry))
        assertEquals(2, chain.append(AuditFixtures.changed("change", "level-2")))
        assertEquals(1, chain.append(entry))

        val result = assertInstanceOf(AuditVerification.Intact::class.java, chain.verify())
        assertEquals(2, result.entryCount)
    }

    @Test
    fun `the database refuses to change or remove an entry`() {
        appendThree()

        assertThrows(Exception::class.java) { adminSql("UPDATE $schema.change_entries SET actor_id = 'x'") }
        assertThrows(Exception::class.java) { adminSql("DELETE FROM $schema.change_entries WHERE sequence = 3") }
        assertThrows(Exception::class.java) { adminSql("TRUNCATE $schema.change_entries") }
        assertThrows(Exception::class.java) { adminSql("UPDATE $schema.change_payloads SET salt = salt") }
        assertInstanceOf(AuditVerification.Intact::class.java, chain.verify())
    }

    @Test
    fun `an edited entry is found at its own position`() {
        appendThree()

        tamper("UPDATE $schema.change_entries SET actor_id = 'someone-else' WHERE sequence = 2")

        assertEquals(2, brokenAt())
    }

    @Test
    fun `a removed entry is found where the gap starts`() {
        appendThree()

        tamper("DELETE FROM $schema.change_entries WHERE sequence = 2")

        assertEquals(3, brokenAt())
    }

    @Test
    fun `an entry whose stored hash is replaced is found at its own position`() {
        appendThree()

        tamper("UPDATE $schema.change_entries SET hash = decode(repeat('ab', 32), 'hex') WHERE sequence = 1")

        assertEquals(1, brokenAt())
    }

    @Test
    fun `a payload moved to another entry is detected`() {
        appendThree()

        tamper(
            "UPDATE $schema.change_payloads p SET content = o.content, salt = o.salt " +
                "FROM $schema.change_payloads o WHERE p.sequence = 1 AND o.sequence = 3",
        )

        assertEquals(1, brokenAt())
    }

    @Test
    fun `two writers appending at once leave one unbroken sequence`() {
        val secondConfig = HikariConfig()
        secondConfig.jdbcUrl = url
        secondConfig.username = user
        secondConfig.password = password
        secondConfig.schema = schema
        val secondHandle = DatabaseHandle.open(secondConfig)
        val writers = listOf(chain, AuditChain("change", secondHandle, aead))
        val failures = AtomicInteger()
        val start = CountDownLatch(1)

        val threads = mutableListOf<Thread>()
        for ((number, writer) in writers.withIndex()) {
            val thread = Thread({
                start.await()
                for (entry in 1..ENTRIES_PER_WRITER) {
                    try {
                        writer.append(AuditFixtures.changed("change", "node-$number-entry-$entry"))
                    } catch (e: Exception) {
                        failures.incrementAndGet()
                    }
                }
            }, "Writer[$number]")
            thread.start()
            threads.add(thread)
        }
        start.countDown()
        for (thread in threads) {
            thread.join()
        }
        secondHandle.close()

        val stored = chain.findEntries(AuditFilter(), limit = 100)
        assertEquals(0, failures.get())
        assertEquals((1L..2 * ENTRIES_PER_WRITER).toList(), stored.map { it.sequence })
        assertEquals(2L * ENTRIES_PER_WRITER, (chain.verify() as AuditVerification.Intact).entryCount)
        val byWriter = stored.groupBy { it.entry.target?.id?.substringBefore("-entry") }
        assertEquals(setOf("node-0", "node-1"), byWriter.keys)
    }

    @Test
    fun `a removed payload leaves a chain that still verifies`() {
        val entries = appendThree()

        adminSql("DELETE FROM $schema.change_payloads WHERE sequence = 1")

        val result = assertInstanceOf(AuditVerification.Intact::class.java, chain.verify())
        assertEquals(3, result.entryCount)
        assertEquals(entries[0].copy(payload = null), chain.find(1))
    }

    @Test
    fun `a relay moves confirmed entries from a stage into the chain and leaves pending ones`(@TempDir directory: Path) {
        val stage = FileAuditStage(directory, aead)
        val committed = AuditFixtures.changed("change", "level-1", JsonObject(mapOf("rank" to 1)))
        val undecided = AuditFixtures.changed("change", "level-2")
        stage.hold(committed, StagedState.PENDING)
        stage.hold(undecided, StagedState.PENDING)
        stage.confirm(committed.entryId)
        val relay = AuditRelay(stage, listOf(chain))

        assertEquals(1, relay.run())
        assertEquals(0, relay.run())

        assertEquals(committed, chain.find(1))
        assertEquals(null, chain.find(2))
    }

    companion object {
        private const val ENTRIES_PER_WRITER = 20
    }
}
