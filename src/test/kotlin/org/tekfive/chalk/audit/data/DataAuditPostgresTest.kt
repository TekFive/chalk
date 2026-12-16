package org.tekfive.chalk.audit.data

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.resource.ResourceType
import java.time.Duration
import java.time.Clock
import org.junit.jupiter.api.Assertions.assertNull
import org.tekfive.chalk.classification.LabelClassification
import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.CounterpartyRating
import org.tekfive.chalk.audit.change.ChangeAuditSchema
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.MemoryAuditStage
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.prf.PredefinedPrfParameters
import com.google.crypto.tink.prf.PrfConfig
import com.google.crypto.tink.prf.PrfSet
import com.zaxxer.hikari.HikariConfig
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.AuditFixtures
import org.tekfive.chalk.audit.AuditRelay
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.AuditVerification
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.FileAuditStage
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.SensitivityFilter
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.tekfive.keep.db.DatabaseHandle
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/** A stage that can be made unreachable, and that can lose the entries of chosen actions. */
private class FlakyStage(private val delegate: AuditStage) : AuditStage by delegate {
    var isReachable = true
    var lostActions = emptySet<String>()

    override fun hold(entry: AuditEntry, state: StagedState) {
        if (!isReachable || entry.action in lostActions) {
            error("synthetic stage failure")
        }
        delegate.hold(entry, state)
    }
}

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class DataAuditPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "data_audit_test_" + UUID.randomUUID().toString().replace("-", "")
    private val actor = AuditFixtures.user.ref("synthetic-clerk")
    private val admin = AuditFixtures.user.ref("synthetic-admin")
    private val run = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0003"), "Workflow run")
    private val importType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0004"), "Import")
    private val partner = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0005"), "Partner")
    private val trusted = partner.ref("partner-trusted")
    private val limited = partner.ref("partner-limited")
    private val reviewedAt = Instant.ofEpochMilli(1_800_000_000_000)
    private val reviewer = ClassificationSource.Manual("synthetic-reviewer", reviewedAt)
    private val detector = ClassificationSource.Detected("v1", "pattern:ssn", 0.95, reviewedAt)
    private lateinit var handle: DatabaseHandle
    private lateinit var stage: FlakyStage
    private lateinit var keys: KeysetHandle
    private lateinit var references: ReferenceCipher
    private lateinit var audit: DataAudit
    private lateinit var name: DataType
    private lateinit var birthdate: DataType
    private lateinit var birthYear: DataType
    private lateinit var ssn: DataType
    private lateinit var controlled: DataLabel
    private lateinit var open: SensitivityLevel
    private lateinit var internal: SensitivityLevel
    private lateinit var restricted: SensitivityLevel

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
        ClassificationSchema.install(handle)
        DataAuditSchema.install(handle)
        ChangeAuditSchema.install(handle)
        ChangeAudit.start(MemoryAuditStage())
        handle.transaction {
            name = dataType("Name", NormalizationRule.NAME_FOLD)
            birthdate = dataType("Birthdate", NormalizationRule.ISO_DATE)
            birthYear = dataType("Birth year", NormalizationRule.EXACT)
            ssn = DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), admin)
            controlled = DataLabel.create(DataLabel("CUI", null), admin)
            open = level("Public", 0, AuditFailureMode.PROCEED, fallback = true)
            internal = level(
                "Internal",
                1,
                AuditFailureMode.PROCEED,
                filter = SensitivityFilter.dataType(name.id),
            )
            restricted = level(
                "Restricted",
                2,
                AuditFailureMode.BLOCK,
                filter = SensitivityFilter.any(
                    SensitivityFilter.allDataTypes(name.id, birthdate.id),
                    SensitivityFilter.dataType(ssn.id),
                    SensitivityFilter.all(
                        SensitivityFilter.dataType(birthdate.id),
                        SensitivityFilter.label(controlled.id),
                    ),
                ),
            )
            CounterpartyRating.create(CounterpartyRating(trusted.typeId, trusted.id, restricted.id), admin)
            CounterpartyRating.create(CounterpartyRating(limited.typeId, limited.id, internal.id), admin)
        }
        PrfConfig.register()
        keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        stage = FlakyStage(FileAuditStage(directory, AuditFixtures.newAead()))
        references = ReferenceCipher(AuditFixtures.newAead())
        audit = newAudit(keys)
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

    private fun dataType(name: String, rule: NormalizationRule): DataType {
        return DataType.create(DataType(name, null, searchable = false, rule), admin)
    }

    private fun level(
        name: String,
        rank: Int,
        mode: AuditFailureMode,
        fallback: Boolean = false,
        filter: SensitivityFilter? = null,
    ): SensitivityLevel {
        val level = SensitivityLevel(name, null, rank, mode, null, fallback, "#FDE68A", "#78350F", filter = filter)
        return SensitivityLevel.create(level, admin)
    }

    private fun policy(): SensitivityPolicy {
        return handle.transaction { SensitivityPolicy.load() }
    }

    private fun newAudit(keyset: KeysetHandle): DataAudit {
        val prfSet = keyset.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java)
        return DataAudit(stage, handle, Fingerprinter(prfSet), references, { policy() })
    }

    private fun patient(
        ssnValue: String,
        source: ClassificationSource = reviewer,
        isComplete: Boolean = true,
        labels: List<LabelClassification> = emptyList(),
    ): DataRecord {
        val classified = ClassifiedData(
            listOf(
                FieldClassification("patient.name", name.id, reviewer),
                FieldClassification("patient.dob", birthdate.id, reviewer),
                FieldClassification("patient.ssn", ssn.id, source),
            ),
            labels,
            isComplete,
        )
        val values = mapOf(
            "patient.name" to "Synthetic Patient",
            "patient.dob" to "1970-01-01",
            "patient.ssn" to ssnValue,
        )
        return audit.bringIn(actor, importType.ref("import-1"), classified, values, run.ref("run-1"))
    }

    /** Rows of patients brought in as one record, one row for each of [ssnValues]. */
    private fun patientBatch(ssnValues: List<String?>): DataRecord {
        val classified = ClassifiedData(
            listOf(
                FieldClassification("patient.name", name.id, reviewer),
                FieldClassification("patient.ssn", ssn.id, reviewer),
            ),
        )
        val values = mapOf(
            "patient.name" to ssnValues.map { "Synthetic Patient" },
            "patient.ssn" to ssnValues,
        )
        val source = importType.ref("import-1")
        return audit.bringInBatch(actor, source, classified, ssnValues.size, values, run.ref("run-1"))
    }

    private fun recordCount(): Int {
        return handle.transaction { DataRecord.findAll().size }
    }

    private fun heldEntries(): List<AuditEntry> {
        val entries = mutableListOf<AuditEntry>()
        stage.drain { entries.add(it) }
        return entries
    }

    private fun matches(keyset: KeysetHandle, value: String): List<FingerprintMatch> {
        val prfSet = keyset.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java)
        val candidates = Fingerprinter(prfSet).candidates(ssn, value)
        return handle.transaction { DataFingerprints.findMatches(ssn.id, candidates) }
    }

    private fun matchingRecordIds(keyset: KeysetHandle, value: String): Set<UUID> {
        return matches(keyset, value).map { it.field.recordId }.toSet()
    }

    private fun levelIdOf(entry: AuditEntry): String? {
        return entry.payload?.string("levelId")
    }

    private fun subjectsOf(entry: AuditEntry): List<DataSubject> {
        return DataAuditPayload.subjects(entry.payload)
    }

    /** Every text column of every tracking table, joined, to check that no value was stored. */
    private fun trackingTableText(): String {
        val text = StringBuilder()
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { statement ->
                for (table in DataAuditSchema.tables) {
                    val rows = statement.executeQuery("SELECT row_to_json(t)::text FROM $schema.${table.tableName} t")
                    while (rows.next()) {
                        text.append(rows.getString(1)).append('\n')
                    }
                }
            }
        }
        return text.toString()
    }

    @Test
    fun `data entering is recorded with who classified it, the policy version, and no values`() {
        val record = patient("900-12-3456", source = detector)

        val entry = heldEntries().single()

        assertEquals(EventType.ENTERED, entry.eventType)
        assertEquals(run.ref("run-1"), entry.context)
        assertNull(entry.target)
        assertEquals(restricted.id.toString(), levelIdOf(entry))
        assertEquals(AuditFailureMode.BLOCK, entry.failureMode)
        assertEquals(policy().version, entry.policyVersion)
        val statements = entry.payload?.obj("classification")?.array("fields")?.items.orEmpty()
        val ssnSource = statements.single { it.reqObj.string("path") == "patient.ssn" }.reqObj.obj("source")
        assertEquals("detected", ssnSource?.string("kind"))
        assertEquals("pattern:ssn", ssnSource?.string("detector"))
        assertEquals("0.95", ssnSource?.string("score"))
        val entryText = entry.toJsonObject().toJsonString()
        assertFalse(entryText.contains("900123456") || entryText.contains("900-12-3456"))
        assertFalse(entryText.contains("Synthetic Patient"))

        val paths = setOf("patient.name", "patient.dob", "patient.ssn")
        assertEquals(listOf(DataSubject(record.id, paths)), subjectsOf(entry))
        assertEquals(setOf(record.id), DataAuditPayload.wholeRecordIds(entry.payload))
        val tracked = trackingTableText()
        assertFalse(tracked.contains("900123456") || tracked.contains("900-12-3456"))
        assertFalse(tracked.contains("Synthetic Patient") || tracked.contains("1970-01-01"))
    }

    @Test
    fun `a searchable value is found however it is written, and other data types are not fingerprinted`() {
        val first = patient("900-12-3456")
        val second = patient("900 12 3456")
        patient("900-65-4321")

        assertEquals(setOf(first.id, second.id), matchingRecordIds(keys, "900123456"))
        assertEquals(emptySet<UUID>(), matchingRecordIds(keys, "900-00-0000"))

        var fingerprinted = 0
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { statement ->
                val rows = statement.executeQuery("SELECT count(*) FROM $schema.data_fingerprints")
                rows.next()
                fingerprinted = rows.getInt(1)
            }
        }
        assertEquals(3, fingerprinted)
    }

    @Test
    fun `a value stays searchable after the fingerprint key is rotated`() {
        val before = patient("900-12-3456")
        val newKey = KeysetHandle.generateEntryFromParameters(PredefinedPrfParameters.HMAC_SHA256_PRF)
            .withRandomId()
            .makePrimary()
        val rotated = KeysetHandle.newBuilder(keys).addEntry(newKey).build()
        audit = newAudit(rotated)
        val after = patient("900-12-3456")

        assertEquals(setOf(before.id, after.id), matchingRecordIds(rotated, "900123456"))
        assertEquals(setOf(before.id), matchingRecordIds(keys, "900123456"))
    }

    @Test
    fun `the level of an operation comes from the fields it touches`() {
        val record = patient("900-12-3456")
        heldEntries()

        audit.access(actor, listOf(DataSubject(record.id, setOf("patient.name"))))
        audit.access(actor, listOf(DataSubject(record.id, setOf("patient.name", "patient.dob"))))
        audit.access(actor, listOf(DataSubject(record.id, setOf("patient.unknown"))))
        audit.access(
            actor,
            listOf(DataSubject(record.id)),
            decision = AuditDecision.DENIED,
            reasonCode = "no-clearance",
        )

        val entries = heldEntries()
        assertEquals(List(4) { EventType.ACCESSED }, entries.map { it.eventType })
        assertEquals(
            listOf(internal.id, restricted.id, restricted.id, restricted.id).map { it.toString() },
            entries.map { levelIdOf(it) },
        )
        assertEquals(AuditDecision.DENIED, entries[3].decision)
        assertEquals("no-clearance", entries[3].reasonCode)
    }

    @Test
    fun `a record that was not fully classified is handled at the strictest level`() {
        val record = patient("900-12-3456", isComplete = false)
        heldEntries()

        audit.access(actor, listOf(DataSubject(record.id, setOf("patient.name"))))

        assertEquals(restricted.id.toString(), levelIdOf(heldEntries().single()))
    }

    @Test
    fun `a disclosure records its intent before sending and its outcome after`() {
        val record = patient("900-12-3456")
        heldEntries()
        val subjects = listOf(DataSubject(record.id, setOf("patient.ssn")))
        var heldWhenSent = -1

        val sent = audit.disclose(actor, trusted, subjects) { permit ->
            heldWhenSent = stage.backlog().confirmed
            permit.isRecorded
        }
        assertThrows(IllegalStateException::class.java) {
            audit.disclose(actor, trusted, subjects) { error("synthetic send failure") }
        }

        val entries = heldEntries()
        assertEquals(true, sent)
        assertEquals(1, heldWhenSent)
        assertEquals(
            listOf("disclose.intent", "disclose.delivered", "disclose.intent", "disclose.failed"),
            entries.map { it.action },
        )
        assertEquals(List(4) { trusted }, entries.map { it.counterparty })
        assertEquals(entries[0].entryId.toString(), entries[1].payload?.string("intentEntryId"))
        assertEquals("IllegalStateException", entries[3].reasonCode)
    }

    @Test
    fun `a counterparty rated below the data, or not rated, is refused and the attempt is recorded`() {
        val record = patient("900-12-3456")
        heldEntries()
        val identity = listOf(DataSubject(record.id, setOf("patient.name", "patient.dob")))
        val nameOnly = listOf(DataSubject(record.id, setOf("patient.name")))
        var sends = 0

        val tooLow = assertThrows(DisclosureDeniedException::class.java) {
            audit.disclose(actor, limited, identity) { sends++ }
        }
        val unrated = assertThrows(DisclosureDeniedException::class.java) {
            audit.disclose(actor, partner.ref("partner-unknown"), nameOnly) { sends++ }
        }
        audit.disclose(actor, limited, nameOnly) { sends++ }

        val entries = heldEntries()
        assertEquals(1, sends)
        assertEquals("counterparty-rating", tooLow.reasonCode)
        assertEquals("counterparty-unrated", unrated.reasonCode)
        assertEquals(
            listOf("disclose.denied", "disclose.denied", "disclose.intent", "disclose.delivered"),
            entries.map { it.action },
        )
        assertEquals(listOf(AuditDecision.DENIED, AuditDecision.DENIED), entries.take(2).map { it.decision })
        assertEquals(listOf("counterparty-rating", "counterparty-unrated"), entries.take(2).map { it.reasonCode })
        assertEquals(identity, subjectsOf(entries[0]))
        assertEquals(restricted.id.toString(), levelIdOf(entries[0]))
    }

    @Test
    fun `when the entry cannot be held, the level decides whether the data may be sent`() {
        val record = patient("900-12-3456")
        stage.isReachable = false
        var sends = 0

        assertThrows(AuditUnavailableException::class.java) {
            audit.disclose(actor, trusted, listOf(DataSubject(record.id))) { sends++ }
        }
        assertThrows(AuditUnavailableException::class.java) {
            audit.access(actor, listOf(DataSubject(record.id, setOf("patient.ssn"))))
        }
        assertEquals(0, sends)

        val nameOnly = listOf(DataSubject(record.id, setOf("patient.name")))
        val recorded = audit.disclose(actor, trusted, nameOnly) { permit ->
            sends++
            permit.isRecorded
        }
        assertEquals(1, sends)
        assertEquals(false, recorded)
    }

    @Test
    fun `entries missed while the stage was unreachable leave a gap marker once it returns`() {
        val record = patient("900-12-3456")
        heldEntries()
        val nameOnly = listOf(DataSubject(record.id, setOf("patient.name")))

        stage.isReachable = false
        audit.disclose(actor, trusted, nameOnly) {}
        audit.access(actor, nameOnly)
        stage.isReachable = true
        audit.access(actor, nameOnly)
        audit.access(actor, nameOnly)

        val entries = heldEntries()
        assertEquals(2, entries.count { it.eventType == EventType.ACCESSED })
        val gap = entries.single { it.eventType == EventType.GAP }.payload
        assertEquals(3, gap?.get("count")?.int)
        val counts = gap?.obj("countsByAction")
        assertEquals(
            listOf(1, 1, 1),
            listOf("disclose.intent", "disclose.delivered", "access").map { counts?.get(it)?.int },
        )
    }

    @Test
    fun `a changed value is found by its new value, and the old value still leads to the record`() {
        val record = patient("900-12-3456")
        heldEntries()
        val field = FieldRef(record.id, "patient.ssn")

        audit.changeValue(actor, field, "900-77-0003", run.ref("run-2"))

        val entry = heldEntries().single()
        assertEquals(EventType.VALUE_CHANGED, entry.eventType)
        assertEquals(run.ref("run-2"), entry.context)
        assertEquals(listOf(DataSubject(record.id, setOf("patient.ssn"))), subjectsOf(entry))
        val entryText = entry.toJsonObject().toJsonString()
        val values = listOf("900-12-3456", "900123456", "900-77-0003", "900770003")
        assertFalse(values.any { it in entryText })

        val old = matches(keys, "900-12-3456").single()
        val current = matches(keys, "900770003").single()
        assertEquals(listOf(field, field), listOf(old.field, current.field))
        assertEquals(true, old.heldUntil != null)
        assertNull(current.heldUntil)
        assertThrows(IllegalArgumentException::class.java) {
            audit.changeValue(actor, FieldRef(record.id, "patient.missing"), "x")
        }
    }

    @Test
    fun `a removed value keeps its fingerprint, and later operations are judged without it`() {
        val record = patient("900-12-3456")
        heldEntries()
        val field = FieldRef(record.id, "patient.ssn")

        audit.removeValue(actor, field, run.ref("run-2"))
        audit.access(actor, listOf(DataSubject(record.id)))
        audit.disclose(actor, limited, listOf(DataSubject(record.id, setOf("patient.dob")))) {}

        val entries = heldEntries()
        assertEquals(EventType.VALUE_REMOVED, entries[0].eventType)
        assertEquals(restricted.id.toString(), levelIdOf(entries[0]))
        assertEquals(setOf("patient.name", "patient.dob"), subjectsOf(entries[1]).single().paths)
        assertEquals(listOf("disclose.intent", "disclose.delivered"), entries.drop(2).map { it.action })
        assertEquals(open.id.toString(), levelIdOf(entries[2]))

        val kept = matches(keys, "900-12-3456").single()
        assertEquals(field, kept.field)
        assertEquals(true, kept.heldUntil != null)
        assertThrows(IllegalArgumentException::class.java) { audit.removeValue(actor, field) }
    }

    @Test
    fun `a label raises the level while it is on the record, and entries keep the labels of their time`() {
        val record = patient("900-12-3456")
        val birthdateOnly = listOf(DataSubject(record.id, setOf("patient.dob")))
        heldEntries()

        audit.access(actor, birthdateOnly)
        audit.applyLabel(admin, record.id, controlled.id)
        audit.access(actor, birthdateOnly)
        audit.removeLabel(admin, record.id, controlled.id)
        audit.access(actor, birthdateOnly)

        val entries = heldEntries()
        assertEquals(
            listOf(
                EventType.ACCESSED,
                EventType.LABEL_APPLIED,
                EventType.ACCESSED,
                EventType.LABEL_REMOVED,
                EventType.ACCESSED,
            ),
            entries.map { it.eventType },
        )
        assertEquals(
            listOf(open.id, restricted.id, restricted.id, restricted.id, open.id).map { it.toString() },
            entries.map { levelIdOf(it) },
        )
        val labelsByEntry = entries.map { entry -> entry.payload?.array("labelIds")?.items?.map { it.reqString } }
        val label = listOf(controlled.id.toString())
        assertEquals(listOf(emptyList(), label, label, label, emptyList()), labelsByEntry)
        assertEquals(admin, entries[1].actor)
        assertEquals(controlled.id.toString(), entries[1].payload?.string("labelId"))
        assertThrows(IllegalArgumentException::class.java) { audit.removeLabel(admin, record.id, controlled.id) }
    }

    @Test
    fun `a derived field is added to its record and linked to the field it was made from`() {
        val record = patient("900-12-3456")
        heldEntries()
        val outputs = ClassifiedData(listOf(FieldClassification("patient.birthYear", birthYear.id, reviewer)))
        val edge = LineageEdge("patient.birthYear", FieldRef(record.id, "patient.dob"), "year-of")

        val output = audit.derive(actor, run.ref("run-1"), listOf(edge), outputs, into = record.id)
        audit.access(actor, listOf(DataSubject(record.id, setOf("patient.birthYear"))))

        val (derived, accessed) = heldEntries()
        assertEquals(record.id, output.id)
        assertEquals(EventType.DERIVED, derived.eventType)
        assertEquals(run.ref("run-1"), derived.context)
        val made = listOf(DataSubject(record.id, setOf("patient.birthYear")))
        assertEquals(made, DataAuditPayload.outputs(derived.payload))
        assertEquals(listOf(DataSubject(record.id, setOf("patient.birthYear", "patient.dob"))), subjectsOf(derived))
        assertEquals("year-of", derived.payload?.array("edges")?.items?.single()?.reqObj?.string("transform"))
        assertEquals(open.id.toString(), levelIdOf(accessed))

        val link = handle.transaction { DataLineage.findDerivedFrom(setOf(record.id)) }.single()
        assertEquals(
            listOf("patient.birthYear", "patient.dob", "year-of"),
            listOf(link.outputPath, link.inputPath, link.transform),
        )
    }

    @Test
    fun `a copy made without some fields is a new record that keeps the labels and gaps of its source`() {
        val marking = listOf(LabelClassification(controlled.id, reviewer))
        val record = patient("900-12-3456", isComplete = false, labels = marking)
        heldEntries()
        val outputs = ClassifiedData(listOf(FieldClassification("copy.dob", birthdate.id, reviewer)))
        val edge = LineageEdge("copy.dob", FieldRef(record.id, "patient.dob"), "copy")

        val copy = audit.derive(actor, run.ref("run-1"), listOf(edge), outputs)

        heldEntries()
        val stored = handle.transaction { DataRecord.findById(copy.id) }
        assertEquals(true, copy.id != record.id)
        assertEquals(listOf(run.id, "run-1", false), listOf(stored?.sourceTypeId, stored?.sourceId, stored?.complete))
        audit.access(actor, listOf(DataSubject(copy.id)))
        val accessed = heldEntries().single()
        assertEquals(listOf(controlled.id.toString()), accessed.payload?.array("labelIds")?.items?.map { it.reqString })
        assertEquals(restricted.id.toString(), levelIdOf(accessed))
        assertThrows(IllegalArgumentException::class.java) {
            audit.derive(actor, run.ref("run-1"), listOf(edge), ClassifiedData(emptyList()))
        }
    }

    @Test
    fun `output of a step that cannot be traced is marked with what the step had received`() {
        val record = patient("900-12-3456")
        heldEntries()
        val summary = ClassifiedData(listOf(FieldClassification("summary.text", name.id, detector)))
        val received = listOf(DataSubject(record.id, setOf("patient.name", "patient.dob")))

        val output = audit.bringIn(actor, partner.ref("model-1"), summary, emptyMap(), stepInputs = received)

        val entry = heldEntries().single()
        assertEquals(EventType.ENTERED, entry.eventType)
        assertEquals(listOf(DataSubject(output.id, setOf("summary.text"))), subjectsOf(entry))
        val marked = handle.transaction { DataStepInput.findOutputsOf(setOf(record.id)) }
        assertEquals(setOf(output.id), marked.map { it.outputRecordId }.toSet())
        assertEquals(setOf("patient.name", "patient.dob"), marked.map { it.inputPath }.toSet())
        assertEquals(0, handle.transaction { DataLineage.findDerivedFrom(setOf(record.id)) }.size)
    }

    @Test
    fun `relayed entries verify and can be found by the record they touched`() {
        val chain = AuditChain(DataAudit.CHAIN, handle, AuditFixtures.newAead())
        chain.install()
        val first = patient("900-12-3456")
        val second = patient("900-65-4321")
        audit.access(actor, listOf(DataSubject(first.id, setOf("patient.ssn"))))
        val index = DataAuditIndex(handle)

        val relayed = AuditRelay(stage, listOf(chain)) { entry, sequence -> index.index(entry, sequence) }.run()

        assertEquals(3, relayed)
        assertEquals(3L, (chain.verify() as AuditVerification.Intact).entryCount)
        val indexed = handle.transaction {
            listOf(first, second).map { DataEntrySubjects.findEntries(setOf(it.id), AuditFilter(), 0, 10).size }
        }
        assertEquals(listOf(2, 1), indexed)
        assertEquals(0, Files.list(directory.resolve("confirmed")).use { it.count() })
    }

    @Test
    fun `a disclosure with no recorded outcome is reported as unresolved, and no outcome is invented`() {
        val chain = AuditChain(DataAudit.CHAIN, handle, AuditFixtures.newAead())
        chain.install()
        val record = patient("900-12-3456")
        val subjects = listOf(DataSubject(record.id, setOf("patient.ssn")))
        audit.disclose(actor, trusted, subjects) {}
        stage.lostActions = setOf(DataAudit.ACTION_DELIVERED)
        audit.disclose(actor, trusted, subjects) {}
        stage.lostActions = emptySet()
        val index = DataAuditIndex(handle)
        AuditRelay(stage, listOf(chain)) { entry, sequence -> index.index(entry, sequence) }.run()
        val intents = chain.findEntries(AuditFilter(), limit = 100)
            .filter { it.entry.action == DataAudit.ACTION_INTENT }

        val early = DisclosureReconciliation(handle).run()
        val later = Clock.offset(Clock.systemUTC(), Duration.ofHours(1))
        val unresolved = DisclosureReconciliation(handle, later).run()

        assertEquals(0, early.size)
        assertEquals(listOf(intents[1].entry.entryId), unresolved.map { it.intentEntryId })
        assertEquals(4L, (chain.verify() as AuditVerification.Intact).entryCount)
    }

    @Test
    fun `rows of one shape enter as one record with one entry, and each searchable value leads to its row`() {
        val batch = patientBatch(listOf("900-12-3456", null, "900-65-4321", "no digits here", "900 12 3456"))

        val entry = heldEntries().single()

        assertEquals(EventType.ENTERED, entry.eventType)
        assertEquals(5L, entry.payload?.long("rowCount"))
        assertEquals(listOf(DataSubject(batch.id, setOf("patient.name", "patient.ssn"))), subjectsOf(entry))
        assertEquals(restricted.id.toString(), levelIdOf(entry))
        assertEquals(1, recordCount())
        assertEquals(5, handle.transaction { DataRecord.findById(batch.id) }?.rowCount)
        assertEquals(setOf("patient.name", "patient.ssn"), handle.transaction { TrackedData.pathsOf(batch.id) })

        val field = FieldRef(batch.id, "patient.ssn")
        val first = matches(keys, "900123456")
        assertEquals(listOf(0, 4), first.map { it.row }.sorted())
        assertEquals(listOf(field, field), first.map { it.field })
        assertEquals(listOf(2), matches(keys, "900-65-4321").map { it.row })
        val tracked = trackingTableText()
        assertFalse(tracked.contains("900123456") || tracked.contains("900-12-3456"))
        assertFalse(tracked.contains("Synthetic Patient"))
    }

    @Test
    fun `a batch whose values do not cover every row, or with too many rows, is refused and leaves nothing`() {
        val classified = ClassifiedData(listOf(FieldClassification("patient.ssn", ssn.id, reviewer)))
        val source = importType.ref("import-1")
        val tooFew = mapOf("patient.ssn" to listOf<String?>("900-12-3456"))

        assertThrows(IllegalArgumentException::class.java) {
            audit.bringInBatch(actor, source, classified, 3, tooFew)
        }
        assertThrows(IllegalArgumentException::class.java) {
            audit.bringInBatch(actor, source, classified, 0, emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            audit.bringInBatch(actor, source, classified, Int.MAX_VALUE, emptyMap())
        }

        assertEquals(emptyList<AuditEntry>(), heldEntries())
        assertEquals(0, recordCount())
        assertEquals(emptyList<FingerprintMatch>(), matches(keys, "900-12-3456"))
    }

    @Test
    fun `a value of a batch cannot be changed by path alone, and removing a field ends it in every row`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321"))
        heldEntries()
        val field = FieldRef(batch.id, "patient.ssn")

        assertThrows(IllegalArgumentException::class.java) { audit.changeValue(actor, field, "900-00-0000") }

        assertEquals(emptyList<AuditEntry>(), heldEntries())
        assertEquals(listOf<Instant?>(null), matches(keys, "900-12-3456").map { it.heldUntil })
        assertEquals(emptyList<FingerprintMatch>(), matches(keys, "900-00-0000"))

        audit.removeValue(actor, field)

        assertEquals(EventType.VALUE_REMOVED, heldEntries().single().eventType)
        val ended = matches(keys, "900-12-3456") + matches(keys, "900-65-4321")
        assertEquals(listOf(0, 1), ended.map { it.row })
        assertEquals(listOf(false, false), ended.map { it.heldUntil == null })
    }

    @Test
    fun `an operation that names rows is recorded with them, and a row its record lacks is refused`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321", "900-11-2222", null, "900-33-4444"))
        heldEntries()
        val page = DataSubject(batch.id, setOf("patient.ssn"), RowSet.range(1, 2))
        val lastRow = DataSubject(batch.id, rows = RowSet.of(4))

        audit.access(actor, listOf(page))
        audit.acquire(actor, run.ref("run-2"), listOf(lastRow))
        audit.disclose(actor, trusted, listOf(page)) {}
        assertThrows(IllegalArgumentException::class.java) {
            audit.access(actor, listOf(DataSubject(batch.id, rows = RowSet.of(5))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            audit.access(actor, listOf(page, DataSubject(batch.id, setOf("patient.name"), RowSet.of(0))))
        }

        val entries = heldEntries()
        assertEquals(listOf("access", "acquire", "disclose.intent", "disclose.delivered"), entries.map { it.action })
        assertEquals(listOf(page), subjectsOf(entries[0]))
        assertEquals(listOf(lastRow.copy(paths = setOf("patient.name", "patient.ssn"))), subjectsOf(entries[1]))
        assertEquals(listOf(listOf(page), listOf(page)), entries.drop(2).map { subjectsOf(it) })
        assertEquals("1-2", entries[0].payload?.array("subjects")?.items?.single()?.reqObj?.string("rows"))
    }

    @Test
    fun `one row's value of a batch is changed, and the old value still leads to the row`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321"))
        heldEntries()
        val field = FieldRef(batch.id, "patient.ssn")

        audit.changeValue(actor, field, "900-00-0001", row = 1)
        assertThrows(IllegalArgumentException::class.java) { audit.changeValue(actor, field, "900-00-0002", row = 2) }

        val entry = heldEntries().single()
        assertEquals(EventType.VALUE_CHANGED, entry.eventType)
        assertEquals(listOf(DataSubject(batch.id, setOf("patient.ssn"), RowSet.of(1))), subjectsOf(entry))
        val old = matches(keys, "900-65-4321").single()
        assertEquals(listOf(1, false), listOf(old.row, old.heldUntil == null))
        val new = matches(keys, "900-00-0001").single()
        assertEquals(listOf(1, true), listOf(new.row, new.heldUntil == null))
        assertEquals(listOf<Instant?>(null), matches(keys, "900-12-3456").map { it.heldUntil })
        assertEquals(emptyList<FingerprintMatch>(), matches(keys, "900-00-0002"))
    }

    @Test
    fun `a value removed from some rows ends there only, and the field ends once no row has it`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321", "900-11-2222"))
        heldEntries()
        val field = FieldRef(batch.id, "patient.ssn")

        audit.removeValue(actor, field, rows = RowSet.of(0, 1))
        audit.access(actor, listOf(DataSubject(batch.id, rows = RowSet.of(0))))
        audit.access(actor, listOf(DataSubject(batch.id, rows = RowSet.range(1, 2))))
        assertThrows(IllegalArgumentException::class.java) { audit.changeValue(actor, field, "900-00-0001", row = 0) }
        assertThrows(IllegalArgumentException::class.java) { audit.removeValue(actor, field, rows = RowSet.of(1)) }

        val entries = heldEntries()
        assertEquals(listOf("remove-value", "access", "access"), entries.map { it.action })
        assertEquals(listOf(DataSubject(batch.id, setOf("patient.ssn"), RowSet.of(0, 1))), subjectsOf(entries[0]))
        assertEquals(listOf(setOf("patient.name")), subjectsOf(entries[1]).map { it.paths })
        assertEquals(listOf(setOf("patient.name", "patient.ssn")), subjectsOf(entries[2]).map { it.paths })
        assertEquals(listOf(internal.id, restricted.id).map { it.toString() }, entries.drop(1).map { levelIdOf(it) })
        val held = listOf("900-12-3456", "900-65-4321", "900-11-2222").map { matches(keys, it).single() }
        assertEquals(listOf(false, false, true), held.map { it.heldUntil == null })

        audit.removeValue(actor, field, rows = RowSet.of(2))
        audit.access(actor, listOf(DataSubject(batch.id)))

        assertEquals(setOf("patient.name"), subjectsOf(heldEntries().last()).single().paths)
        assertThrows(IllegalArgumentException::class.java) { audit.removeValue(actor, field) }
    }

    @Test
    fun `a derivation can be made from a batch and cannot add fields to one`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321"))
        heldEntries()
        val scope = run.ref("run-1")
        val edges = listOf(LineageEdge("patients.count", FieldRef(batch.id, "patient.ssn"), "count"))
        val outputs = ClassifiedData(listOf(FieldClassification("patients.count", birthYear.id, reviewer)))

        assertThrows(IllegalArgumentException::class.java) {
            audit.derive(actor, scope, edges, outputs, into = batch.id)
        }
        assertEquals(emptyList<AuditEntry>(), heldEntries())
        assertEquals(setOf("patient.name", "patient.ssn"), handle.transaction { TrackedData.pathsOf(batch.id) })

        val summary = audit.derive(actor, scope, edges, outputs)

        assertEquals(1, summary.rowCount)
        val links = handle.transaction { DataLineage.findDerivedFrom(listOf(batch.id)) }
        assertEquals(listOf(summary.id to "count"), links.map { it.outputRecordId to it.transform })
        assertEquals(EventType.DERIVED, heldEntries().single().eventType)
    }

    /** A copy of the SSN field of [from] with [rowCount] rows, lined up with it as [map] says. */
    private fun ssnCopy(from: DataRecord, rowCount: Int, map: RowMap): DataRecord {
        val edges = listOf(LineageEdge("patient.ssn", FieldRef(from.id, "patient.ssn"), "copy"))
        val outputs = ClassifiedData(listOf(FieldClassification("patient.ssn", ssn.id, reviewer)))
        return audit.deriveBatch(actor, run.ref("run-1"), edges, outputs, rowCount, mapOf(from.id to map))
    }

    private fun linksFrom(record: DataRecord): List<RecordLink> {
        return handle.transaction { TrackedData.findLinks(setOf(record.id), 100).links }
    }

    @Test
    fun `a filtered batch is linked to the rows it kept, and its entry holds the digest of the link`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321", "900-11-2222", "900-33-4444", "900-55-6666"))
        heldEntries()

        val filtered = ssnCopy(batch, 3, RowMap.Filter(listOf(true, false, true, true, false)))
        val entry = heldEntries().single()

        val map = handle.transaction { TrackedData.findRowMaps(filtered.id, batch.id) }.single()
        assertEquals(3, filtered.rowCount)
        assertEquals(listOf(0, 2, 3), (0..2).map { map.inputRowOf(it) })
        assertEquals(emptyList<Int>(), map.outputRowsOf(1))
        val link = linksFrom(batch).single()
        assertEquals(listOf(filtered.id, batch.id), listOf(link.recordId, link.fromRecordId))
        assertEquals(RecordLinkKind.FILTERED, link.kind)
        assertEquals(setOf("copy"), link.transforms)
        assertEquals(true, link.isCertain)
        assertEquals(EventType.DERIVED, entry.eventType)
        assertEquals(3L, entry.payload?.long("rowCount"))
        val stored = handle.transaction { TrackedData.findLinkDigests(filtered.id) }
        assertEquals(1, stored.size)
        assertEquals(stored, TrackedData.linkDigests(entry.payload))
        assertEquals(setOf(batch.id), matchingRecordIds(keys, "900-11-2222"))
    }

    @Test
    fun `a join is linked to its rows in both inputs, and a map changed afterward no longer matches the entry`() {
        val orders = patientBatch(listOf("900-12-3456", "900-65-4321"))
        val visits = patientBatch(listOf("900-12-3456"))
        heldEntries()
        val edges = listOf(
            LineageEdge("joined.ssn", FieldRef(orders.id, "patient.ssn"), "copy"),
            LineageEdge("joined.name", FieldRef(visits.id, "patient.name"), "copy"),
        )
        val outputs = ClassifiedData(
            listOf(
                FieldClassification("joined.ssn", ssn.id, reviewer),
                FieldClassification("joined.name", name.id, reviewer),
            ),
        )
        val maps = mapOf(orders.id to RowMap.Parents(listOf(0, 0, 1)), visits.id to RowMap.Parents(listOf(0, 0, null)))

        val joined = audit.deriveBatch(actor, run.ref("run-1"), edges, outputs, 3, maps)
        val recorded = TrackedData.linkDigests(heldEntries().single().payload)

        val fromOrders = handle.transaction { TrackedData.findRowMaps(joined.id, orders.id) }.single()
        val fromVisits = handle.transaction { TrackedData.findRowMaps(joined.id, visits.id) }.single()
        assertEquals(listOf(0, 1), fromOrders.outputRowsOf(0))
        assertEquals(listOf(0, 0, null), (0..2).map { fromVisits.inputRowOf(it) })
        assertEquals(recorded, handle.transaction { TrackedData.findLinkDigests(joined.id) })

        handle.transaction {
            RecordLinks.update({ RecordLinks.inputRecordId eq visits.id }) {
                it[map] = RowMap.Parents(listOf(0, 0, 0)).pack()
            }
        }
        val changed = handle.transaction { TrackedData.findLinkDigests(joined.id) }
        assertEquals(1, recorded.intersect(changed).size)
    }

    @Test
    fun `rows combined into one are only possibly linked, whether or not the caller says so`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321"))
        val scope = run.ref("run-1")
        val edges = listOf(LineageEdge("patients.count", FieldRef(batch.id, "patient.ssn"), "count"))
        val outputs = ClassifiedData(listOf(FieldClassification("patients.count", birthYear.id, reviewer)))

        val stated = audit.deriveBatch(actor, scope, edges, outputs, 1, mapOf(batch.id to RowMap.Combined))
        val unstated = audit.derive(actor, scope, edges, outputs)

        val links = linksFrom(batch)
        assertEquals(setOf(stated.id, unstated.id), links.map { it.recordId }.toSet())
        assertEquals(listOf(RecordLinkKind.COMBINED, RecordLinkKind.COMBINED), links.map { it.kind })
        assertEquals(listOf(false, false), links.map { it.isCertain })
    }

    @Test
    fun `a derivation between two records of one row is linked row for row, once`() {
        val record = patient("900-12-3456")
        val scope = run.ref("run-1")
        val outputs = ClassifiedData(listOf(FieldClassification("patient.year", birthYear.id, reviewer)))
        val edges = listOf(LineageEdge("patient.year", FieldRef(record.id, "patient.dob"), "birth-year"))

        val copy = audit.derive(actor, scope, edges, outputs)
        val again = ClassifiedData(listOf(FieldClassification("patient.decade", birthYear.id, reviewer)))
        val more = listOf(LineageEdge("patient.decade", FieldRef(record.id, "patient.dob"), "decade"))
        audit.derive(actor, scope, more, again, into = copy.id)

        val link = linksFrom(record).single()
        assertEquals(RecordLinkKind.SAME_ROWS, link.kind)
        assertEquals(setOf("birth-year", "decade"), link.transforms)
        assertEquals(1, handle.transaction { TrackedData.findRowMaps(copy.id, record.id) }.size)
    }

    @Test
    fun `fields are added to a batch row for row, with one value for each of its rows`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321"))
        heldEntries()
        val scope = run.ref("run-1")
        val edges = listOf(LineageEdge("patient.initial", FieldRef(batch.id, "patient.name"), "initial"))
        val outputs = ClassifiedData(listOf(FieldClassification("patient.initial", birthYear.id, reviewer)))

        assertThrows(IllegalArgumentException::class.java) {
            audit.deriveBatch(actor, scope, edges, outputs, 3, emptyMap(), into = batch.id)
        }
        val into = audit.deriveBatch(actor, scope, edges, outputs, 2, emptyMap(), into = batch.id)

        assertEquals(batch.id, into.id)
        val paths = setOf("patient.name", "patient.ssn", "patient.initial")
        assertEquals(paths, handle.transaction { TrackedData.pathsOf(batch.id) })
        assertEquals(emptyList<RecordLink>(), linksFrom(batch))
        assertEquals(1, heldEntries().size)
    }

    @Test
    fun `a derivation whose row map is missing or does not fit is refused and leaves nothing`() {
        val batch = patientBatch(listOf("900-12-3456", "900-65-4321", "900-11-2222"))
        val other = patientBatch(listOf("900-33-4444"))
        heldEntries()
        val before = recordCount()
        val edges = listOf(LineageEdge("patient.ssn", FieldRef(batch.id, "patient.ssn"), "copy"))
        val outputs = ClassifiedData(listOf(FieldClassification("patient.ssn", ssn.id, reviewer)))
        val scope = run.ref("run-1")
        val unfit = listOf(
            emptyMap(),
            mapOf(batch.id to RowMap.SameRows),
            mapOf(batch.id to RowMap.Filter(listOf(true, true))),
            mapOf(batch.id to RowMap.Parents(listOf(0, 3))),
            mapOf(batch.id to RowMap.Filter(listOf(true, true, false)), other.id to RowMap.Combined),
        )

        for (maps in unfit) {
            assertThrows(IllegalArgumentException::class.java) {
                audit.deriveBatch(actor, scope, edges, outputs, 2, maps)
            }
        }

        assertEquals(before, recordCount())
        assertEquals(emptyList<AuditEntry>(), heldEntries())
        assertEquals(emptyList<RecordLink>(), linksFrom(batch))
    }
}
