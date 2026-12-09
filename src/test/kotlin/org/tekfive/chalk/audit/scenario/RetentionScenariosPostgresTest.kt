package org.tekfive.chalk.audit.scenario

import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.AuditPruner
import org.tekfive.chalk.audit.AuditVerification
import org.tekfive.chalk.audit.AuditVerifier
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.FileCheckpointStore
import org.tekfive.chalk.audit.search.AuditSearch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class RetentionScenariosPostgresTest : LedgerScenario() {
    private val operator = org.tekfive.chalk.audit.AuditFixtures.user.ref("operator-1")
    private val afterRetention = Instant.parse("2026-06-01T00:00:00Z")

    private fun pruner(): AuditPruner {
        return AuditPruner(dataChain, stage, clock) { index.forget(it) }
    }

    @Test
    fun `US-20 expired access entries lose their payloads, the chain still verifies, and the pruning is recorded`() {
        clock.now = afterRetention

        val result = pruner().prune(operator, setOf(EventType.ACCESSED), afterRetention)
        relay()

        val views = dataChain.findEntries(AuditFilter(eventTypes = setOf(EventType.ACCESSED)), limit = 10)
        assertEquals(2, result.removed)
        assertEquals(listOf(null, null), views.map { it.entry.payload })
        assertEquals(listOf(clinician1, clinician2), views.map { it.entry.actor })
        assertTrue(dataChain.verify() is AuditVerification.Intact)
        val history = search.aboutRecord(investigator, g1.id).result.entries
        assertEquals(0, history.count { it.entry.eventType == EventType.ACCESSED })

        val pruned = dataChain.findEntries(AuditFilter(eventTypes = setOf(EventType.PRUNED)), limit = 10).single().entry
        assertEquals(operator, pruned.actor)
        assertEquals(
            listOf(result.firstSequence, result.lastSequence, 2L),
            listOf("firstSequence", "lastSequence", "count").map { pruned.payload?.long(it) },
        )
        assertEquals(views.map { it.sequence }, listOf(result.firstSequence, result.lastSequence))
    }

    @Test
    fun `US-20 pruning entries that must still be kept is refused and removes nothing`() {
        clock.now = Instant.parse("2026-03-10T00:00:00Z")

        assertThrows(IllegalArgumentException::class.java) {
            pruner().prune(operator, setOf(EventType.ACCESSED), clock.now)
        }

        val views = dataChain.findEntries(AuditFilter(eventTypes = setOf(EventType.ACCESSED)), limit = 10)
        assertEquals(listOf(true, true), views.map { it.entry.payload != null })
        assertEquals(0, dataChain.findEntries(AuditFilter(eventTypes = setOf(EventType.PRUNED)), limit = 10).size)
    }

    @Test
    fun `US-20 a record's entry outlives the pruned detail, and the search says detail was pruned`() {
        clock.now = afterRetention
        val everythingButEntry = setOf(
            EventType.ACCESSED,
            EventType.ACQUIRED,
            EventType.RELEASED,
            EventType.DERIVED,
            EventType.DISCLOSED,
        )

        pruner().prune(operator, everythingButEntry, afterRetention)
        relay()
        val found = search.byValue(investigator, ssn, "000-00-0001")

        assertEquals(setOf(g1.id, g2.id), found.recordIds)
        val g1History = found.result.about(g1.id, "ssn")
        assertEquals(listOf("enter"), actions(g1History))
        assertEquals("EHR-A", found.trace.records.single { it.id == g1.id }.sourceId)
        assertEquals(listOf(operator), found.trace.prunings.map { it.entry.actor })
    }

    @Test
    fun `US-19 a search names the checkpoint its entries can be checked against`(@TempDir directory: Path) {
        val store = FileCheckpointStore(directory)
        val checkpoint = AuditVerifier(listOf(changeChain, dataChain), store, stage, clock).checkpoint(operator)
        relay()
        at("15:00")
        audit.access(clinician1, fields(g1, "name"))
        relay()
        val checked = AuditSearch(changeChain, dataChain, stage, handle, fingerprinter(keys), clock, store)

        val result = checked.aboutRecord(investigator, g1.id).result

        assertEquals(checkpoint.id, result.basis?.checkpointId)
        val first = result.entries.first()
        val last = result.entries.last()
        assertEquals(listOf(time("09:00"), time("15:00")), listOf(first.entry.occurredAt, last.entry.occurredAt))
        assertEquals(listOf(true, false), listOf(result.isCovered(first), result.isCovered(last)))
        assertEquals(null, search.aboutRecord(investigator, g1.id).result.basis)
    }
}
