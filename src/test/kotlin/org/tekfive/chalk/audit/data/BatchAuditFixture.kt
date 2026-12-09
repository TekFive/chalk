package org.tekfive.chalk.audit.data

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.prf.PredefinedPrfParameters
import com.google.crypto.tink.prf.PrfConfig
import com.google.crypto.tink.prf.PrfSet
import com.zaxxer.hikari.HikariConfig
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditFixtures
import org.tekfive.chalk.audit.AuditPruner
import org.tekfive.chalk.audit.AuditRelay
import org.tekfive.chalk.audit.MemoryAuditStage
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.change.ChangeAuditSchema
import org.tekfive.chalk.audit.scenario.ScenarioClock
import org.tekfive.chalk.audit.search.AuditSearch
import org.tekfive.chalk.audit.search.SubjectReferences
import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.tekfive.chalk.resource.ResourceType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.tekfive.keep.db.DatabaseHandle
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * A data audit with its chains, relay, index, search, and both pruners, for tests that bring in batches of
 * synthetic patients. Data is handled at one level whose entries are kept for 30 days.
 */
abstract class BatchAuditFixture {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "batch_audit_test_" + UUID.randomUUID().toString().replace("-", "")
    protected val clerk = AuditFixtures.user.ref("synthetic-clerk")
    protected val operator = AuditFixtures.user.ref("synthetic-operator")
    protected val investigator = AuditFixtures.user.ref("synthetic-investigator")
    private val admin = AuditFixtures.user.ref("synthetic-admin")
    private val importType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0004"), "Import")
    protected val runType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0003"), "Workflow run")
    protected val patientKind = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0006"), "Patient")
    private val systemType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0007"), "Source system")
    protected val byRecordNumber = SubjectDefinition("patient.mrn", patientKind, systemType.ref("synthetic-ehr"), true)
    protected val start = Instant.parse("2027-01-15T08:00:00Z")
    protected val clock = ScenarioClock(start)
    protected val reviewer = ClassificationSource.Manual("synthetic-reviewer", start)
    protected lateinit var handle: DatabaseHandle
    protected lateinit var audit: DataAudit
    protected lateinit var search: AuditSearch
    protected lateinit var references: SubjectReferences
    protected lateinit var relay: AuditRelay
    protected lateinit var entries: AuditPruner
    protected lateinit var records: RecordPruner
    protected lateinit var dataChain: AuditChain
    protected lateinit var ssn: DataType
    protected lateinit var mrn: DataType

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
        val stage = MemoryAuditStage()
        ChangeAudit.start(stage, clock)
        handle.transaction {
            ssn = DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), admin)
            val number = DataType("MRN", null, searchable = false, NormalizationRule.EXACT, subjectReference = true)
            mrn = DataType.create(number, admin)
            val mode = AuditFailureMode.BLOCK
            val keptFor30Days = SensitivityLevel("Restricted", null, 0, mode, 30, true, "#FDE68A", "#78350F")
            SensitivityLevel.create(keptFor30Days, admin)
        }

        PrfConfig.register()
        val keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        val fingerprinter = Fingerprinter(keys.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java))
        val cipher = ReferenceCipher(AuditFixtures.newAead())
        val policy = { handle.transaction { SensitivityPolicy.load() } }
        audit = DataAudit(stage, handle, fingerprinter, cipher, policy, clock)

        val aead = AuditFixtures.newAead()
        val changeChain = AuditChain(ChangeAudit.CHAIN, handle, aead)
        dataChain = AuditChain(DataAudit.CHAIN, handle, aead)
        changeChain.install()
        dataChain.install()
        val index = DataAuditIndex(handle)
        relay = AuditRelay(stage, listOf(changeChain, dataChain)) { entry, sequence -> index.index(entry, sequence) }
        search = AuditSearch(changeChain, dataChain, stage, handle, fingerprinter, clock)
        references = SubjectReferences(stage, handle, fingerprinter, cipher, clock)
        entries = AuditPruner(dataChain, stage, clock) { index.forget(it) }
        records = RecordPruner(stage, handle, clock)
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

    protected fun day(number: Long): Instant {
        return start.plus(Duration.ofDays(number))
    }

    /** Rows of patients, each a record number and a Social Security number, with a subject for each row. */
    protected fun patientRows(rows: List<Pair<String, String>>): DataRecord {
        val classified = ClassifiedData(
            listOf(
                FieldClassification("patient.mrn", mrn.id, reviewer),
                FieldClassification("patient.ssn", ssn.id, reviewer),
            ),
        )
        val values = mapOf("patient.mrn" to rows.map { it.first }, "patient.ssn" to rows.map { it.second })
        val source = importType.ref("import-1")
        return audit.bringInBatch(clerk, source, classified, rows.size, values, subject = byRecordNumber)
    }

    protected fun subjectNumbers(vararg recordNumbers: String): List<Long?> {
        val found = references.find(investigator, patientKind, byRecordNumber.system, mrn, recordNumbers.toList())
        return recordNumbers.map { found[it] }
    }
}
