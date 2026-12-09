package org.tekfive.chalk.audit.event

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
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.AuditFixtures
import org.tekfive.chalk.audit.AuditPruner
import org.tekfive.chalk.audit.AuditRelay
import org.tekfive.chalk.audit.AuditResources
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.AuditVerification
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.MemoryAuditStage
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.change.ChangeAuditSchema
import org.tekfive.chalk.audit.scenario.ScenarioClock
import org.tekfive.chalk.audit.search.EventSearch
import org.tekfive.chalk.audit.search.SearchLimits
import org.tekfive.chalk.audit.search.SearchNarrowing
import org.tekfive.chalk.audit.search.SearchResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.tekfive.keep.db.DatabaseHandle
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

private class SwitchableStage(private val delegate: AuditStage) : AuditStage by delegate {
    var isReachable = true

    override fun hold(entry: AuditEntry, state: StagedState) {
        if (!isReachable) {
            error("synthetic stage failure")
        }
        delegate.hold(entry, state)
    }
}

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class EventAuditPostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "event_audit_test_" + UUID.randomUUID().toString().replace("-", "")
    private val admin = AuditFixtures.user.ref("synthetic-admin")
    private val investigator = AuditFixtures.user.ref("synthetic-investigator")
    private val account = AuditFixtures.user.ref("synthetic-nurse")
    private val otherAccount = AuditFixtures.user.ref("synthetic-clerk")
    private val start = Instant.parse("2026-03-02T09:00:00Z")
    private val clock = ScenarioClock(start)
    private val memory = MemoryAuditStage()
    private val stage = SwitchableStage(memory)

    private val signInFailed = EventKind(
        id = UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0051"),
        key = "sign-in.failed",
        name = "Sign-in failed",
        minimumRetentionDays = 365,
        isAlwaysRecorded = true,
        searchableAttributes = setOf(SOURCE),
    )
    private val signedIn = EventKind(
        id = UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0052"),
        key = "sign-in.succeeded",
        name = "Signed in",
        searchableAttributes = setOf(SOURCE),
    )
    private val reportExported = EventKind(
        id = UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0053"),
        key = "report.exported",
        name = "Report exported",
    )

    private lateinit var handle: DatabaseHandle
    private lateinit var changeChain: AuditChain
    private lateinit var eventChain: AuditChain
    private lateinit var index: EventAuditIndex
    private lateinit var relay: AuditRelay
    private lateinit var events: EventAudit
    private lateinit var search: EventSearch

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
        EventAuditSchema.install(handle)

        val aead = AuditFixtures.newAead()
        changeChain = AuditChain(ChangeAudit.CHAIN, handle, aead)
        eventChain = AuditChain(EventAudit.CHAIN, handle, aead)
        changeChain.install()
        eventChain.install()
        index = EventAuditIndex(handle)
        relay = AuditRelay(stage, listOf(changeChain, eventChain)) { entry, _ -> index.index(entry) }

        PrfConfig.register()
        val keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        val fingerprinter = AttributeFingerprinter(keys.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java))
        events = EventAudit(stage, { handle.transaction { EventHandling.load() } }, fingerprinter, clock)
        search = EventSearch(eventChain, stage, index, fingerprinter, clock)

        ChangeAudit.start(stage, clock)
        handle.transaction { EventKindSetting.install(listOf(signInFailed, signedIn, reportExported), admin) }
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

    private fun everyStoredRow(): String {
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

    private fun failedSignIn(target: ResourceRef, address: String): Occurrence {
        return Occurrence(
            kind = signInFailed,
            actor = AuditResources.unknownActor,
            decision = AuditDecision.DENIED,
            target = target,
            reasonCode = "bad-password",
            attributes = mapOf(SOURCE to address, "typedName" to "synthetic.nurse"),
        )
    }

    private fun actions(result: SearchResult): List<String> {
        return result.entries.map { it.entry.action }
    }

    private fun chained(eventType: EventType): List<AuditEntry> {
        return eventChain.findEntries(AuditFilter(eventTypes = setOf(eventType)), limit = 50).map { it.entry }
    }

    private fun retention(entryId: UUID?): Instant? {
        return memory.entries.single { it.entryId == entryId }.retainUntil
    }

    @Test
    fun `a failed sign-in by someone unknown is recorded against the account it named`() {
        val entryId = events.record(failedSignIn(account, "203.0.113.7"))
        relay.run()

        val found = search.about(investigator, account).entries.single()

        val entry = found.entry
        assertEquals(EventAudit.CHAIN, found.chain)
        assertEquals(
            listOf(entryId, EventType.OCCURRED, "sign-in.failed", signInFailed.id, AuditResources.unknownActor),
            listOf(entry.entryId, entry.eventType, entry.action, entry.kindId, entry.actor),
        )
        assertEquals(
            listOf(AuditDecision.DENIED, "bad-password", start),
            listOf(entry.decision, entry.reasonCode, entry.occurredAt),
        )
        assertEquals(start.plus(Duration.ofDays(2190)), entry.retainUntil)
        assertEquals(
            mapOf(SOURCE to "203.0.113.7", "typedName" to "synthetic.nurse"),
            EventPayload.attributes(entry.payload),
        )
        assertEquals(0, search.about(investigator, otherAccount).entries.size)
    }

    @Test
    fun `events are found by kind and by an attribute value, and the value is stored nowhere readable`() {
        events.record(failedSignIn(account, "203.0.113.7"))
        events.record(Occurrence(signedIn, account, attributes = mapOf(SOURCE to " 203.0.113.7 ")))
        events.record(failedSignIn(otherAccount, "198.51.100.20"))
        relay.run()

        val failures = search.byKind(investigator, signInFailed)
        val fromAddress = search.byAttribute(investigator, SOURCE, "203.0.113.7")
        val fromNowhere = search.byAttribute(investigator, SOURCE, "192.0.2.99")
        relay.run()

        assertEquals(listOf(account, otherAccount), failures.entries.map { it.entry.target })
        assertEquals(listOf("sign-in.failed", "sign-in.succeeded"), actions(fromAddress.result))
        assertEquals(1, fromAddress.keyVersionsSearched.size)
        assertEquals(emptySet<Int>(), fromAddress.retiredKeyVersions)
        assertEquals(0, fromNowhere.result.entries.size)

        val stored = everyStoredRow()
        assertEquals(false, stored.contains("203.0.113.7"))
        assertEquals(false, stored.contains("synthetic.nurse"))
        val searches = chained(EventType.SEARCHED)
        assertEquals(
            listOf("search.event-kind", "search.event-attribute", "search.event-attribute"),
            searches.map { it.action },
        )
        assertEquals(setOf(investigator), searches.map { it.actor }.toSet())
        assertEquals(false, searches.any { it.payload?.toJsonString().orEmpty().contains("203.0.113.7") })
        assertEquals(SOURCE, searches[1].payload?.string("attribute"))
    }

    @Test
    fun `an event that cannot be held is refused, and events the caller let through leave a gap marker`() {
        val attempt = failedSignIn(account, "203.0.113.7")
        stage.isReachable = false
        assertThrows(AuditUnavailableException::class.java) { events.record(attempt) }
        events.continuedWithout(attempt)
        events.continuedWithout(attempt)
        clock.now = start.plusSeconds(120)
        stage.isReachable = true

        events.record(Occurrence(signedIn, account))
        relay.run()

        val everything = eventChain.findEntries(AuditFilter(), limit = 50).map { it.entry }
        assertEquals(listOf(EventType.GAP, EventType.OCCURRED), everything.map { it.eventType })
        val gap = search.missing(investigator).entries.single().entry
        assertEquals(2, gap.payload?.get("count")?.int)
        assertEquals(2, gap.payload?.obj("countsByAction")?.get("sign-in.failed")?.int)
        assertEquals(start.toEpochMilli(), gap.payload?.long("firstAt"))
        assertEquals(listOf("sign-in.succeeded"), actions(search.byActor(investigator, account)))
    }

    @Test
    fun `a kind that is turned off is not recorded, and a kind that must be recorded cannot be turned off`() {
        handle.transaction { EventKindSetting.change(reportExported, retentionDays = 90, enabled = false, admin) }

        val skipped = events.record(Occurrence(reportExported, account))
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { EventKindSetting.change(signInFailed, retentionDays = 400, enabled = false, admin) }
        }
        // Stands in for someone with direct database access who turns the kind off without the audited path.
        adminSql("UPDATE $schema.event_kind_settings SET enabled = false WHERE kind_id = '${signInFailed.id}'")
        val kept = events.record(failedSignIn(account, "203.0.113.7"))
        handle.transaction { EventKindSetting.change(reportExported, retentionDays = 90, enabled = true, admin) }
        val recorded = events.record(Occurrence(reportExported, account))

        assertEquals(null, skipped)
        val occurred = memory.entries.filter { it.eventType == EventType.OCCURRED }
        assertEquals(listOf(kept, recorded), occurred.map { it.entryId })
        assertEquals(listOf("sign-in.failed", "report.exported"), occurred.map { it.action })
    }

    @Test
    fun `an entry is kept for as long as its kind's setting said when it was written, never below the minimum`() {
        val first = events.record(Occurrence(signedIn, account))
        handle.transaction { EventKindSetting.change(signedIn, retentionDays = 30, enabled = true, admin) }
        clock.now = start.plusSeconds(3600)
        val second = events.record(Occurrence(signedIn, account))
        handle.transaction { EventKindSetting.change(signedIn, retentionDays = null, enabled = true, admin) }
        val third = events.record(Occurrence(signedIn, account))

        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { EventKindSetting.change(signInFailed, retentionDays = 100, enabled = true, admin) }
        }
        adminSql("UPDATE $schema.event_kind_settings SET retention_days = 1 WHERE kind_id = '${signInFailed.id}'")
        val failed = events.record(failedSignIn(account, "203.0.113.7"))

        assertEquals(start.plus(Duration.ofDays(2190)), retention(first))
        assertEquals(clock.now.plus(Duration.ofDays(30)), retention(second))
        assertEquals(null, retention(third))
        assertEquals(clock.now.plus(Duration.ofDays(365)), retention(failed))
    }

    @Test
    fun `every change to a kind's setting is recorded with who made it and the values before and after`() {
        handle.transaction { EventKindSetting.change(signedIn, retentionDays = 30, enabled = true, admin) }
        relay.run()

        val target = EventResources.eventKind.ref(signedIn.id.toString())
        val history = changeChain.findEntries(AuditFilter(target = target), limit = 10).map { it.entry }

        assertEquals(listOf("create" to admin, "update" to admin), history.map { it.action to it.actor })
        assertEquals(2190, history.first().payload?.obj("after")?.get("retentionDays")?.int)
        val changed = history.last().payload
        assertEquals(2190, changed?.obj("before")?.get("retentionDays")?.int)
        assertEquals(30, changed?.obj("after")?.get("retentionDays")?.int)
    }

    @Test
    fun `installing kinds again keeps an administrator's setting, and an uninstalled kind is still recorded`() {
        val uninstalled = EventKind(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0054"), "badge.read", "Badge read")
        handle.transaction { EventKindSetting.change(reportExported, retentionDays = 90, enabled = true, admin) }

        val again = handle.transaction { EventKindSetting.install(listOf(signedIn, reportExported), admin) }
        val entryId = events.record(Occurrence(uninstalled, account))

        assertEquals(listOf(2190, 90), again.map { it.retentionDays })
        assertEquals(3, handle.transaction { EventKindSetting.findAll().size })
        assertEquals(start.plus(Duration.ofDays(2190)), retention(entryId))
    }

    @Test
    fun `one entry can stand for many events of a kind`() {
        val summary = OccurrenceSummary(count = 40, firstAt = start.minusSeconds(600), lastAt = start)
        events.record(failedSignIn(account, "203.0.113.7").copy(summary = summary))
        relay.run()

        val found = search.byKind(investigator, signInFailed).entries.single().entry

        assertEquals(summary, EventPayload.summary(found.payload))
        assertThrows(IllegalArgumentException::class.java) { OccurrenceSummary(0, start, start) }
    }

    @Test
    fun `an event search with more events than one result holds continues from where it stopped`() {
        for (attempt in 0..<3) {
            events.record(failedSignIn(account, "203.0.113.7"))
        }
        relay.run()
        val limits = SearchLimits(maxResults = 2, maxRecords = 100, lateSeconds = 60)
        val paged = EventSearch(eventChain, stage, index, clock = clock, limits = limits)

        val first = paged.byKind(investigator, signInFailed)
        val second = paged.byKind(investigator, signInFailed, SearchNarrowing(after = first.next))

        assertEquals(listOf(2, 1), listOf(first.entries.size, second.entries.size))
        assertEquals(null, second.next)
        assertEquals(3, (first.entries + second.entries).map { it.entry.entryId }.toSet().size)
    }

    @Test
    fun `a search that cannot be recorded is refused`() {
        events.record(failedSignIn(account, "203.0.113.7"))
        relay.run()
        stage.isReachable = false

        assertThrows(AuditUnavailableException::class.java) { search.byKind(investigator, signInFailed) }
        assertThrows(AuditUnavailableException::class.java) { search.byAttribute(investigator, SOURCE, "203.0.113.7") }
        assertThrows(AuditUnavailableException::class.java) { search.about(investigator, account) }
    }

    @Test
    fun `a pruned event keeps who, what and when, and is no longer found by its attribute`() {
        events.record(failedSignIn(account, "203.0.113.7"))
        relay.run()
        clock.now = start.plus(Duration.ofDays(2191))
        val pruner = AuditPruner(eventChain, stage, clock) { index.forget(it) }

        val result = pruner.prune(admin, setOf(EventType.OCCURRED), clock.now)
        relay.run()

        assertEquals(1, result.removed)
        val kept = search.about(investigator, account).entries.single().entry
        assertEquals(
            listOf("sign-in.failed", AuditResources.unknownActor, start, null),
            listOf(kept.action, kept.actor, kept.occurredAt, kept.payload),
        )
        assertEquals(0, search.byAttribute(investigator, SOURCE, "203.0.113.7").result.entries.size)
        val prunings = search.missing(investigator, SearchNarrowing()).entries
        assertEquals(listOf(EventType.PRUNED to admin), prunings.map { it.entry.eventType to it.entry.actor })
        assertEquals(true, eventChain.verify() is AuditVerification.Intact)
    }

    companion object {
        private const val SOURCE = "sourceAddress"
    }
}
