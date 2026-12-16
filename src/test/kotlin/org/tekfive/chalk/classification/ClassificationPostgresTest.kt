package org.tekfive.chalk.classification

import com.zaxxer.hikari.HikariConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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

    private fun level(
        name: String,
        rank: Int,
        fallback: Boolean = false,
        filter: SensitivityFilter? = null,
    ): SensitivityLevel {
        return SensitivityLevel.create(
            SensitivityLevel(
                name,
                null,
                rank,
                AuditFailureMode.PROCEED,
                30,
                fallback,
                "#FDE68A",
                "#78350F",
                filter = filter,
            ),
            admin,
        )
    }

    private fun dataType(name: String, category: DataCategory = DataCategory.OTHER): DataType {
        return DataType.create(
            DataType(name, null, searchable = false, NormalizationRule.EXACT, category = category),
            admin,
        )
    }

    @Test
    fun `stored filters decide the level of a combination of data types and labels`() {
        val loaded = handle.transaction {
            val name = dataType("Name")
            val birthdate = dataType("Birthdate")
            val controlled = DataLabel.create(DataLabel("CUI", "Controlled unclassified information"), admin)
            level("Public", rank = 0, fallback = true)
            level("Internal", rank = 1, filter = SensitivityFilter.dataType(name.id))
            level(
                "Restricted",
                rank = 2,
                filter = SensitivityFilter.any(
                    SensitivityFilter.allDataTypes(name.id, birthdate.id),
                    SensitivityFilter.label(controlled.id),
                ),
            )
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
    fun `category filter stored in postgres matches newly created data types in those categories`() {
        val (nameId, diagnosisId) = handle.transaction {
            val name = dataType("Patient Name", DataCategory.DIRECT_IDENTITY)
            level("Public", rank = 0, fallback = true)
            level(
                "HIPAA",
                rank = 2,
                filter = SensitivityFilter.all(
                    SensitivityFilter.anyCategory(DataCategory.DIRECT_IDENTITY, DataCategory.INDIRECT_IDENTITY),
                    SensitivityFilter.anyCategory(DataCategory.CLINICAL),
                ),
            )
            val diagnosis = dataType("Diagnosis Code", DataCategory.CLINICAL)
            Pair(name.id, diagnosis.id)
        }

        val policy = handle.transaction { SensitivityPolicy.load() }
        val decision = policy.evaluate(setOf(nameId, diagnosisId), emptySet())

        assertEquals("HIPAA", decision.level.name)
        assertFalse(decision.usedFallback)
        assertEquals(2, decision.matchedLeaves.size)
        assertTrue(policy.evaluate(setOf(diagnosisId), emptySet()).usedFallback)
    }

    @Test
    fun `clearing a level filter stops raising the level`() {
        val nameId = handle.transaction {
            val name = dataType("Name")
            level("Public", rank = 0, fallback = true)
            val internal = level("Internal", rank = 1, filter = SensitivityFilter.dataType(name.id))
            internal.filter = null
            SensitivityLevel.update(internal, admin)
            name.id
        }

        val policy = handle.transaction { SensitivityPolicy.load() }

        assertEquals("Public", policy.levelFor(setOf(nameId), emptySet()).name)
    }

    @Test
    fun `a data type or label referenced in a filter cannot be deleted until removed from the filter`() {
        val (ssn, controlled, restricted) = handle.transaction {
            val createdType = DataType.create(
                DataType("SSN", null, searchable = true, NormalizationRule.DIGITS),
                admin,
            )
            val createdLabel = DataLabel.create(DataLabel("CUI", null), admin)
            val createdLevel = level(
                "Restricted",
                rank = 2,
                filter = SensitivityFilter.any(
                    SensitivityFilter.dataType(createdType.id),
                    SensitivityFilter.label(createdLabel.id),
                ),
            )
            Triple(createdType, createdLabel, createdLevel)
        }

        assertThrows(Exception::class.java) { handle.transaction { DataType.delete(ssn, admin) } }
        assertThrows(Exception::class.java) { handle.transaction { DataLabel.delete(controlled, admin) } }

        handle.transaction {
            restricted.filter = null
            SensitivityLevel.update(restricted, admin)
            DataType.delete(ssn, admin)
            DataLabel.delete(controlled, admin)
        }

        assertNull(handle.transaction { DataType.findById(ssn.id) })
        assertNull(handle.transaction { DataLabel.findById(controlled.id) })
    }

    @Test
    fun `a filter referencing a nonexistent data type or label is rejected and a level with a filter can be deleted`() {
        assertThrows(Exception::class.java) {
            handle.transaction {
                level("Broken Type", rank = 1, filter = SensitivityFilter.dataType(UUID.randomUUID()))
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                level("Broken Label", rank = 1, filter = SensitivityFilter.label(UUID.randomUUID()))
            }
        }

        val (ssn, restricted) = handle.transaction {
            val createdType = dataType("SSN")
            val createdLevel = level("Restricted", rank = 2, filter = SensitivityFilter.dataType(createdType.id))
            Pair(createdType, createdLevel)
        }
        handle.transaction {
            SensitivityLevel.delete(restricted, admin)
            DataType.delete(ssn, admin)
        }

        assertNull(handle.transaction { SensitivityLevel.findById(restricted.id) })
        assertNull(handle.transaction { DataType.findById(ssn.id) })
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
    fun `a level's change history captures filter updates and advances policy version`() {
        val (restricted, initialFilter, updatedFilter) = handle.transaction {
            val name = dataType("Name")
            val controlled = DataLabel.create(DataLabel("CUI", null), admin)
            val first = SensitivityFilter.dataType(name.id)
            val second = SensitivityFilter.all(
                SensitivityFilter.dataType(name.id),
                SensitivityFilter.label(controlled.id),
            )
            val created = level("Restricted", rank = 2, filter = first)
            Triple(created, first, second)
        }
        val target = SensitivityLevel.resourceOf(restricted)
        handle.transaction {
            restricted.filter = updatedFilter
            SensitivityLevel.update(restricted, admin)
        }
        handle.transaction {
            restricted.filter = null
            SensitivityLevel.update(restricted, admin)
        }

        val history = recorder.changes.filter { it.target == target }
        assertEquals(listOf("create", "update", "update"), history.map { it.action })
        assertEquals(listOf(3L, 4L, 5L), history.map { it.policyVersion })
        assertEquals(initialFilter, SensitivityFilter.fromJson(history[0].payload.obj("after")!!.obj("filter")!!))
        assertEquals(initialFilter, SensitivityFilter.fromJson(history[1].payload.obj("before")!!.obj("filter")!!))
        assertEquals(updatedFilter, SensitivityFilter.fromJson(history[1].payload.obj("after")!!.obj("filter")!!))
        assertEquals(updatedFilter, SensitivityFilter.fromJson(history[2].payload.obj("before")!!.obj("filter")!!))
        assertTrue(history[2].payload.obj("after")!!["filter"].isNull)
        assertEquals(5L, handle.transaction { SensitivityPolicy.load() }.version)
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
    fun `a data label and data type persist, update, clear, and record icon changes`() {
        val (trackedLabel, trackedType) = handle.transaction {
            val createdLabel = DataLabel.create(DataLabel("CUI", null, icon = "shield-alert"), admin)
            val createdType = DataType.create(
                DataType("SSN", null, searchable = true, NormalizationRule.DIGITS, icon = "id-card"),
                admin,
            )
            Pair(createdLabel, createdType)
        }
        val (defaultLabel, defaultType) = handle.transaction {
            val createdLabel = DataLabel.create(DataLabel("Proprietary", null), admin)
            val createdType = dataType("Badge")
            Pair(createdLabel, createdType)
        }

        assertEquals("shield-alert", handle.transaction { DataLabel.findById(trackedLabel.id) }?.icon)
        assertEquals("id-card", handle.transaction { DataType.findById(trackedType.id) }?.icon)
        assertNull(handle.transaction { DataLabel.findById(defaultLabel.id) }?.icon)
        assertNull(handle.transaction { DataType.findById(defaultType.id) }?.icon)

        handle.transaction {
            trackedLabel.icon = "lock"
            DataLabel.update(trackedLabel, admin)
            trackedType.icon = "fingerprint"
            DataType.update(trackedType, admin)
        }
        assertEquals("lock", handle.transaction { DataLabel.findById(trackedLabel.id) }?.icon)
        assertEquals("fingerprint", handle.transaction { DataType.findById(trackedType.id) }?.icon)

        handle.transaction {
            trackedLabel.icon = null
            DataLabel.update(trackedLabel, admin)
            trackedType.icon = null
            DataType.update(trackedType, admin)
        }
        assertNull(handle.transaction { DataLabel.findById(trackedLabel.id) }?.icon)
        assertNull(handle.transaction { DataType.findById(trackedType.id) }?.icon)

        val labelHistory = recorder.changes.filter { it.target == DataLabel.resourceOf(trackedLabel) }
        assertEquals(listOf("create", "update", "update"), labelHistory.map { it.action })
        assertEquals("shield-alert", labelHistory[0].payload.obj("after")?.string("icon"))
        assertEquals("shield-alert", labelHistory[1].payload.obj("before")?.string("icon"))
        assertEquals("lock", labelHistory[1].payload.obj("after")?.string("icon"))
        assertEquals("lock", labelHistory[2].payload.obj("before")?.string("icon"))
        assertTrue(labelHistory[2].payload.obj("after")!!["icon"].isNull)

        val typeHistory = recorder.changes.filter { it.target == DataType.resourceOf(trackedType) }
        assertEquals(listOf("create", "update", "update"), typeHistory.map { it.action })
        assertEquals("id-card", typeHistory[0].payload.obj("after")?.string("icon"))
        assertEquals("id-card", typeHistory[1].payload.obj("before")?.string("icon"))
        assertEquals("fingerprint", typeHistory[1].payload.obj("after")?.string("icon"))
        assertEquals("fingerprint", typeHistory[2].payload.obj("before")?.string("icon"))
        assertTrue(typeHistory[2].payload.obj("after")!!["icon"].isNull)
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
