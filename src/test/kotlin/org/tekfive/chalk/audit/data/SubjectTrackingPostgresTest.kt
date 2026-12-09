package org.tekfive.chalk.audit.data

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.resource.ResourceType
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.prf.PredefinedPrfParameters
import com.google.crypto.tink.prf.PrfConfig
import com.google.crypto.tink.prf.PrfSet
import com.zaxxer.hikari.HikariConfig
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFixtures
import org.tekfive.chalk.audit.FileAuditStage
import org.tekfive.chalk.audit.MemoryAuditStage
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.change.ChangeAuditSchema
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.tekfive.keep.db.DatabaseHandle
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/** One row of synthetic patient data: its record number in the source system and its Social Security number. */
private class PatientRow(val mrn: String?, val ssn: String?)

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class SubjectTrackingPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "subject_test_" + UUID.randomUUID().toString().replace("-", "")
    private val actor = AuditFixtures.user.ref("synthetic-clerk")
    private val admin = AuditFixtures.user.ref("synthetic-admin")
    private val importType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0004"), "Import")
    private val patientKind = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0006"), "Patient")
    private val systemType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0007"), "Source system")
    private val ehr = systemType.ref("synthetic-ehr")
    private val lab = systemType.ref("synthetic-lab")
    private val reviewer = ClassificationSource.Manual("synthetic-reviewer", Instant.ofEpochMilli(1_800_000_000_000))
    private lateinit var handle: DatabaseHandle
    private lateinit var stage: FileAuditStage
    private lateinit var keys: KeysetHandle
    private lateinit var references: ReferenceCipher
    private lateinit var audit: DataAudit
    private lateinit var mrn: DataType
    private lateinit var ssn: DataType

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
            val number = DataType("MRN", null, searchable = false, NormalizationRule.EXACT, subjectReference = true)
            mrn = DataType.create(number, admin)
            ssn = DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), admin)
            val level = SensitivityLevel("Public", null, 0, AuditFailureMode.PROCEED, null, true, "#FDE68A", "#78350F")
            SensitivityLevel.create(level, admin)
        }
        PrfConfig.register()
        keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        stage = FileAuditStage(directory, AuditFixtures.newAead())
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

    private fun newAudit(keyset: KeysetHandle): DataAudit {
        val prfSet = keyset.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java)
        val policy = { handle.transaction { SensitivityPolicy.load() } }
        return DataAudit(stage, handle, Fingerprinter(prfSet), references, policy)
    }

    private fun bringIn(
        rows: List<PatientRow>,
        isRequired: Boolean = false,
        path: String = "patient.mrn",
    ): DataRecord {
        val classified = ClassifiedData(
            listOf(
                FieldClassification("patient.mrn", mrn.id, reviewer),
                FieldClassification("patient.ssn", ssn.id, reviewer),
            ),
        )
        val values = mapOf("patient.mrn" to rows.map { it.mrn }, "patient.ssn" to rows.map { it.ssn })
        val definition = SubjectDefinition(path, patientKind, ehr, isRequired)
        val source = importType.ref("import-1")
        return audit.bringInBatch(actor, source, classified, rows.size, values, subject = definition)
    }

    private fun heldEntries(): List<AuditEntry> {
        val entries = mutableListOf<AuditEntry>()
        stage.drain { entries.add(it) }
        return entries
    }

    private fun subjectsOf(record: DataRecord): List<Long?>? {
        return handle.transaction { RecordSubjects.find(record.id) }
    }

    private fun counts(): List<Long> {
        return handle.transaction {
            val records = DataRecord.findAll().size.toLong()
            listOf(records, SubjectDictionary.selectAll().count(), SubjectValues.selectAll().count())
        }
    }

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
    fun `a subject and its values are stored once however often its data arrives`() {
        val first = bringIn(listOf(PatientRow("MR-1001", "900-12-3456"), PatientRow("MR-1002", "900-65-4321")))
        val again = listOf(PatientRow("MR-1002", "900-65-4321"), PatientRow("MR-1001", "900-12-3456"))
        val second = bringIn(again + PatientRow("MR-1003", null))

        val firstRows = checkNotNull(subjectsOf(first))
        val secondRows = checkNotNull(subjectsOf(second))

        assertEquals(listOf(2L, 3L, 2L), counts())
        assertEquals(listOf(firstRows[1], firstRows[0]), secondRows.take(2))
        assertEquals(3, (firstRows + secondRows).toSet().size)
        assertEquals(0L, handle.transaction { DataFingerprints.selectAll().count() })
    }

    @Test
    fun `a reference is kept encrypted, opens again with its key, and appears nowhere readable`() {
        val record = bringIn(listOf(PatientRow("MR-1001", "900-12-3456"), PatientRow("MR-1002", "900-65-4321")))
        val entry = heldEntries().single()

        val rows = checkNotNull(subjectsOf(record)).map { checkNotNull(it) }
        val opened = handle.transaction { SubjectDictionary.readReferences(rows, references).map { it.reference } }
        val stored = "${trackingTableText()}${entry.toJsonObject()}"

        assertEquals(listOf("MR-1001", "MR-1002"), opened)
        assertFalse(stored.contains("MR-1001") || stored.contains("MR-1002"))
        assertFalse(stored.contains("900123456") || stored.contains("900-12-3456"))
        val otherKey = ReferenceCipher(AuditFixtures.newAead())
        assertThrows(Exception::class.java) {
            handle.transaction { SubjectDictionary.readReferences(rows.take(1), otherKey) }
        }
    }

    @Test
    fun `the same reference from another system is another subject`() {
        val classified = ClassifiedData(listOf(FieldClassification("patient.mrn", mrn.id, reviewer)))
        val values = mapOf("patient.mrn" to "MR-1001")
        val source = importType.ref("import-1")

        val fromEhr = audit.bringIn(
            actor,
            source,
            classified,
            values,
            subject = SubjectDefinition("patient.mrn", patientKind, ehr, isRequired = true),
        )
        val fromLab = audit.bringIn(
            actor,
            source,
            classified,
            values,
            subject = SubjectDefinition("patient.mrn", patientKind, lab, isRequired = true),
        )

        assertNotEquals(subjectsOf(fromEhr), subjectsOf(fromLab))
        assertEquals(2L, counts()[1])
    }

    @Test
    fun `a row with no reference is brought in with no subject and keeps a fingerprint of its own`() {
        val without = listOf(PatientRow(null, "900-65-4321"), PatientRow("  ", "900-11-2222"))
        val rows = listOf(PatientRow("MR-1001", "900-12-3456")) + without

        val record = bringIn(rows)
        val entry = heldEntries().single()

        val subjects = checkNotNull(subjectsOf(record))
        assertEquals(listOf(true, false, false), subjects.map { it != null })
        assertEquals(2L, entry.payload?.obj("subjectReference")?.long("rowsWithout"))
        assertEquals(listOf(1L, 1L, 1L), counts())
        val ownRows = handle.transaction { DataFingerprints.selectAll().map { it[DataFingerprints.rowPosition] } }
        assertEquals(listOf(1, 2), ownRows.sorted())
    }

    @Test
    fun `data with a row that lacks a required reference is refused and leaves nothing`() {
        bringIn(listOf(PatientRow("MR-1001", "900-12-3456")), isRequired = true)
        heldEntries()
        val before = counts()

        val refused = assertThrows(SubjectMissingException::class.java) {
            bringIn(listOf(PatientRow("MR-1002", "900-65-4321"), PatientRow(null, "900-11-2222")), isRequired = true)
        }

        assertEquals(1, refused.missingRows)
        assertEquals(before, counts())
        assertEquals(emptyList<AuditEntry>(), heldEntries())
    }

    @Test
    fun `a path whose data type is not marked for subject references cannot be the reference`() {
        assertThrows(IllegalArgumentException::class.java) {
            bringIn(listOf(PatientRow("MR-1001", "900-12-3456")), path = "patient.ssn")
        }

        assertEquals(listOf(0L, 0L, 0L), counts())
    }

    @Test
    fun `the entry names where the reference was found, and its digest shows a row pointed at another subject`() {
        val record = bringIn(listOf(PatientRow("MR-1001", "900-12-3456"), PatientRow("MR-1002", "900-65-4321")))
        val entry = heldEntries().single()
        val definition = checkNotNull(entry.payload?.obj("subjectReference"))
        val recorded = TrackedData.subjectDigest(entry.payload)

        val untouched = handle.transaction { TrackedData.findSubjectDigest(record.id) }
        val rows = checkNotNull(subjectsOf(record))
        handle.transaction {
            RecordSubjects.update({ RecordSubjects.recordId eq record.id }) {
                it[numbers] = PackedNumbers.pack(listOf(rows[1], rows[1]))
            }
        }
        val repointed = handle.transaction { TrackedData.findSubjectDigest(record.id) }

        assertEquals("patient.mrn", definition.string("path"))
        assertEquals(patientKind.id.toString(), definition.string("kindId"))
        assertEquals(ehr.id, definition.obj("system")?.string("id"))
        assertEquals(false, definition.boolean("required"))
        assertEquals(recorded, untouched)
        assertNotEquals(recorded, repointed)
    }

    @Test
    fun `a subject and its values are found again after the fingerprint key is rotated`() {
        bringIn(listOf(PatientRow("MR-1001", "900-12-3456"), PatientRow("MR-1002", "900-65-4321")))
        val before = counts()
        val newKey = KeysetHandle.generateEntryFromParameters(PredefinedPrfParameters.HMAC_SHA256_PRF)
            .withRandomId()
            .makePrimary()
        val rotated = KeysetHandle.newBuilder(keys).addEntry(newKey).build()
        audit = newAudit(rotated)

        bringIn(listOf(PatientRow("MR-1001", "900-12-3456"), PatientRow("MR-1002", "900-65-4321")))

        assertEquals(listOf(before[0] + 1, before[1], before[2]), counts())
    }
}
