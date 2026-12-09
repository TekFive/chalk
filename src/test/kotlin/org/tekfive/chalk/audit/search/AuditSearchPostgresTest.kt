package org.tekfive.chalk.audit.search

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.resource.ResourceType
import org.tekfive.chalk.classification.CounterpartyRating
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
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.FileAuditStage
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.change.ChangeAuditSchema
import org.tekfive.chalk.audit.change.Device
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.data.DataAudit
import org.tekfive.chalk.audit.data.DataAuditIndex
import org.tekfive.chalk.audit.data.DataAuditSchema
import org.tekfive.chalk.audit.data.DataRecord
import org.tekfive.chalk.audit.data.DataSubject
import org.tekfive.chalk.audit.data.RowSet
import org.tekfive.chalk.audit.data.TrackedData
import org.tekfive.chalk.audit.data.RowMap
import org.tekfive.chalk.audit.data.RowMatch
import org.tekfive.chalk.audit.data.FieldRef
import org.tekfive.chalk.audit.data.Fingerprinter
import org.tekfive.chalk.audit.data.LineageEdge
import org.tekfive.chalk.audit.data.ReferenceCipher
import org.tekfive.chalk.audit.data.SubjectDefinition
import org.tekfive.chalk.audit.event.EventAudit
import org.tekfive.chalk.audit.event.EventHandling
import org.tekfive.chalk.audit.event.EventKind
import org.tekfive.chalk.audit.event.Occurrence
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.PolicyVersion
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.tekfive.keep.db.DatabaseHandle
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

private class SettableClock(var now: Instant) : Clock() {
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

private class UnreachableStage(private val delegate: AuditStage) : AuditStage by delegate {
    override fun hold(entry: AuditEntry, state: StagedState) {
        error("synthetic stage failure")
    }
}

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class AuditSearchPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "audit_search_test_" + UUID.randomUUID().toString().replace("-", "")
    private val clerk = AuditFixtures.user.ref("synthetic-clerk")
    private val investigator = AuditFixtures.user.ref("synthetic-investigator")
    private val runType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0003"), "Workflow run")
    private val importType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0004"), "Import")
    private val partnerType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0005"), "Partner")
    private val run = runType.ref("run-1")
    private val patientKind = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0006"), "Patient")
    private val systemType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0007"), "Source system")
    private val byRecordNumber = SubjectDefinition("patient.mrn", patientKind, systemType.ref("synthetic-ehr"), true)
    private val partner = partnerType.ref("partner-1")
    private val start = Instant.ofEpochMilli(1_800_000_000_000)
    private val clock = SettableClock(start)
    private val reviewer = ClassificationSource.Manual("synthetic-reviewer", start)
    private lateinit var handle: DatabaseHandle
    private lateinit var stage: FileAuditStage
    private lateinit var audit: DataAudit
    private lateinit var search: AuditSearch
    private lateinit var references: SubjectReferences
    private lateinit var relay: AuditRelay
    private lateinit var fingerprinter: Fingerprinter
    private lateinit var changeChain: AuditChain
    private lateinit var dataChain: AuditChain
    private val admin = AuditFixtures.user.ref("synthetic-admin")
    private lateinit var name: DataType
    private lateinit var ssn: DataType
    private lateinit var mrn: DataType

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
        stage = FileAuditStage(directory, AuditFixtures.newAead())
        ChangeAudit.start(stage, clock)
        handle.transaction {
            SchemaUtils.create(Device)
            name = DataType.create(DataType("Name", null, searchable = false, NormalizationRule.NAME_FOLD), admin)
            ssn = DataType.create(DataType("SSN", null, searchable = true, NormalizationRule.DIGITS), admin)
            val number = DataType("MRN", null, searchable = false, NormalizationRule.EXACT, subjectReference = true)
            mrn = DataType.create(number, admin)
            val restricted = SensitivityLevel.create(
                SensitivityLevel("Restricted", null, 0, AuditFailureMode.BLOCK, null, true, "#FDE68A", "#78350F"),
                admin,
            )
            CounterpartyRating.create(CounterpartyRating(partner.typeId, partner.id, restricted.id), admin)
        }
        PrfConfig.register()
        val keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        fingerprinter = Fingerprinter(keys.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java))
        val cipher = ReferenceCipher(AuditFixtures.newAead())
        val policy = { handle.transaction { SensitivityPolicy.load() } }
        audit = DataAudit(stage, handle, fingerprinter, cipher, policy, clock)
        references = SubjectReferences(stage, handle, fingerprinter, cipher, clock, maxSubjects = 3)

        val aead = AuditFixtures.newAead()
        changeChain = AuditChain(ChangeAudit.CHAIN, handle, aead)
        dataChain = AuditChain(DataAudit.CHAIN, handle, aead)
        changeChain.install()
        dataChain.install()
        val index = DataAuditIndex(handle)
        relay = AuditRelay(stage, listOf(changeChain, dataChain)) { entry, sequence -> index.index(entry, sequence) }
        search = AuditSearch(changeChain, dataChain, stage, handle, fingerprinter, clock)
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

    private fun patient(ssnValue: String): DataRecord {
        val classified = ClassifiedData(
            listOf(
                FieldClassification("patient.name", name.id, reviewer),
                FieldClassification("patient.ssn", ssn.id, reviewer),
            ),
        )
        val values = mapOf("patient.name" to "Synthetic Patient", "patient.ssn" to ssnValue)
        val record = audit.bringIn(clerk, importType.ref("import-1"), classified, values, context = run)
        audit.acquire(clerk, run, listOf(DataSubject(record.id)), context = run)
        return record
    }

    /** Rows of patients, each a record number and a Social Security number, brought in with a subject for each row. */
    private fun patientRows(rows: List<Pair<String, String>>): DataRecord {
        val classified = ClassifiedData(
            listOf(
                FieldClassification("patient.mrn", mrn.id, reviewer),
                FieldClassification("patient.ssn", ssn.id, reviewer),
            ),
        )
        val values = mapOf("patient.mrn" to rows.map { it.first }, "patient.ssn" to rows.map { it.second })
        val source = importType.ref("import-1")
        return audit.bringInBatch(clerk, source, classified, rows.size, values, context = run, subject = byRecordNumber)
    }

    /** A copy of the Social Security number field of [from], with the rows [map] says. */
    private fun ssnCopy(from: DataRecord, rowCount: Int, map: RowMap): DataRecord {
        val edges = listOf(LineageEdge("patient.ssn", FieldRef(from.id, "patient.ssn"), "copy"))
        val outputs = ClassifiedData(listOf(FieldClassification("patient.ssn", ssn.id, reviewer)))
        return audit.deriveBatch(clerk, run, edges, outputs, rowCount, mapOf(from.id to map))
    }

    private fun actions(result: SearchResult): List<String> {
        return result.entries.map { it.entry.action }
    }

    private fun searchWith(maxResults: Int, maxRecords: Int = 100): AuditSearch {
        val limits = SearchLimits(maxResults, maxRecords, lateSeconds = 60)
        return AuditSearch(changeChain, dataChain, stage, handle, fingerprinter, clock, limits = limits)
    }

    private fun everyPage(search: (SearchNarrowing) -> SearchResult): List<SearchResult> {
        val pages = mutableListOf<SearchResult>()
        var after: SearchPosition? = null
        do {
            val page = search(SearchNarrowing(after = after))
            pages.add(page)
            after = page.next
        } while (after != null)
        return pages
    }

    @Test
    fun `a value leads to every record that held it and everything done with those records`() {
        val first = patient("900-12-3456")
        val second = patient("900 12 3456")
        val other = patient("900-65-4321")
        audit.access(clerk, listOf(DataSubject(first.id, setOf("patient.ssn"))))
        audit.access(clerk, listOf(DataSubject(other.id)))
        audit.disclose(clerk, partner, listOf(DataSubject(second.id))) { }
        relay.run()

        val found = search.byValue(investigator, ssn, "900123456")

        assertEquals(setOf(first.id, second.id), found.recordIds)
        assertEquals(
            listOf("enter", "acquire", "enter", "acquire", "access", "disclose.intent", "disclose.delivered"),
            actions(found.result),
        )
        assertEquals(false, found.result.isTruncated)
        assertEquals(emptySet<UUID>(), search.byValue(investigator, ssn, "900-00-0000").recordIds)
    }

    @Test
    fun `a value in a batch leads to its row and to everything done with the batch`() {
        val classified = ClassifiedData(listOf(FieldClassification("patient.ssn", ssn.id, reviewer)))
        val values = mapOf("patient.ssn" to listOf<String?>("900-65-4321", "900-12-3456", null))
        val batch = audit.bringInBatch(clerk, importType.ref("import-1"), classified, 3, values, context = run)
        audit.disclose(clerk, partner, listOf(DataSubject(batch.id))) { }
        patient("900-00-0000")
        relay.run()

        val found = search.byValue(investigator, ssn, "900 12 3456")

        assertEquals(listOf(batch.id to 1), found.matches.map { it.field.recordId to it.row })
        assertEquals(listOf(3), found.trace.records.map { it.rowCount })
        assertEquals(listOf("enter", "disclose.intent", "disclose.delivered"), actions(found.result))
    }

    @Test
    fun `a search with more entries than one result holds continues from where it stopped`() {
        val record = patient("900-12-3456")
        for (attempt in 0..<5) {
            audit.access(clerk, listOf(DataSubject(record.id)))
        }
        patient("900-65-4321")
        relay.run()
        val paged = searchWith(maxResults = 3)

        val pages = everyPage { paged.byValue(investigator, ssn, "900-12-3456", it).result }

        assertEquals(listOf(3, 3, 1), pages.map { it.entries.size })
        assertEquals(listOf(true, true, false), pages.map { it.isTruncated })
        assertEquals(listOf("enter", "acquire") + List(5) { "access" }, pages.flatMap { actions(it) })
        assertEquals(7, pages.flatMap { it.entries }.map { it.entry.entryId }.toSet().size)
        relay.run()
        val searches = search.byActor(investigator, investigator).entries.map { it.entry }
        assertEquals(listOf(null, 3L, 6L), searches.map { it.payload?.obj("after")?.long(DataAudit.CHAIN) })
    }

    @Test
    fun `narrowing is applied before the limit, so a few sends are found among many views`() {
        val record = patient("900-12-3456")
        for (attempt in 0..<4) {
            audit.access(clerk, listOf(DataSubject(record.id)))
        }
        val whole = listOf(DataSubject(record.id))
        audit.access(clerk, whole, decision = AuditDecision.DENIED, reasonCode = "no-clearance")
        clock.now = start.plusSeconds(60)
        audit.disclose(clerk, partner, listOf(DataSubject(record.id))) { }
        relay.run()
        val paged = searchWith(maxResults = 2)

        val sends = paged.aboutRecord(investigator, record.id, SearchNarrowing(eventTypes = setOf(EventType.DISCLOSED)))
        val refused = paged.aboutRecord(investigator, record.id, SearchNarrowing(decision = AuditDecision.DENIED))
        val later = paged.aboutRecord(investigator, record.id, SearchNarrowing(from = start.plusSeconds(30)))

        assertEquals(listOf("disclose.intent", "disclose.delivered"), actions(sends.result))
        assertEquals(null, sends.result.next)
        assertEquals(listOf("no-clearance"), refused.result.entries.map { it.entry.reasonCode })
        assertEquals(listOf("disclose.intent", "disclose.delivered"), actions(later.result))
    }

    @Test
    fun `links are followed to the end of a long line of derived records, up to the record limit`() {
        val first = patient("900-12-3456")
        val copy = ClassifiedData(listOf(FieldClassification("patient.name", name.id, reviewer)))
        var last = first
        for (step in 0..<7) {
            val edge = LineageEdge("patient.name", FieldRef(last.id, "patient.name"), "copy")
            last = audit.derive(clerk, run, listOf(edge), copy)
        }
        audit.disclose(clerk, partner, listOf(DataSubject(last.id))) { }
        relay.run()

        val whole = search.byValue(investigator, ssn, "900-12-3456")
        val capped = searchWith(maxResults = 100, maxRecords = 3).byValue(investigator, ssn, "900-12-3456")

        assertEquals(8, whole.trace.records.size)
        assertEquals(false, whole.trace.isLinkLimitReached)
        assertEquals(listOf(partner), search.distributionOf(investigator, first.id).deliveries.map { it.counterparty })
        assertEquals(3, capped.trace.records.size)
        assertEquals(true, capped.trace.isLinkLimitReached)
    }

    @Test
    fun `a search across chains continues each chain from where it stopped`() {
        patient("900-12-3456")
        for (number in 1..3) {
            handle.transaction { Device.create(Device("SN-$number", "Ward 3", "first-secret"), clerk) }
        }
        relay.run()
        val paged = searchWith(maxResults = 2)

        val pages = everyPage { paged.byActor(investigator, clerk, it) }

        assertEquals(listOf(4, 1), pages.map { it.entries.size })
        assertEquals(listOf("acquire", "create", "create", "create", "enter"), pages.flatMap { actions(it) }.sorted())
    }

    @Test
    fun `a distribution lists every delivery however many there are`() {
        val record = patient("900-12-3456")
        for (attempt in 0..<3) {
            audit.disclose(clerk, partner, listOf(DataSubject(record.id))) { }
        }
        relay.run()

        val distribution = searchWith(maxResults = 2).distributionOf(investigator, record.id)

        assertEquals(3, distribution.deliveries.size)
        assertEquals(false, distribution.isLinkLimitReached)
    }

    @Test
    fun `a definition is read back at a policy version however many times it has changed`() {
        val versions = mutableListOf<Long>()
        val levels = mutableListOf<UUID>()
        handle.transaction {
            val rating = checkNotNull(CounterpartyRating.findFor(partner))
            for (number in 1..4) {
                val mode = AuditFailureMode.BLOCK
                val level = SensitivityLevel("Level $number", null, number, mode, null, false, "#FDE68A", "#78350F")
                rating.levelId = SensitivityLevel.create(level, admin).id
                CounterpartyRating.update(rating, admin)
                levels.add(rating.levelId)
                versions.add(PolicyVersion.current())
            }
        }
        relay.run()
        val resource = CounterpartyRating.resourceOf(partner)
        val paged = searchWith(maxResults = 2)

        val levelAt = versions.map { paged.definitionAt(investigator, resource, it)?.entry?.payload?.obj("after") }

        assertEquals(levels.map { it.toString() }, levelAt.map { it?.string("levelId") })
        assertEquals(null, paged.definitionAt(investigator, resource, 0))
    }

    @Test
    fun `a value is found through its subject in every batch and row the subject was in`() {
        val first = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        val second = patientRows(listOf("MR-1002" to "900-65-4321", "MR-1001" to "900-12-3456"))
        val numberOnly = ClassifiedData(listOf(FieldClassification("patient.mrn", mrn.id, reviewer)))
        val source = importType.ref("import-2")
        audit.bringIn(clerk, source, numberOnly, mapOf("patient.mrn" to "MR-1001"), subject = byRecordNumber)
        relay.run()

        val found = search.byValue(investigator, ssn, "900-12-3456")

        assertEquals(setOf(first.id to 0, second.id to 1), found.matches.map { it.field.recordId to it.row }.toSet())
        assertEquals(setOf("patient.ssn"), found.matches.map { it.field.path }.toSet())
        assertEquals(listOf(true, true), found.matches.map { it.isValueCertain })
        assertEquals(setOf(first.id, second.id), found.trace.records.map { it.id }.toSet())
        assertEquals(listOf("enter", "enter"), actions(found.result))
    }

    @Test
    fun `a corrected value and the one before it both lead to the subject, and neither is certain`() {
        val record = patientRows(listOf("MR-1001" to "900-12-3456"))
        audit.changeValue(clerk, FieldRef(record.id, "patient.ssn"), "900-12-3457")
        relay.run()

        val byOld = search.byValue(investigator, ssn, "900-12-3456")
        val byNew = search.byValue(investigator, ssn, "900-12-3457")
        val byOther = search.byValue(investigator, ssn, "900-65-4321")

        assertEquals(listOf(record.id), byOld.matches.map { it.field.recordId })
        assertEquals(listOf(record.id), byNew.matches.map { it.field.recordId })
        assertEquals(listOf(false, false), (byOld.matches + byNew.matches).map { it.isValueCertain })
        assertEquals(0, byOther.matches.size)
    }

    @Test
    fun `every search is recorded with fingerprints and without the value searched for`() {
        patient("900-12-3456")
        relay.run()

        search.byValue(investigator, ssn, "900-12-3456")
        search.byActor(investigator, clerk)
        relay.run()

        val searches = search.byActor(investigator, investigator).entries.map { it.entry }
        assertEquals(listOf("search.value", "search.actor"), searches.map { it.action })
        assertEquals(List(2) { EventType.SEARCHED }, searches.map { it.eventType })
        assertEquals(1, searches[0].payload?.array("fingerprints")?.items?.size)
        val searchText = searches[0].toJsonObject().toJsonString()
        assertFalse(searchText.contains("900123456") || searchText.contains("900-12-3456"))
        assertEquals(clerk, searches[1].target)
    }

    @Test
    fun `a search that cannot be recorded is refused`() {
        patient("900-12-3456")
        relay.run()
        val unrecorded = AuditSearch(changeChain, dataChain, UnreachableStage(stage), handle, fingerprinter, clock)

        assertThrows(AuditUnavailableException::class.java) { unrecorded.byValue(investigator, ssn, "900-12-3456") }
        assertThrows(AuditUnavailableException::class.java) { unrecorded.byActor(investigator, clerk) }
    }

    @Test
    fun `a resource's change history shows each change with its values`() {
        val device = handle.transaction { Device.create(Device("SN-1", "Ward 3", "first-secret"), clerk) }
        handle.transaction {
            device.label = "Ward 4"
            Device.update(device, clerk)
        }
        handle.transaction { Device.create(Device("SN-2", "Ward 9", "first-secret"), clerk) }
        relay.run()

        val history = search.changesTo(investigator, AuditFixtures.level.ref(device.id.toString()))

        assertEquals(listOf("create", "update"), actions(history))
        assertEquals("Ward 3", history.entries[1].entry.payload?.obj("before")?.string("label"))
        assertEquals("Ward 4", history.entries[1].entry.payload?.obj("after")?.string("label"))
    }

    @Test
    fun `with the events chain, a search by actor or context also returns their events`() {
        val eventChain = AuditChain(EventAudit.CHAIN, handle, AuditFixtures.newAead())
        eventChain.install()
        val kindId = UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0041")
        val signedIn = EventKind(kindId, "sign-in.succeeded", "Signed in")
        val events = EventAudit(stage, { EventHandling(emptyList()) }, clock = clock)
        val index = DataAuditIndex(handle)
        patient("900-12-3456")
        events.record(Occurrence(signedIn, clerk, context = run))
        val chains = listOf(changeChain, dataChain, eventChain)
        AuditRelay(stage, chains) { entry, sequence -> index.index(entry, sequence) }.run()
        val everything = AuditSearch(
            changeChain,
            dataChain,
            stage,
            handle,
            fingerprinter,
            clock,
            eventChain = eventChain,
        )

        val byClerk = everything.byActor(investigator, clerk)

        assertEquals(setOf("enter", "acquire", "sign-in.succeeded"), actions(byClerk).toSet())
        assertEquals(setOf(DataAudit.CHAIN, EventAudit.CHAIN), byClerk.entries.map { it.chain }.toSet())
        val underRun = everything.byContext(investigator, run)
        assertEquals(setOf("enter", "acquire", "sign-in.succeeded"), actions(underRun).toSet())
        assertEquals(setOf("enter", "acquire"), actions(search.byActor(investigator, clerk)).toSet())
    }

    @Test
    fun `an actor, a context and a counterparty each lead to their entries across chains`() {
        val record = patient("900-12-3456")
        handle.transaction { Device.create(Device("SN-1", "Ward 3", "first-secret"), clerk) }
        audit.access(investigator, listOf(DataSubject(record.id)), context = run)
        audit.access(
            clerk,
            listOf(DataSubject(record.id)),
            decision = AuditDecision.DENIED,
            reasonCode = "no-clearance",
        )
        audit.disclose(clerk, partner, listOf(DataSubject(record.id))) { }
        relay.run()

        val byClerk = search.byActor(investigator, clerk)
        assertEquals(
            setOf("enter", "acquire", "create", "access", "disclose.intent", "disclose.delivered"),
            actions(byClerk).toSet(),
        )
        assertEquals(setOf(ChangeAudit.CHAIN, DataAudit.CHAIN), byClerk.entries.map { it.chain }.toSet())
        assertEquals(listOf("enter", "acquire", "access"), actions(search.byContext(investigator, run)))
        val forPartner = search.byCounterparty(investigator, partner)
        assertEquals(
            listOf(DataAudit.CHAIN to "disclose.intent", DataAudit.CHAIN to "disclose.delivered"),
            forPartner.entries.filter { it.chain == DataAudit.CHAIN }.map { it.chain to it.entry.action },
        )
        assertEquals(listOf("create"), actions(forPartner).filter { it == "create" })

        val denied = search.byActor(investigator, clerk, SearchNarrowing(decision = AuditDecision.DENIED))
        assertEquals(listOf("no-clearance"), denied.entries.map { it.entry.reasonCode })
    }

    @Test
    fun `a holder's fields at a time reflect what it had acquired and released by then`() {
        val record = patient("900-12-3456")
        clock.now = start.plusSeconds(60)
        audit.release(clerk, run, listOf(DataSubject(record.id, setOf("patient.ssn"))))
        clock.now = start.plusSeconds(120)
        audit.release(clerk, run, listOf(DataSubject(record.id)))
        relay.run()

        val atStart = search.heldBy(investigator, run, start.plusSeconds(1))
        val afterFirstRelease = search.heldBy(investigator, run, start.plusSeconds(61))
        val afterSecondRelease = search.heldBy(investigator, run, start.plusSeconds(121))

        assertEquals(listOf(DataSubject(record.id, setOf("patient.name", "patient.ssn"))), atStart)
        assertEquals(listOf(DataSubject(record.id, setOf("patient.name"))), afterFirstRelease)
        assertEquals(emptyList<DataSubject>(), afterSecondRelease)
    }

    @Test
    fun `a holder that released some rows still has the others, and one given some rows has only those`() {
        val whole = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        val others = listOf("MR-1003" to "900-11-2222", "MR-1004" to "900-33-4444", "MR-1005" to "900-55-6666")
        val part = patientRows(others)
        val ssnOf = setOf("patient.ssn")
        audit.acquire(clerk, run, listOf(DataSubject(whole.id)))
        audit.acquire(clerk, run, listOf(DataSubject(part.id, ssnOf, RowSet.range(0, 1))))
        clock.now = start.plusSeconds(60)
        audit.release(clerk, run, listOf(DataSubject(whole.id, ssnOf, RowSet.of(0))))
        audit.release(clerk, run, listOf(DataSubject(part.id, rows = RowSet.of(1))))
        clock.now = start.plusSeconds(120)
        audit.release(clerk, run, listOf(DataSubject(whole.id, rows = RowSet.of(1))))
        relay.run()

        val afterFirstRelease = search.heldBy(investigator, run, start.plusSeconds(61))
        val afterSecondRelease = search.heldBy(investigator, run, start.plusSeconds(121))

        assertEquals(
            listOf(
                DataSubject(whole.id, setOf("patient.mrn")),
                DataSubject(whole.id, ssnOf, RowSet.of(1)),
                DataSubject(part.id, ssnOf, RowSet.of(0)),
            ),
            afterFirstRelease,
        )
        assertEquals(
            listOf(
                DataSubject(whole.id, setOf("patient.mrn"), RowSet.of(0)),
                DataSubject(part.id, ssnOf, RowSet.of(0)),
            ),
            afterSecondRelease,
        )
    }

    @Test
    fun `a value taken out of one row of a subject's data is shown as held until then, and a send names its rows`() {
        val record = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        clock.now = start.plusSeconds(60)
        audit.removeValue(clerk, FieldRef(record.id, "patient.ssn"), rows = RowSet.of(0))
        audit.disclose(clerk, partner, listOf(DataSubject(record.id, rows = RowSet.of(1)))) { }
        relay.run()

        val removed = search.byValue(investigator, ssn, "900-12-3456").matches.single()
        val kept = search.byValue(investigator, ssn, "900-65-4321").matches.single()
        val delivery = search.distributionOf(investigator, record.id).deliveries.single()

        assertEquals(listOf(0, start.plusSeconds(60)), listOf(removed.row, removed.heldUntil))
        assertEquals(listOf(1, null), listOf(kept.row, kept.heldUntil))
        assertEquals(mapOf(record.id to RowSet.of(1)), delivery.rows)
        assertEquals(setOf("patient.mrn", "patient.ssn"), delivery.fields.map { it.path }.toSet())
    }

    @Test
    fun `a search by value follows the matched row through a filter and leaves out what the row never reached`() {
        val patients = listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321", "MR-1003" to "900-11-2222")
        val batch = patientRows(patients)
        val kept = ssnCopy(batch, 2, RowMap.Filter(listOf(true, false, true)))
        val other = ssnCopy(batch, 1, RowMap.Filter(listOf(false, true, false)))
        audit.access(clerk, listOf(DataSubject(batch.id, rows = RowSet.of(0))))
        audit.access(clerk, listOf(DataSubject(batch.id, rows = RowSet.range(1, 2))))
        audit.access(clerk, listOf(DataSubject(kept.id, rows = RowSet.of(1))))
        audit.release(clerk, run, listOf(DataSubject(kept.id, rows = RowSet.of(0))))
        audit.disclose(clerk, partner, listOf(DataSubject(other.id))) { }
        relay.run()

        val first = search.byValue(investigator, ssn, "900-12-3456")
        val second = search.byValue(investigator, ssn, "900-65-4321")

        assertEquals(setOf(batch.id, kept.id), first.trace.records.map { it.id }.toSet())
        assertEquals(listOf("0", "0"), listOf(batch.id, kept.id).map { first.trace.rows.getValue(it).certain.toText() })
        assertEquals(listOf(kept.id), first.trace.links.map { it.recordId })
        assertEquals(listOf("access", "derive", "derive", "enter", "release"), actions(first.result).sorted())
        val viewed = first.result.entries.single { it.entry.action == "access" }
        assertEquals(listOf(RowSet.of(0)), TrackedData.subjects(viewed.entry.payload).map { it.rows })
        assertEquals(emptySet<UUID>(), first.result.possibleEntryIds)

        assertEquals(setOf(batch.id, other.id), second.trace.records.map { it.id }.toSet())
        assertEquals(
            listOf("access", "derive", "derive", "disclose.delivered", "disclose.intent", "enter"),
            actions(second.result).sorted(),
        )
    }

    @Test
    fun `a row that went through a step that combined rows is followed as possible`() {
        val batch = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        val total = ssnCopy(batch, 1, RowMap.Combined)
        audit.access(clerk, listOf(DataSubject(total.id)))
        audit.access(clerk, listOf(DataSubject(batch.id, rows = RowSet.of(1))))
        relay.run()

        val found = search.byValue(investigator, ssn, "900-12-3456")

        val reach = found.trace.rows.getValue(total.id)
        assertEquals(listOf("", "0"), listOf(reach.certain.toText(), reach.possible.toText()))
        assertEquals(listOf(false), found.trace.links.map { it.isCertain })
        assertEquals(listOf("access", "derive", "enter"), actions(found.result).sorted())
        val possible = found.result.entries.filter { it.entry.entryId in found.result.possibleEntryIds }
        assertEquals(listOf("access" to total.id), possible.map { it.entry.action to subjectIdOf(it) })
    }

    @Test
    fun `the history of some rows of a record leaves out operations on its other rows`() {
        val patients = listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321", "MR-1003" to "900-11-2222")
        val batch = patientRows(patients)
        audit.access(clerk, listOf(DataSubject(batch.id, rows = RowSet.of(0))))
        audit.access(clerk, listOf(DataSubject(batch.id, rows = RowSet.range(1, 2))))
        relay.run()

        val lastRow = search.aboutRecord(investigator, batch.id, rows = RowSet.of(2))
        val whole = search.aboutRecord(investigator, batch.id)

        assertEquals(listOf("access", "enter"), actions(lastRow.result).sorted())
        val viewed = lastRow.result.entries.single { it.entry.action == "access" }
        assertEquals(listOf(RowSet.range(1, 2)), TrackedData.subjects(viewed.entry.payload).map { it.rows })
        assertEquals("2", lastRow.rows.getValue(batch.id).certain.toText())
        assertEquals(listOf("access", "access", "enter"), actions(whole.result).sorted())
    }

    @Test
    fun `a subject report counts whose data was sent, following the sent rows back to where they entered`() {
        val patients = listOf(
            "MR-1001" to "900-12-3456",
            "MR-1002" to "900-65-4321",
            "MR-1003" to "900-11-2222",
            "MR-1004" to "900-33-4444",
        )
        val batch = patientRows(patients)
        val kept = ssnCopy(batch, 2, RowMap.Filter(listOf(true, false, true, false)))
        val again = patientRows(listOf("MR-1001" to "900-12-3456"))
        audit.access(clerk, listOf(DataSubject(batch.id, rows = RowSet.of(0))))
        audit.disclose(clerk, partner, listOf(DataSubject(kept.id, rows = RowSet.of(1)))) { }
        audit.disclose(clerk, partner, listOf(DataSubject(batch.id, setOf("patient.mrn"), RowSet.of(3)))) { }
        assertThrows(IllegalStateException::class.java) {
            audit.disclose(clerk, partner, listOf(DataSubject(batch.id, rows = RowSet.of(1)))) { error("synthetic") }
        }
        clock.now = start.plusSeconds(600)
        audit.disclose(clerk, partner, listOf(DataSubject(again.id))) { }
        relay.run()
        val sends = SubjectReportRequest(setOf(EventType.DISCLOSED), counterparty = partner)

        val sent = search.subjectsOf(investigator, sends)
        val sentEarly = search.subjectsOf(investigator, sends.copy(until = start.plusSeconds(300)))
        val numbersSent = search.subjectsOf(investigator, sends.copy(dataTypeId = ssn.id))
        val viewed = search.subjectsOf(investigator, SubjectReportRequest(setOf(EventType.ACCESSED), actor = clerk))

        assertEquals(listOf(3, 0, 3), listOf(sent.subjects.certainCount, sent.subjects.possibleCount, sent.entryCount))
        assertEquals(setOf(patientKind.id), sent.subjects.certain.keys)
        assertEquals(listOf(2, 2), listOf(sentEarly.subjects.certainCount, sentEarly.entryCount))
        assertEquals(listOf(2, 2), listOf(numbersSent.subjects.certainCount, numbersSent.entryCount))
        val firstPatient = viewed.subjects.certain.getValue(patientKind.id)
        assertEquals(1, firstPatient.size)
        val isFirstPatientIn = listOf(sent, sentEarly, numbersSent).map { report ->
            report.subjects.certain.getValue(patientKind.id).containsAll(firstPatient)
        }
        assertEquals(listOf(true, false, true), isFirstPatientIn)
        assertEquals(listOf(0, 0), listOf(sent.subjects.rowsWithoutSubject, sent.entriesWithoutDetail))
    }

    @Test
    fun `a subject report says which subjects are only possible, and how many rows have no subject`() {
        val batch = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        val total = ssnCopy(batch, 1, RowMap.Combined)
        val unnamed = patient("900-77-8888")
        audit.disclose(clerk, partner, listOf(DataSubject(total.id))) { }
        audit.disclose(clerk, partner, listOf(DataSubject(unnamed.id))) { }
        relay.run()

        val sent = search.subjectsOf(investigator, SubjectReportRequest(setOf(EventType.DISCLOSED)))

        assertEquals(listOf(0, 2, 1), counts(sent))
        assertEquals(setOf(patientKind.id), sent.subjects.possible.keys)
        assertEquals(false, sent.subjects.isLimitReached)
    }

    @Test
    fun `the references of a report's subjects are read back, and the read is recorded without them`() {
        val patients = listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321", "MR-1003" to "900-11-2222")
        val batch = patientRows(patients)
        audit.disclose(clerk, partner, listOf(DataSubject(batch.id, rows = RowSet.range(1, 2)))) { }
        relay.run()
        val sent = search.subjectsOf(investigator, SubjectReportRequest(setOf(EventType.DISCLOSED)))
        val numbers = sent.subjects.certain.getValue(patientKind.id)

        val opened = references.read(investigator, numbers + 9_999L, "synthetic request", context = run)
        relay.run()

        assertEquals(listOf("MR-1002", "MR-1003"), opened.map { it.reference })
        assertEquals(numbers, opened.map { it.number }.toSet())
        assertEquals(listOf(patientKind.id to byRecordNumber.system), opened.map { it.kindId to it.system }.distinct())
        val reads = SearchNarrowing(eventTypes = setOf(EventType.REFERENCE_READ))
        val entry = search.byActor(admin, investigator, reads).entries.single().entry
        assertEquals(numbers + 9_999L, SubjectReferences.numbersIn(entry.payload))
        assertEquals(listOf("synthetic request", run.id), listOf(entry.payload?.string("reason"), entry.context?.id))
        assertFalse(entry.toJsonObject().toString().contains("MR-"))
        assertThrows(IllegalArgumentException::class.java) {
            references.read(investigator, setOf(1L, 2L, 3L, 4L))
        }
    }

    @Test
    fun `a list of references is checked against a report without opening any`() {
        val patients = listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321", "MR-1003" to "900-11-2222")
        val batch = patientRows(patients)
        patientRows(listOf("MR-2001" to "900-33-4444"))
        val total = ssnCopy(batch, 1, RowMap.Combined)
        audit.disclose(clerk, partner, listOf(DataSubject(batch.id, rows = RowSet.of(0)))) { }
        audit.disclose(clerk, partner, listOf(DataSubject(total.id))) { }
        relay.run()
        val sent = search.subjectsOf(investigator, SubjectReportRequest(setOf(EventType.DISCLOSED)))

        val asked = listOf("MR-1001", "MR-1003", "MR-2001", "MR-9999")
        val otherKey = ReferenceCipher(AuditFixtures.newAead())
        val withOtherKey = SubjectReferences(stage, handle, fingerprinter, otherKey, clock)
        val found = withOtherKey.find(investigator, patientKind, byRecordNumber.system, mrn, asked)
        relay.run()

        val matches = asked.map { reference -> found.getValue(reference)?.let { sent.subjects.matchOf(it) } }
        assertEquals(listOf(RowMatch.CERTAIN, RowMatch.POSSIBLE, RowMatch.NONE, null), matches)
        val lookups = search.byActor(admin, investigator).entries.map { it.entry }
        val lookup = lookups.single { it.action == SubjectReferences.ACTION_FIND }
        assertEquals(found.values.filterNotNull().toSet(), SubjectReferences.numbersIn(lookup.payload))
        assertEquals(4L, lookup.payload?.long("referenceCount"))
        assertFalse(lookup.toJsonObject().toString().contains("MR-"))
    }

    private fun counts(report: SubjectReport): List<Int> {
        val subjects = report.subjects
        return listOf(subjects.certainCount, subjects.possibleCount, subjects.rowsWithoutSubject)
    }

    private fun subjectIdOf(found: FoundEntry): UUID {
        return TrackedData.subjects(found.entry.payload).single().recordId
    }
}
