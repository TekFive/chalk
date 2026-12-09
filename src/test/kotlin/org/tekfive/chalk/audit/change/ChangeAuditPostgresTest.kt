package org.tekfive.chalk.audit.change

import com.zaxxer.hikari.HikariConfig
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFixtures
import org.tekfive.chalk.audit.AuditRelay
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.AuditVerification
import org.tekfive.chalk.audit.FileAuditStage
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.db.db
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KProperty1

class Device(
    val serial: String,
    var label: String,
    var pairingSecret: String,
) : UuidData() {
    companion object : AuditedTable<Device>("devices", AuditFixtures.level) {
        val serial = column(Device::serial, maxSize = 64)
        val label = column(Device::label, maxSize = 64)
        val pairingSecret = column(Device::pairingSecret, maxSize = 64)

        override val secretProperties: Set<KProperty1<Device, *>>
            get() = setOf(Device::pairingSecret)
    }
}

/** Behaves like a process that stopped before it could tell the stage how a transaction ended. */
private class StoppedBeforeResolving(private val delegate: AuditStage) : AuditStage by delegate {
    override fun confirm(entryId: UUID) {
        return
    }

    override fun discard(entryId: UUID) {
        return
    }
}

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class ChangeAuditPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "change_audit_test_" + UUID.randomUUID().toString().replace("-", "")
    private val actor = AuditFixtures.user.ref("synthetic-admin")
    private lateinit var handle: DatabaseHandle
    private lateinit var stage: FileAuditStage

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
        ChangeAuditSchema.install(handle)
        handle.transaction { SchemaUtils.create(Device) }
        stage = FileAuditStage(directory, AuditFixtures.newAead())
        ChangeAudit.start(stage)
    }

    @AfterEach
    fun cleanup() {
        ChangeAudit.stop()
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

    private fun confirmedEntries(): List<AuditEntry> {
        val entries = mutableListOf<AuditEntry>()
        stage.drain { entries.add(it) }
        return entries
    }

    private fun pendingEntries(): List<AuditEntry> {
        return stage.findPending(Instant.now().plusSeconds(60))
    }

    private fun recoveryAfterGracePeriod(): ChangeAuditRecovery {
        return ChangeAuditRecovery(stage, handle, Clock.offset(Clock.systemUTC(), Duration.ofHours(1)))
    }

    @Test
    fun `a committed create, update and delete each leave a confirmed entry with the values that changed`() {
        val device = handle.transaction { Device.create(Device("SN-1", "Ward 3", "first-secret"), actor) }
        handle.transaction {
            device.label = "Ward 4"
            Device.update(device, actor)
        }
        val id = device.id
        handle.transaction { Device.delete(device, actor) }

        val entries = confirmedEntries()

        assertEquals(listOf("create", "update", "delete"), entries.map { it.action })
        assertEquals(List(3) { AuditFixtures.level.ref(id.toString()) }, entries.map { it.target })
        assertEquals(List(3) { actor }, entries.map { it.actor })
        assertEquals(ChangeAudit.CHAIN, entries[0].chain)

        val created = entries[0].payload
        assertEquals("Ward 3", created?.obj("after")?.string("label"))
        assertEquals("SN-1", created?.obj("after")?.string("serial"))
        assertEquals(false, created?.containsKey("before"))

        val updated = entries[1].payload
        assertEquals(setOf("label"), updated?.obj("before")?.keys)
        assertEquals("Ward 3", updated?.obj("before")?.string("label"))
        assertEquals("Ward 4", updated?.obj("after")?.string("label"))

        val deleted = entries[2].payload
        assertEquals("Ward 4", deleted?.obj("before")?.string("label"))
        assertEquals(false, deleted?.containsKey("after"))
        assertEquals(0, pendingEntries().size)
    }

    @Test
    fun `a secret property is recorded as changed without its value`() {
        val device = handle.transaction { Device.create(Device("SN-2", "Ward 3", "first-secret"), actor) }
        handle.transaction {
            device.pairingSecret = "second-secret"
            Device.update(device, actor)
        }

        val entries = confirmedEntries()

        assertEquals(false, entries[0].payload?.obj("after")?.containsKey("pairingSecret"))
        assertEquals(listOf("pairingSecret"), entries[1].payload?.array("redacted")?.items?.map { it.string })
        assertEquals(false, entries[1].payload.toString().contains("second-secret"))
        assertEquals(false, entries[1].payload.toString().contains("first-secret"))
    }

    @Test
    fun `an update that changes nothing leaves no entry`() {
        val device = handle.transaction { Device.create(Device("SN-3", "Ward 3", "first-secret"), actor) }
        handle.transaction { Device.update(device, actor) }

        assertEquals(listOf("create"), confirmedEntries().map { it.action })
    }

    @Test
    fun `a rolled back change leaves neither a row nor an entry`() {
        var id: UUID? = null
        assertThrows(IllegalStateException::class.java) {
            handle.transaction {
                id = Device.create(Device("SN-4", "Ward 3", "first-secret"), actor).id
                throw IllegalStateException("synthetic failure")
            }
        }

        assertNull(handle.transaction { Device.findById(id) })
        assertEquals(0, confirmedEntries().size)
        assertEquals(0, pendingEntries().size)
    }

    @Test
    fun `a rolled back nested transaction drops its entry while the outer change is confirmed`() {
        handle.transaction {
            Device.create(Device("SN-5", "Outer", "first-secret"), actor)
            try {
                db(nestTransactions = true) {
                    Device.create(Device("SN-6", "Inner", "first-secret"), actor)
                    throw IllegalStateException("synthetic failure")
                }
            } catch (_: IllegalStateException) {
                // The outer transaction goes on without the nested change.
            }
            db(nestTransactions = true) { Device.create(Device("SN-7", "Second inner", "first-secret"), actor) }
        }

        val labels = confirmedEntries().map { it.payload?.obj("after")?.string("label") }

        assertEquals(listOf("Outer", "Second inner"), labels)
        assertEquals(listOf("Outer", "Second inner"), handle.transaction { Device.findAll().map { it.label }.sorted() })
        assertEquals(0, pendingEntries().size)
    }

    @Test
    fun `an audited table cannot be changed while change audit is stopped`() {
        ChangeAudit.stop()

        assertThrows(IllegalStateException::class.java) {
            handle.transaction { Device.create(Device("SN-8", "Ward 3", "first-secret"), actor) }
        }
        assertEquals(0, handle.transaction { Device.findAll().size })
    }

    @Test
    fun `recovery confirms an entry whose change committed and discards one whose change rolled back`() {
        ChangeAudit.stop()
        ChangeAudit.start(StoppedBeforeResolving(stage))
        handle.transaction { Device.create(Device("SN-9", "Committed", "first-secret"), actor) }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction {
                Device.create(Device("SN-10", "Rolled back", "first-secret"), actor)
                throw IllegalStateException("synthetic failure")
            }
        }
        assertEquals(2, pendingEntries().size)
        assertEquals(0, recoveryBeforeGracePeriodEnds())

        val resolved = recoveryAfterGracePeriod().run()

        assertEquals(2, resolved)
        assertEquals(listOf("Committed"), confirmedEntries().map { it.payload?.obj("after")?.string("label") })
        assertEquals(0, pendingEntries().size)
    }

    @Test
    fun `recovery waits for a change that is still in progress instead of discarding its entry`() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = Thread.ofVirtual().name("ChangeAuditTest[writer]").start {
            handle.transaction {
                Device.create(Device("SN-11", "Slow", "first-secret"), actor)
                held.countDown()
                release.await()
            }
        }
        held.await()
        val resolved = AtomicInteger(-1)
        val recovery = Thread.ofVirtual().name("ChangeAuditTest[recovery]").start {
            resolved.set(recoveryAfterGracePeriod().run())
        }

        recovery.join(RECOVERY_WAIT_MILLIS)
        val finishedEarly = !recovery.isAlive
        release.countDown()
        writer.join()
        recovery.join()

        assertEquals(false, finishedEarly)
        assertEquals(1, resolved.get())
        assertEquals(listOf("Slow"), confirmedEntries().map { it.payload?.obj("after")?.string("label") })
    }

    @Test
    fun `relayed change entries form a chain that verifies`() {
        val chain = AuditChain(ChangeAudit.CHAIN, handle, AuditFixtures.newAead())
        chain.install()
        val device = handle.transaction { Device.create(Device("SN-12", "Ward 3", "first-secret"), actor) }
        handle.transaction {
            device.label = "Ward 4"
            Device.update(device, actor)
        }

        val relayed = AuditRelay(stage, listOf(chain)).run()

        assertEquals(2, relayed)
        assertEquals(2L, (chain.verify() as AuditVerification.Intact).entryCount)
        assertEquals("Ward 4", chain.find(2)?.payload?.obj("after")?.string("label"))
    }

    @Test
    fun `rows changed, added, or removed by direct statements are found against the chain`() {
        val chain = AuditChain(ChangeAudit.CHAIN, handle, AuditFixtures.newAead())
        chain.install()
        val (edited, removed, untouched, retired) = handle.transaction {
            listOf(
                Device.create(Device("SN-20", "Ward 1", "secret-a"), actor),
                Device.create(Device("SN-21", "Ward 2", "secret-b"), actor),
                Device.create(Device("SN-22", "Ward 3", "secret-c"), actor),
                Device.create(Device("SN-23", "Ward 4", "secret-d"), actor),
            )
        }
        handle.transaction {
            untouched.label = "Ward 5"
            Device.update(untouched, actor)
        }
        val retiredResource = Device.resourceOf(retired)
        handle.transaction { Device.delete(retired, actor) }
        AuditRelay(stage, listOf(chain)).run()
        val clean = handle.transaction { Device.verifyRows(chain) }

        val addedId = UUID.randomUUID()
        adminSql("UPDATE $schema.devices SET label = 'Ward 9', pairing_secret = 'other' WHERE id = '${edited.id}'")
        adminSql("DELETE FROM $schema.devices WHERE id = '${removed.id}'")
        adminSql(
            "INSERT INTO $schema.devices (id, serial, label, pairing_secret) " +
                "VALUES ('$addedId', 'SN-99', 'Ward 7', 'secret-e')",
        )
        val problems = handle.transaction { Device.verifyRows(chain) }

        assertEquals(emptyList<RowProblem>(), clean)
        assertEquals(
            mapOf(
                edited.id.toString() to RowStanding.DIFFERS,
                removed.id.toString() to RowStanding.MISSING,
                addedId.toString() to RowStanding.NOT_RECORDED,
            ),
            problems.associate { it.resource.id to it.standing },
        )
        assertEquals(listOf("label"), problems.single { it.standing == RowStanding.DIFFERS }.properties)
        assertEquals(false, problems.any { it.resource == retiredResource })
    }

    @Test
    fun `the changes of one transaction share an action ID, and another transaction gets its own`() {
        handle.transaction {
            Device.create(Device("SN-40", "Ward 1", "secret-a"), actor)
            Device.create(Device("SN-41", "Ward 2", "secret-b"), actor)
        }
        handle.transaction { Device.create(Device("SN-42", "Ward 3", "secret-c"), actor) }

        val actionIds = confirmedEntries().map { it.actionId }

        assertEquals(1, actionIds.take(2).toSet().size)
        assertEquals(2, actionIds.toSet().size)
        assertEquals(false, actionIds.contains(null))
    }

    @Test
    fun `a write that names no actor fails and stores nothing`() {
        val unattributed: UuidDataTable<Device> = Device

        assertThrows(UnsupportedOperationException::class.java) {
            handle.transaction { unattributed.create(Device("SN-30", "Ward 1", "secret-a")) }
        }
        val device = handle.transaction { Device.create(Device("SN-31", "Ward 2", "secret-b"), actor) }
        assertThrows(UnsupportedOperationException::class.java) { handle.transaction { unattributed.delete(device) } }

        assertEquals(listOf("SN-31"), handle.transaction { Device.findAll().map { it.serial } })
        assertEquals(listOf("create"), confirmedEntries().map { it.action })
    }

    private fun recoveryBeforeGracePeriodEnds(): Int {
        val resolved = ChangeAuditRecovery(stage, handle).run()
        assertEquals(2, pendingEntries().size)
        return resolved
    }

    companion object {
        private const val RECOVERY_WAIT_MILLIS = 400L
    }
}
