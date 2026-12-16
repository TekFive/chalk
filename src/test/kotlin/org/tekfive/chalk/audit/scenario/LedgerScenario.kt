package org.tekfive.chalk.audit.scenario

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.resource.ResourceType
import org.tekfive.chalk.resource.ResourceRef
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.prf.PredefinedPrfParameters
import com.google.crypto.tink.prf.PrfConfig
import com.google.crypto.tink.prf.PrfSet
import com.zaxxer.hikari.HikariConfig
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFixtures
import org.tekfive.chalk.audit.AuditRelay
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.MemoryAuditStage
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.change.ChangeAuditSchema
import org.tekfive.chalk.audit.data.DataAudit
import org.tekfive.chalk.audit.data.DataAuditIndex
import org.tekfive.chalk.audit.data.DataAuditSchema
import org.tekfive.chalk.audit.data.DataRecord
import org.tekfive.chalk.audit.data.DataSubject
import org.tekfive.chalk.audit.data.FieldRef
import org.tekfive.chalk.audit.data.Fingerprinter
import org.tekfive.chalk.audit.data.LineageEdge
import org.tekfive.chalk.audit.data.ReferenceCipher
import org.tekfive.chalk.audit.search.AuditSearch
import org.tekfive.chalk.audit.search.FoundEntry
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.CounterpartyRating
import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.SensitivityFilter
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.tekfive.keep.db.DatabaseHandle
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class ScenarioClock(var now: Instant) : Clock() {
    override fun instant(): Instant {
        return now
    }

    override fun getZone(): ZoneId {
        return ZoneOffset.UTC
    }

    override fun withZone(zone: ZoneId): Clock {
        return this
    }
}

/** Keeps the JSON of every entry held, and can be made to lose the entries of chosen actions. */
class ObservedStage(private val delegate: AuditStage) : AuditStage by delegate {
    val heldJson = mutableListOf<String>()
    var lostActions = emptySet<String>()

    override fun hold(entry: AuditEntry, state: StagedState) {
        if (entry.action in lostActions) {
            error("synthetic stage failure")
        }
        heldJson.add(entry.toJsonObject().toJsonString())
        delegate.hold(entry, state)
    }
}

/**
 * The shared fixture of the ledger verification scenarios: the definitions, the three records, and the baseline
 * timeline of one day. Every value is made up. Each test starts from the timeline already relayed to the chains.
 */
abstract class LedgerScenario {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    protected val schema = "ledger_scenario_" + UUID.randomUUID().toString().replace("-", "")
    private val day = Instant.parse("2026-03-02T00:00:00Z")
    protected val clock = ScenarioClock(day)

    private val service = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0010"), "Service")
    private val runType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0011"), "Workflow run")
    private val sourceType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0012"), "Source system")
    private val counterpartyType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0013"), "Counterparty")
    protected val admin1 = AuditFixtures.user.ref("admin-1")
    protected val admin2 = AuditFixtures.user.ref("admin-2")
    protected val clinician1 = AuditFixtures.user.ref("clinician-1")
    protected val clinician2 = AuditFixtures.user.ref("clinician-2")
    protected val investigator = AuditFixtures.user.ref("investigator-1")
    protected val workflow = service.ref("svc-workflow")
    protected val run100 = runType.ref("R-100")
    protected val run101 = runType.ref("R-101")
    protected val run200 = runType.ref("R-200")
    protected val ehr = sourceType.ref("EHR-A")
    protected val registry = sourceType.ref("Registry-B")
    protected val billing = counterpartyType.ref("billing")
    protected val research = counterpartyType.ref("research")
    protected val summarizer = counterpartyType.ref("summarizer-model")
    protected val dashboard = counterpartyType.ref("dashboard")
    protected val reviewer = ClassificationSource.Manual("synthetic-reviewer", day)

    protected lateinit var handle: DatabaseHandle
    protected lateinit var stage: ObservedStage
    protected lateinit var keys: KeysetHandle
    protected lateinit var audit: DataAudit
    protected lateinit var search: AuditSearch
    protected lateinit var changeChain: AuditChain
    protected lateinit var dataChain: AuditChain
    protected lateinit var index: DataAuditIndex
    private lateinit var relay: AuditRelay

    protected lateinit var ssn: DataType
    protected lateinit var mrn: DataType
    protected lateinit var name: DataType
    protected lateinit var birthdate: DataType
    protected lateinit var diagnosis: DataType
    protected lateinit var birthYear: DataType
    protected lateinit var cui: DataLabel
    protected lateinit var internal: SensitivityLevel
    protected lateinit var sensitive: SensitivityLevel
    protected lateinit var restricted: SensitivityLevel
    protected lateinit var researchRating: CounterpartyRating
    protected lateinit var dashboardRating: CounterpartyRating

    protected lateinit var g1: DataRecord
    protected lateinit var g2: DataRecord
    protected lateinit var g3: DataRecord

    /** The policy version after the definitions were created and before any later change. */
    protected var definedVersion = 0L

    @BeforeEach
    fun buildBaseline() {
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

        stage = ObservedStage(MemoryAuditStage())
        val aead = AuditFixtures.newAead()
        changeChain = AuditChain(ChangeAudit.CHAIN, handle, aead)
        dataChain = AuditChain(DataAudit.CHAIN, handle, aead)
        changeChain.install()
        dataChain.install()
        index = DataAuditIndex(handle)
        relay = AuditRelay(stage, listOf(changeChain, dataChain)) { entry, sequence -> index.index(entry, sequence) }

        PrfConfig.register()
        keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        val references = ReferenceCipher(AuditFixtures.newAead())
        audit = DataAudit(stage, handle, fingerprinter(keys), references, { policy() }, clock)
        search = AuditSearch(changeChain, dataChain, stage, handle, fingerprinter(keys), clock)
        ChangeAudit.start(stage, clock)

        at("08:00")
        define()
        definedVersion = policy().version
        runTimeline()
        relay()
    }

    @AfterEach
    fun cleanup() {
        ChangeAudit.stop()
        if (::handle.isInitialized) {
            handle.close()
        }
        adminSql("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    private fun define() {
        handle.transaction {
            ssn = dataType("SSN", NormalizationRule.DIGITS, searchable = true)
            mrn = dataType("MRN", NormalizationRule.IDENTIFIER_FOLD, searchable = true)
            name = dataType("Name", NormalizationRule.NAME_FOLD)
            birthdate = dataType("Birthdate", NormalizationRule.ISO_DATE)
            diagnosis = dataType("Diagnosis", NormalizationRule.CODE_FOLD)
            birthYear = dataType("Birth year", NormalizationRule.EXACT)
            cui = DataLabel.create(DataLabel("CUI", "Applied to a whole document or record"), admin1)
            internal = level("Internal", 0, AuditFailureMode.PROCEED, fallback = true)
            sensitive = level(
                "Sensitive",
                1,
                AuditFailureMode.BLOCK,
                filter = SensitivityFilter.any(
                    SensitivityFilter.allDataTypes(name.id, birthdate.id),
                    SensitivityFilter.dataType(diagnosis.id),
                ),
            )
            restricted = level(
                "Restricted",
                2,
                AuditFailureMode.BLOCK,
                filter = SensitivityFilter.any(
                    SensitivityFilter.dataType(ssn.id),
                    SensitivityFilter.all(
                        SensitivityFilter.dataType(mrn.id),
                        SensitivityFilter.label(cui.id),
                    ),
                ),
            )
            rate(billing, restricted)
            researchRating = rate(research, sensitive)
            rate(summarizer, sensitive)
            dashboardRating = rate(dashboard, internal)
        }
    }

    private fun dataType(name: String, rule: NormalizationRule, searchable: Boolean = false): DataType {
        return DataType.create(DataType(name, null, searchable, rule), admin1)
    }

    private fun level(
        name: String,
        rank: Int,
        mode: AuditFailureMode,
        fallback: Boolean = false,
        filter: SensitivityFilter? = null,
    ): SensitivityLevel {
        val level = SensitivityLevel(name, null, rank, mode, 30, fallback, "#FDE68A", "#78350F", filter = filter)
        return SensitivityLevel.create(level, admin1)
    }

    private fun rate(counterparty: ResourceRef, level: SensitivityLevel): CounterpartyRating {
        return CounterpartyRating.create(CounterpartyRating(counterparty.typeId, counterparty.id, level.id), admin1)
    }

    private fun runTimeline() {
        at("09:00")
        g1 = enter(ehr, "000-00-0001", "M-1001", "Test Patient One", "1980-01-15", "D-TEST-1")
        at("09:01")
        g2 = enter(registry, "000000001", null, "Test Patient One", "1980-01-15", null)
        at("09:02")
        g3 = enter(ehr, "000-00-0002", "M-1002", "Test Patient Two", "1975-06-30", "D-TEST-2")
        at("09:05")
        audit.acquire(workflow, run100, listOf(DataSubject(g1.id)), run100)
        at("09:06")
        val made = ClassifiedData(listOf(FieldClassification("birthYear", birthYear.id, reviewer)))
        val edge = LineageEdge("birthYear", FieldRef(g1.id, "birthdate"), "year-of")
        audit.derive(workflow, run100, listOf(edge), made, into = g1.id)
        at("09:07")
        send(g1, billing, run100, "ssn", "mrn", "name")
        at("09:08")
        send(g1, research, run100, "birthYear", "diagnosis")
        at("09:09")
        send(g1, summarizer, run100, "name", "diagnosis")
        at("09:10")
        audit.release(workflow, run100, listOf(DataSubject(g1.id)), run100)
        at("09:20")
        audit.access(clinician1, fields(g1, "name", "birthdate"))
        at("09:30")
        deniedViewInARolledBackRequest()
        at("09:40")
        try {
            send(g1, dashboard, run101, "name", "birthdate")
        } catch (_: RuntimeException) {
            // The refusal is the event under test, so the timeline goes on.
        }
        at("10:00")
        handle.transaction {
            researchRating.levelId = internal.id
            CounterpartyRating.update(researchRating, admin2)
        }
    }

    private fun deniedViewInARolledBackRequest() {
        try {
            handle.transaction {
                audit.access(
                    clinician2,
                    fields(g1, "ssn"),
                    decision = AuditDecision.DENIED,
                    reasonCode = "insufficient-clearance",
                )
                error("the request failed")
            }
        } catch (_: IllegalStateException) {
            // The request's own transaction rolled back.
        }
    }

    protected fun enter(
        source: ResourceRef,
        ssnValue: String?,
        mrnValue: String?,
        nameValue: String?,
        birthdateValue: String?,
        diagnosisValue: String?,
    ): DataRecord {
        val given = listOf(
            Triple("ssn", ssn, ssnValue),
            Triple("mrn", mrn, mrnValue),
            Triple("name", name, nameValue),
            Triple("birthdate", birthdate, birthdateValue),
            Triple("diagnosis", diagnosis, diagnosisValue),
        )
        val statements = mutableListOf<FieldClassification>()
        val values = mutableMapOf<String, String>()
        for ((path, dataType, value) in given) {
            if (value != null) {
                statements.add(FieldClassification(path, dataType.id, reviewer))
                values[path] = value
            }
        }
        return audit.bringIn(workflow, source, ClassifiedData(statements), values)
    }

    protected fun fields(record: DataRecord, vararg paths: String): List<DataSubject> {
        return listOf(DataSubject(record.id, paths.toSet()))
    }

    protected fun send(record: DataRecord, counterparty: ResourceRef, context: ResourceRef, vararg paths: String) {
        audit.disclose(workflow, counterparty, fields(record, *paths), context) {}
    }

    /** Moves the clock to a time of the scenario's day, such as `09:05`. */
    protected fun at(time: String) {
        clock.now = Instant.parse("2026-03-02T$time:00Z")
    }

    protected fun time(time: String): Instant {
        return Instant.parse("2026-03-02T$time:00Z")
    }

    protected fun relay() {
        relay.run()
    }

    protected fun policy(): SensitivityPolicy {
        return handle.transaction { SensitivityPolicy.load() }
    }

    protected fun fingerprinter(keyset: KeysetHandle): Fingerprinter {
        return Fingerprinter(keyset.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java))
    }

    protected fun actions(entries: List<FoundEntry>): List<String> {
        return entries.map { it.entry.action }
    }

    protected fun times(entries: List<FoundEntry>): List<Instant> {
        return entries.map { it.entry.occurredAt }
    }

    protected fun levelOf(entry: AuditEntry): String? {
        return entry.payload?.string("levelId")
    }

    protected fun adminSql(sql: String) {
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    /** Every row of every table in the scenario's schema as text, to check what is and is not stored. */
    protected fun everyStoredRow(): String {
        val text = StringBuilder()
        DriverManager.getConnection(url, user, password).use { connection ->
            val tables = mutableListOf<String>()
            connection.createStatement().use { statement ->
                val rows = statement.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname = '$schema'")
                while (rows.next()) {
                    tables.add(rows.getString(1))
                }
            }
            connection.createStatement().use { statement ->
                for (table in tables) {
                    val rows = statement.executeQuery("SELECT row_to_json(t)::text FROM $schema.\"$table\" t")
                    while (rows.next()) {
                        text.append(rows.getString(1)).append('\n')
                    }
                }
            }
        }
        return text.toString()
    }
}
