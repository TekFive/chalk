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

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class AuditVerifierPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "audit_verifier_test_" + UUID.randomUUID().toString().replace("-", "")
    private val assessor = AuditFixtures.user.ref("synthetic-assessor")
    private val aead = AuditFixtures.newAead()
    private val stage = MemoryAuditStage()
    private lateinit var handle: DatabaseHandle
    private lateinit var changeChain: AuditChain
    private lateinit var dataChain: AuditChain

    @TempDir
    lateinit var directory: Path

    @BeforeEach
    fun install() {
        adminSql("CREATE SCHEMA $schema")
        val config = HikariConfig()
        config.jdbcUrl = url
        config.username = user
        config.password = password
        config.schema = schema
        handle = DatabaseHandle.open(config)
        changeChain = AuditChain("change", handle, aead)
        dataChain = AuditChain("data", handle, aead)
        changeChain.install()
        dataChain.install()
        for (number in 1..5) {
            changeChain.append(AuditFixtures.changed("change", "level-$number", JsonObject(mapOf("rank" to number))))
            dataChain.append(AuditFixtures.changed("data", "record-$number", JsonObject(mapOf("rank" to number))))
        }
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
    private fun removeTail(chain: String, afterSequence: Long) {
        adminSql("ALTER TABLE $schema.${chain}_entries DISABLE TRIGGER USER")
        adminSql("DELETE FROM $schema.${chain}_entries WHERE sequence > $afterSequence")
        adminSql("DELETE FROM $schema.${chain}_payloads WHERE sequence > $afterSequence")
    }

    private fun verifier(store: CheckpointStore?): AuditVerifier {
        return AuditVerifier(listOf(changeChain, dataChain), store, stage)
    }

    private fun standings(report: VerificationReport): Map<String, CheckpointStanding> {
        return report.chains.associate { it.chain to it.standing }
    }

    @Test
    fun `a checkpoint records each chain's last entry and leaves an entry on each chain`() {
        val store = FileCheckpointStore(directory)

        val checkpoint = verifier(store).checkpoint(assessor)

        val stored = store.latest()
        assertEquals(checkpoint.id, stored?.id)
        assertEquals(listOf("change" to 5L, "data" to 5L), stored?.heads?.map { it.chain to it.sequence })
        assertEquals(changeChain.head().hash.toHexString(), stored?.heads?.first()?.hash?.toHexString())
        assertEquals(listOf(EventType.CHECKPOINTED, EventType.CHECKPOINTED), stage.entries.map { it.eventType })
        assertEquals(listOf("change", "data"), stage.entries.map { it.chain })
        assertEquals(checkpoint.id.toString(), stage.entries.first().payload?.string("checkpointId"))

        val report = verifier(store).verify()
        assertEquals(true, report.isIntact)
        assertEquals(AssuranceTier.EXTERNAL_CHECKPOINT, report.tier)
        assertEquals(setOf(CheckpointStanding.MATCHES), standings(report).values.toSet())
        assertEquals(setOf("change", "data"), standings(report).keys)
    }

    @Test
    fun `a chain that lost its tail, or was put back to an older copy, is shorter than the checkpoint`() {
        val store = FileCheckpointStore(directory)
        verifier(store).checkpoint(assessor)
        removeTail("change", afterSequence = 3)

        val report = verifier(store).verify()

        assertEquals(false, report.isIntact)
        assertEquals(
            mapOf("change" to CheckpointStanding.ROLLED_BACK, "data" to CheckpointStanding.MATCHES),
            standings(report),
        )
        assertInstanceOf(AuditVerification.Intact::class.java, report.chains.first().verification)
    }

    @Test
    fun `without a checkpoint a removed tail passes, and the report says that case is not covered`() {
        removeTail("data", afterSequence = 3)

        val report = verifier(store = null).verify()

        assertEquals(true, report.isIntact)
        assertEquals(AssuranceTier.LOCAL, report.tier)
        assertEquals(CheckpointStanding.NOT_COVERED, standings(report)["data"])
        assertEquals(true, report.tier.covers.contains("removed tail"))
        assertThrows(IllegalStateException::class.java) { verifier(store = null).checkpoint(assessor) }
    }

    @Test
    fun `a chain holding a different entry at the checkpoint's place was rewritten`() {
        val store = FileCheckpointStore(directory)
        val taken = verifier(store).checkpoint(assessor)
        val other = ChainHead("data", 5, ByteArray(32) { 7 })
        store.save(AuditCheckpoint(UUID.randomUUID(), taken.takenAt.plusSeconds(1), listOf(taken.heads.first(), other)))

        val report = verifier(store).verify()

        assertEquals(false, report.isIntact)
        assertEquals(
            mapOf("change" to CheckpointStanding.MATCHES, "data" to CheckpointStanding.REWRITTEN),
            standings(report),
        )
    }

    @Test
    fun `chains opened without their key verify from headers alone, and an edited header is still found`() {
        val store = FileCheckpointStore(directory)
        verifier(store).checkpoint(assessor)
        val keyless = listOf(AuditChain.withoutKey("change", handle), AuditChain.withoutKey("data", handle))
        val assessorView = AuditVerifier(keyless, store, stage)

        val clean = assessorView.verify(headersOnly = true)
        adminSql("ALTER TABLE $schema.data_entries DISABLE TRIGGER USER")
        adminSql("UPDATE $schema.data_entries SET action = 'level.delete' WHERE sequence = 2")
        val edited = assessorView.verify(headersOnly = true)

        assertEquals(true, clean.isIntact)
        assertEquals(false, edited.isIntact)
        val broken = assertInstanceOf(AuditVerification.Broken::class.java, edited.chains.last().verification)
        assertEquals(2L, broken.sequence)
        assertThrows(IllegalStateException::class.java) { verifier(store).checkpoint(assessor) }
    }
}
