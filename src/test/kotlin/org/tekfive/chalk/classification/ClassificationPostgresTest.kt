package org.tekfive.chalk.classification

import com.zaxxer.hikari.HikariConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.tekfive.keep.db.DatabaseHandle
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class ClassificationPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "classification_test_" + UUID.randomUUID().toString().replace("-", "")
    private val admin = ClassificationFixtures.user.ref("synthetic-admin")
    private val recorder = RecordedChanges()
    private lateinit var handle: DatabaseHandle

    @BeforeEach
    fun install() {
        adminSql("CREATE SCHEMA $schema")
        val config = HikariConfig()
        config.jdbcUrl = url
        config.username = user
        config.password = password
        config.schema = schema
        handle = DatabaseHandle.open(config)
        ClassificationSchema.install(handle)
        PolicyChanges.recordWith(recorder)
    }

    @AfterEach
    fun cleanup() {
        PolicyChanges.stopRecording()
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

    private fun level(name: String, rank: Int, fallback: Boolean = false): SensitivityLevel {
        return SensitivityLevel.create(
            SensitivityLevel(name, null, rank, AuditFailureMode.PROCEED, 30, fallback, "#FDE68A", "#78350F"),
            admin,
        )
    }

    private fun dataType(name: String): DataType {
        return DataType.create(DataType(name, null, searchable = false, NormalizationRule.EXACT), admin)
    }

    @Test
    fun `stored rules decide the level of a combination of data types and labels`() {
        val loaded = handle.transaction {
            val name = dataType("Name")
            val birthdate = dataType("Birthdate")
            val controlled = DataLabel.create(DataLabel("CUI", "Controlled unclassified information"), admin)
            level("Public", rank = 0, fallback = true)
            val internal = level("Internal", rank = 1)
            val restricted = level("Restricted", rank = 2)
            SensitivityRule.define(internal.id, setOf(name.id), emptySet(), admin)
            SensitivityRule.define(restricted.id, setOf(name.id, birthdate.id), emptySet(), admin)
            SensitivityRule.define(restricted.id, emptySet(), setOf(controlled.id), admin)
            Triple(name.id, birthdate.id, controlled.id)
        }

        val policy = handle.transaction { SensitivityPolicy.load() }

        val (name, birthdate, controlled) = loaded
        assertEquals("Internal", policy.levelFor(setOf(name), emptySet()).name)
        assertEquals("Public", policy.levelFor(setOf(birthdate), emptySet()).name)
        assertEquals("Restricted", policy.levelFor(setOf(name, birthdate), emptySet()).name)
        assertEquals("Restricted", policy.levelFor(emptySet(), setOf(controlled)).name)
        assertEquals(AuditFailureMode.PROCEED, policy.levelFor(setOf(name), emptySet()).failureMode)
        assertEquals(30, policy.levelFor(setOf(name), emptySet()).retentionDays)
    }

    @Test
    fun `a removed rule no longer raises the level`() {
        val nameId = handle.transaction {
            val name = dataType("Name")
            level("Public", rank = 0, fallback = true)
            val internal = level("Internal", rank = 1)
            val rule = SensitivityRule.define(internal.id, setOf(name.id), emptySet(), admin)
            SensitivityRule.remove(rule, admin)
            name.id
        }

        val policy = handle.transaction { SensitivityPolicy.load() }

        assertEquals("Public", policy.levelFor(setOf(nameId), emptySet()).name)
    }

    @Test
    fun `a data type a rule requires cannot be deleted`() {
        val ssn = handle.transaction {
            val created = DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), admin)
            val restricted = level("Restricted", rank = 2)
            SensitivityRule.define(restricted.id, setOf(created.id), emptySet(), admin)
            created
        }

        assertThrows(Exception::class.java) { handle.transaction { DataType.delete(ssn, admin) } }

        val policy = handle.transaction { SensitivityPolicy.load() }
        assertEquals("Restricted", policy.levelFor(setOf(ssn.id), emptySet()).name)
    }

    @Test
    fun `names differing only by case and a second fallback level are rejected`() {
        handle.transaction {
            DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), admin)
            level("Public", rank = 0, fallback = true)
        }

        assertThrows(Exception::class.java) {
            handle.transaction { dataType("ssn") }
        }
        assertThrows(Exception::class.java) { handle.transaction { level("Open", rank = 1, fallback = true) } }
        assertThrows(Exception::class.java) { handle.transaction { level("Other", rank = 0) } }
    }

    @Test
    fun `a level keeps its background colors and rejects one that is not a hex color`() {
        val id = handle.transaction { level("Restricted", rank = 2).id }

        val stored = handle.transaction { SensitivityLevel.findById(id) }
        assertEquals("#FDE68A", stored?.backgroundColorLight)
        assertEquals("#78350F", stored?.backgroundColorDark)
        assertThrows(Exception::class.java) {
            handle.transaction {
                SensitivityLevel.create(
                    SensitivityLevel("Internal", null, 1, AuditFailureMode.PROCEED, 30, false, "#FDE68A", "amber"),
                    admin,
                )
            }
        }
    }

    @Test
    fun `a level keeps how long its data may pass through and rejects a time that is not positive`() {
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val limitedId = handle.transaction {
            val limited = level("Restricted", rank = 2)
            limited.transientMaxAgeHours = 36
            SensitivityLevel.update(limited, admin).id
        }
        val unlimitedId = handle.transaction { level("Public", rank = 0).id }

        val stored = handle.transaction { SensitivityLevel.findById(limitedId) }
        val unlimited = handle.transaction { SensitivityLevel.findById(unlimitedId) }

        assertEquals(Instant.parse("2026-01-02T12:00:00Z"), stored?.transientDeadline(start))
        assertEquals(36, stored?.transientMaxAgeHours)
        assertEquals(null, unlimited?.transientDeadline(start))
        assertThrows(Exception::class.java) {
            handle.transaction {
                val invalid = level("Internal", rank = 1)
                invalid.transientMaxAgeHours = 0
                SensitivityLevel.update(invalid, admin)
            }
        }
    }

    @Test
    fun `a rule that lists nothing is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction {
                val restricted = level("Restricted", rank = 2)
                SensitivityRule.define(restricted.id, emptySet(), emptySet(), admin)
            }
        }
    }

    @Test
    fun `each change to a definition is recorded with its actor and gives the policy its next version`() {
        val ssn = handle.transaction {
            DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), admin)
        }
        handle.transaction {
            ssn.name = "Social Security number"
            DataType.update(ssn, admin)
        }

        val entries = recorder.changes
        assertEquals(listOf(1L, 2L), entries.map { it.policyVersion })
        assertEquals(listOf("create", "update"), entries.map { it.action })
        assertEquals(setOf(admin), entries.map { it.actor }.toSet())
        assertEquals(setOf(ClassificationResources.dataType.ref(ssn.id.toString())), entries.map { it.target }.toSet())
        assertEquals("SSN", entries[0].payload.obj("after")?.string("name"))
        assertEquals("SSN", entries[1].payload.obj("before")?.string("name"))
        assertEquals("Social Security number", entries[1].payload.obj("after")?.string("name"))
        assertEquals(2L, handle.transaction { SensitivityPolicy.load() }.version)
    }

    @Test
    fun `a rule's entry holds the data types and labels it requires, when defined and when removed`() {
        val (rule, nameId, labelId) = handle.transaction {
            val name = dataType("Name")
            val controlled = DataLabel.create(DataLabel("CUI", null), admin)
            val restricted = level("Restricted", rank = 2)
            val defined = SensitivityRule.define(restricted.id, setOf(name.id), setOf(controlled.id), admin)
            Triple(defined, name.id, controlled.id)
        }
        // Keep gives a deleted object a new ID, so the target is taken first.
        val target = SensitivityRule.resourceOf(rule)
        handle.transaction { SensitivityRule.remove(rule, admin) }

        val (defined, removed) = recorder.changes.filter { it.target == target }
        val after = defined.payload.obj("after")
        val before = removed.payload.obj("before")
        assertEquals(listOf(nameId.toString()), after?.array("dataTypeIds")?.items?.map { it.reqString })
        assertEquals(listOf(labelId.toString()), after?.array("labelIds")?.items?.map { it.reqString })
        assertEquals(listOf(nameId.toString()), before?.array("dataTypeIds")?.items?.map { it.reqString })
        assertEquals(listOf(4L, 5L), listOf(defined.policyVersion, removed.policyVersion))
    }

    @Test
    fun `a counterparty receives data up to its rating, and one with no rating receives nothing`() {
        val billing = ClassificationFixtures.user.ref("synthetic-billing")
        val research = ClassificationFixtures.user.ref("synthetic-research")
        val (sensitive, restricted) = handle.transaction {
            val lower = level("Sensitive", rank = 1)
            val upper = level("Restricted", rank = 2)
            CounterpartyRating.create(CounterpartyRating(research.typeId, research.id, lower.id), admin)
            Pair(lower, upper)
        }

        val policy = handle.transaction { SensitivityPolicy.load() }

        assertEquals(true, policy.mayReceive(research, sensitive))
        assertEquals(false, policy.mayReceive(research, restricted))
        assertEquals(false, policy.mayReceive(billing, sensitive))
    }

    @Test
    fun `a rating removed and given again keeps one history under its counterparty`() {
        val research = ClassificationFixtures.user.ref("synthetic-research")
        handle.transaction {
            val sensitive = level("Sensitive", rank = 1)
            val first = CounterpartyRating.create(CounterpartyRating(research.typeId, research.id, sensitive.id), admin)
            CounterpartyRating.delete(first, admin)
            CounterpartyRating.create(CounterpartyRating(research.typeId, research.id, sensitive.id), admin)
        }

        val history = recorder.changes.filter { it.target == CounterpartyRating.resourceOf(research) }

        assertEquals(listOf("create", "delete", "create"), history.map { it.action })
    }

    @Test
    fun `the policy cannot be changed while no recorder is named`() {
        PolicyChanges.stopRecording()

        assertThrows(IllegalStateException::class.java) {
            handle.transaction { DataLabel.create(DataLabel("CUI", null), admin) }
        }

        PolicyChanges.recordWith(recorder)
        val labels = handle.transaction {
            DataLabel.create(DataLabel("Export controlled", null), admin)
            DataLabel.findAll().map { it.name }
        }
        assertEquals(listOf("Export controlled"), labels)
    }
}
