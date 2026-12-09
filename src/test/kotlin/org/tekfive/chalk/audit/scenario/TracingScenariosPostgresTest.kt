package org.tekfive.chalk.audit.scenario

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.prf.PredefinedPrfParameters
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.AuditVerification
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.data.DataAudit
import org.tekfive.chalk.audit.data.DataSubject
import org.tekfive.chalk.audit.data.FieldRef
import org.tekfive.chalk.audit.data.LineageEdge
import org.tekfive.chalk.audit.data.RecordLinkKind
import org.tekfive.chalk.audit.data.TrackedData
import org.tekfive.chalk.audit.search.AuditSearch
import org.tekfive.chalk.audit.search.SearchNarrowing
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.FieldClassification
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.time.Instant
import java.util.UUID

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class TracingScenariosPostgresTest : LedgerScenario() {
    @Test
    fun `US-01 an identifier leads to every record that held it and the full history of the field`() {
        val found = search.byValue(investigator, ssn, "000-00-0001")

        assertEquals(setOf(g1.id, g2.id), found.recordIds)
        assertEquals(setOf("EHR-A", "Registry-B"), found.trace.records.map { it.sourceId }.toSet())
        val history = found.result.about(g1.id, "ssn")
        assertEquals(
            listOf("enter", "acquire", "disclose.intent", "disclose.delivered", "release", "access"),
            actions(history),
        )
        assertEquals(
            listOf("09:00", "09:05", "09:07", "09:07", "09:10", "09:30").map { time(it) },
            times(history),
        )
        assertEquals(setOf(billing), history.mapNotNull { it.entry.counterparty }.toSet())
        val views = history.filter { it.entry.eventType == EventType.ACCESSED }
        assertEquals(listOf(AuditDecision.DENIED), views.map { it.entry.decision })
        assertEquals(listOf("enter"), actions(found.result.about(g2.id, "ssn")))
    }

    @Test
    fun `US-01 the same identifier written another way gives the same result, and another person's does not`() {
        val dashed = search.byValue(investigator, ssn, "000-00-0001")
        val plain = search.byValue(investigator, ssn, "000000001")
        val other = search.byValue(investigator, ssn, "000-00-0002")

        assertEquals(dashed.recordIds, plain.recordIds)
        assertEquals(dashed.result.entries.map { it.entry.entryId }, plain.result.entries.map { it.entry.entryId })
        assertEquals(setOf(g3.id), other.recordIds)
        assertEquals(listOf("enter"), actions(other.result.entries))
    }

    @Test
    fun `US-01 an identifier that never entered gives nothing and says which key versions were tried`() {
        val found = search.byValue(investigator, ssn, "000-00-0009")

        assertEquals(0, found.matches.size)
        assertEquals(0, found.result.entries.size)
        assertEquals(1, found.keyVersionsSearched.size)
        assertEquals(emptySet<Int>(), found.retiredKeyVersions)
    }

    @Test
    fun `US-02 a sibling field and the field derived from it can be followed from the identifier`() {
        val found = search.byValue(investigator, ssn, "000-00-0001")

        val birthdateHistory = found.result.about(g1.id, "birthdate")
        assertEquals(
            listOf("enter", "acquire", "derive", "release", "access", "disclose.denied"),
            actions(birthdateHistory),
        )
        assertEquals(clinician1, birthdateHistory[4].entry.actor)
        assertEquals(dashboard, birthdateHistory[5].entry.counterparty)
        assertEquals(0, birthdateHistory.count { it.entry.action == DataAudit.ACTION_DELIVERED })

        val derived = found.trace.lineage.single { it.inputRecordId == g1.id && it.inputPath == "birthdate" }
        assertEquals(
            listOf(g1.id, "birthYear", "year-of"),
            listOf(derived.outputRecordId, derived.outputPath, derived.transform),
        )
        val birthYearHistory = found.result.about(g1.id, "birthYear")
        assertEquals(listOf("derive", "disclose.intent", "disclose.delivered", "release"), actions(birthYearHistory))
        assertEquals(time("09:06"), birthYearHistory[0].entry.occurredAt)
        assertEquals(listOf(research, research), birthYearHistory.subList(1, 3).map { it.entry.counterparty })
    }

    @Test
    fun `US-02 the second source's record has only its entry and no link to the first`() {
        val trace = search.aboutRecord(investigator, g2.id)

        assertEquals(listOf("enter"), actions(trace.result.entries))
        assertEquals(time("09:01"), trace.result.entries.single().entry.occurredAt)
        assertEquals(0, trace.links.size)
        assertEquals(listOf(g2.id), trace.records.map { it.id })
    }

    @Test
    fun `US-03 a record's distribution shows which fields went to which counterparty`() {
        val distribution = search.distributionOf(investigator, g1.id)

        val received = distribution.fieldsByCounterparty().mapValues { fields -> fields.value.map { it.path }.toSet() }
        assertEquals(3, distribution.deliveries.size)
        assertEquals(
            mapOf(
                billing to setOf("ssn", "mrn", "name"),
                research to setOf("birthYear", "diagnosis"),
                summarizer to setOf("name", "diagnosis"),
            ),
            received,
        )
        val everyField = setOf("ssn", "mrn", "name", "birthdate", "diagnosis")
        assertEquals(0, received.values.count { it.containsAll(everyField) })
        assertEquals(setOf(billing), received.filterValues { "mrn" in it }.keys)
        assertEquals(0, received.values.count { "birthdate" in it })
    }

    @Test
    fun `US-04 a changed value is recorded without values, and both the old and the new identifier find the record`() {
        at("11:00")
        audit.changeValue(clinician1, FieldRef(g1.id, "name"), "Test Patient Uno")
        at("11:05")
        audit.changeValue(clinician1, FieldRef(g1.id, "ssn"), "000-00-0003")
        relay()

        val nameChange = search.aboutRecord(investigator, g1.id).result.about(g1.id, "name").last()
        assertEquals(EventType.VALUE_CHANGED, nameChange.entry.eventType)
        assertEquals(listOf(clinician1, time("11:00")), listOf(nameChange.entry.actor, nameChange.entry.occurredAt))
        assertFalse(nameChange.entry.toJsonObject().toJsonString().contains("Patient"))

        val byNew = search.byValue(investigator, ssn, "000-00-0003")
        assertEquals(setOf(g1.id), byNew.recordIds)
        assertNull(byNew.matches.single().heldUntil)
        assertEquals(time("11:05"), byNew.result.about(g1.id, "ssn").last().entry.occurredAt)

        val byOld = search.byValue(investigator, ssn, "000-00-0001")
        assertEquals(setOf(g1.id, g2.id), byOld.recordIds)
        assertEquals(time("11:05"), byOld.matches.single { it.field.recordId == g1.id }.heldUntil)
        assertEquals(EventType.VALUE_CHANGED, byOld.result.about(g1.id, "ssn").last().entry.eventType)
    }

    @Test
    fun `US-05 a holder's fields at a time come from what it acquired, made, and released`() {
        val during = search.heldBy(investigator, run100, Instant.parse("2026-03-02T09:08:30Z"))
        val before = search.heldBy(investigator, run100, time("09:04"))
        val after = search.heldBy(investigator, run100, time("09:11"))

        val everything = setOf("ssn", "mrn", "name", "birthdate", "diagnosis", "birthYear")
        assertEquals(listOf(DataSubject(g1.id, everything)), during)
        assertEquals(emptyList<DataSubject>(), before)
        assertEquals(emptyList<DataSubject>(), after)
    }

    @Test
    fun `US-06 denied attempts are kept with actor, reason, and fields, and nothing reached the counterparty`() {
        val denied = search.aboutRecord(investigator, g1.id, SearchNarrowing(decision = AuditDecision.DENIED))
        val toDashboard = search.byCounterparty(investigator, dashboard)

        val entries = denied.result.entries.map { it.entry }
        assertEquals(listOf("insufficient-clearance", "counterparty-rating"), entries.map { it.reasonCode })
        assertEquals(listOf(clinician2, workflow), entries.map { it.actor })
        assertEquals(setOf("ssn"), denied.result.about(g1.id, "ssn").single().entry.let { subjectPaths(it) })
        assertEquals(setOf("name", "birthdate"), subjectPaths(entries[1]))
        assertEquals(0, toDashboard.entries.count { it.entry.action == DataAudit.ACTION_DELIVERED })
        assertEquals(1, toDashboard.entries.count { it.entry.action == DataAudit.ACTION_DENIED })
    }

    @Test
    fun `US-07 a model's output is new data marked as coming from a step that received the record's fields`() {
        // The summary is classified as a name only, which Research may still receive after its rating was lowered.
        at("10:15")
        val summaryText = ClassifiedData(listOf(FieldClassification("text", name.id, reviewer)))
        val received = fields(g1, "name", "diagnosis")
        val summary = audit.bringIn(workflow, summarizer, summaryText, emptyMap(), run100, stepInputs = received)
        at("10:16")
        send(summary, research, run100, "text")
        relay()

        val trace = search.aboutRecord(investigator, g1.id)
        val distribution = search.distributionOf(investigator, g1.id)

        val link = trace.links.single()
        assertEquals(
            listOf(summary.id, g1.id, RecordLinkKind.STEP_OUTPUT),
            listOf(link.recordId, link.fromRecordId, link.kind),
        )
        assertEquals(0, trace.lineage.count { it.outputRecordId == summary.id })
        val nameDeliveries = trace.result.about(g1.id, "name").filter { it.entry.action == DataAudit.ACTION_DELIVERED }
        assertEquals(setOf(billing, summarizer), nameDeliveries.map { it.entry.counterparty }.toSet())
        val summaryHistory = trace.result.about(summary.id, "text")
        assertEquals(listOf("enter", "disclose.intent", "disclose.delivered"), actions(summaryHistory))
        assertEquals(3, distribution.deliveries.size)
    }

    @Test
    fun `US-08 no table, payload, or staged entry holds a value from the data`() {
        search.byValue(investigator, ssn, "000-00-0001")
        relay()
        val values = listOf(
            "000-00-0001", "000000001", "000-00-0002", "000000002", "M-1001", "M1001", "M-1002", "M1002",
            "Test Patient", "test patient", "1980-01-15", "1975-06-30", "D-TEST-1", "D-TEST-2", "DTEST",
        )

        val stored = everyStoredRow()
        val payloads = dataChain.findEntries(AuditFilter(), limit = 500).map { it.entry.toJsonObject().toJsonString() }
        val staged = stage.heldJson

        assertTrue(stored.contains(g1.id.toString()))
        assertTrue(payloads.size > 15 && staged.size >= payloads.size)
        for (value in values) {
            assertFalse(stored.contains(value), "a table holds $value")
            assertFalse(payloads.any { it.contains(value) }, "a payload holds $value")
            assertFalse(staged.any { it.contains(value) }, "a staged entry holds $value")
        }
    }

    @Test
    fun `US-15 an entry stored after waiting is marked late and keeps both of its times`() {
        clock.now = Instant.now()
        audit.access(clinician1, fields(g3, "name"))
        relay()

        val entries = search.aboutRecord(investigator, g3.id).result.entries

        val waited = entries.first()
        val prompt = entries.last()
        assertEquals(listOf(true, false), listOf(waited.isLate, prompt.isLate))
        assertEquals(time("09:02"), waited.entry.occurredAt)
        assertTrue(waited.writtenAt.isAfter(waited.entry.occurredAt))
    }

    @Test
    fun `US-16 the entries of a send stay when the caller's transaction rolls back afterward`() {
        at("10:30")
        try {
            handle.transaction {
                send(g3, billing, run101, "mrn")
                error("the request failed after sending")
            }
        } catch (_: IllegalStateException) {
            // The caller's transaction rolled back.
        }
        relay()

        val sent = search.byContext(investigator, run101).entries.filter { it.entry.counterparty == billing }

        assertEquals(listOf("disclose.intent", "disclose.delivered"), actions(sent))
    }

    @Test
    fun `US-17 a send with no recorded outcome is shown as attempted with an unknown result`() {
        at("10:30")
        stage.lostActions = setOf(DataAudit.ACTION_DELIVERED)
        send(g3, billing, run101, "mrn")
        stage.lostActions = emptySet()
        relay()

        val trace = search.aboutRecord(investigator, g3.id)
        val distribution = search.distributionOf(investigator, g3.id)

        val intent = trace.result.entries.single { it.entry.action == DataAudit.ACTION_INTENT }
        assertEquals(setOf(intent.entry.entryId), trace.result.unknownOutcomeEntryIds)
        assertEquals(listOf(false), distribution.deliveries.map { it.isOutcomeKnown })
        assertEquals(emptySet<UUID>(), search.aboutRecord(investigator, g1.id).result.unknownOutcomeEntryIds)
    }

    @Test
    fun `US-23 a context, a counterparty, and an actor each lead to their entries, labeled by chain`() {
        val byContext = search.byContext(investigator, run100)
        val byCounterparty = search.byCounterparty(investigator, research)
        val byActor = search.byActor(investigator, admin2)

        assertEquals(
            listOf(
                "acquire", "derive", "disclose.intent", "disclose.delivered", "disclose.intent",
                "disclose.delivered", "disclose.intent", "disclose.delivered", "release",
            ),
            actions(byContext.entries),
        )
        val contextTimes = times(byContext.entries)
        assertEquals(listOf(time("09:05"), time("09:10")), listOf(contextTimes.first(), contextTimes.last()))
        assertEquals(
            listOf(
                ChangeAudit.CHAIN to "create",
                DataAudit.CHAIN to "disclose.intent",
                DataAudit.CHAIN to "disclose.delivered",
                ChangeAudit.CHAIN to "update",
            ),
            byCounterparty.entries.map { it.chain to it.entry.action },
        )
        val byActorTimes = byActor.entries.map { it.chain to it.entry.occurredAt }
        assertEquals(listOf(ChangeAudit.CHAIN to time("10:00")), byActorTimes)
    }

    @Test
    fun `US-25 viewing many records at once leaves one entry that every record leads to`() {
        val records = (1..25).map { enter(ehr, null, null, "Test Patient $it", null, null) }
        audit.access(clinician1, records.map { DataSubject(it.id) })
        relay()

        val first = search.aboutRecord(investigator, records.first().id).result.entries
        val last = search.aboutRecord(investigator, records.last().id).result.entries

        val view = first.single { it.entry.eventType == EventType.ACCESSED }
        assertEquals(view.entry.entryId, last.single { it.entry.eventType == EventType.ACCESSED }.entry.entryId)
        assertEquals(25, TrackedData.subjects(view.entry.payload).size)
    }

    @Test
    fun `US-27 an identifier removed from its record still leads to the data that arrived with it`() {
        at("13:00")
        val g5 = enter(ehr, "000-00-0005", null, null, "1990-03-22", null)
        at("13:30")
        audit.removeValue(workflow, FieldRef(g5.id, "ssn"), run200)
        at("14:00")
        send(g5, research, run200, "birthdate")
        relay()

        val found = search.byValue(investigator, ssn, "000-00-0005")

        assertEquals(listOf(g5.id to "EHR-A"), found.trace.records.map { it.id to it.sourceId })
        val ssnHistory = found.result.about(g5.id, "ssn")
        assertEquals(listOf("enter", "remove-value"), actions(ssnHistory))
        assertEquals(listOf(time("13:30"), run200), listOf(ssnHistory[1].entry.occurredAt, ssnHistory[1].entry.context))
        assertEquals(time("13:30"), found.matches.single().heldUntil)

        val birthdateHistory = found.result.about(g5.id, "birthdate")
        assertEquals(listOf("enter", "disclose.intent", "disclose.delivered"), actions(birthdateHistory))
        val delivered = birthdateHistory.last().entry
        assertEquals(setOf("birthdate"), subjectPaths(delivered))
        assertTrue(delivered.occurredAt.isAfter(found.matches.single().heldUntil))
        assertEquals(internal.id.toString(), levelOf(delivered))
        assertEquals(definedVersion + 1, delivered.policyVersion)

        val stored = everyStoredRow()
        assertFalse(stored.contains("000-00-0005") || stored.contains("000000005") || stored.contains("1990-03-22"))
    }

    @Test
    fun `US-27 a copy made without the identifier is found through the record it was copied from`() {
        at("13:00")
        val g5 = enter(ehr, "000-00-0005", null, null, "1990-03-22", null)
        at("13:30")
        val outputs = ClassifiedData(listOf(FieldClassification("birthdate", birthdate.id, reviewer)))
        val edge = LineageEdge("birthdate", FieldRef(g5.id, "birthdate"), "copy")
        val copy = audit.derive(workflow, run200, listOf(edge), outputs)
        at("14:00")
        send(copy, research, run200, "birthdate")
        relay()

        val found = search.byValue(investigator, ssn, "000-00-0005")

        assertEquals(setOf(g5.id), found.recordIds)
        assertEquals(setOf(g5.id, copy.id), found.trace.records.map { it.id }.toSet())
        val link = found.trace.links.single()
        assertEquals(
            listOf(copy.id, g5.id, RecordLinkKind.SAME_ROWS, setOf("copy")),
            listOf(link.recordId, link.fromRecordId, link.kind, link.transforms),
        )
        val sent = found.result.about(copy.id, "birthdate").last().entry
        assertEquals(
            listOf(DataAudit.ACTION_DELIVERED, research, time("14:00")),
            listOf(sent.action, sent.counterparty, sent.occurredAt),
        )
    }

    @Test
    fun `US-21 a retired fingerprint key ends search by its values and the result says so`() {
        val replacement = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        val afterRetirement = AuditSearch(changeChain, dataChain, stage, handle, fingerprinter(replacement), clock)

        val found = afterRetirement.byValue(investigator, ssn, "000-00-0001")

        assertEquals(0, found.matches.size)
        assertEquals(1, found.retiredKeyVersions.size)
        assertEquals(0, found.result.entries.size)
        assertTrue(dataChain.verify() is AuditVerification.Intact)
        assertEquals(setOf(g1.id, g2.id), search.byValue(investigator, ssn, "000-00-0001").recordIds)
    }

    private fun subjectPaths(entry: AuditEntry): Set<String> {
        return TrackedData.subjects(entry.payload).flatMap { it.paths }.toSet()
    }
}
