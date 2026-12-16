package org.tekfive.chalk.audit.scenario

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.data.DataAudit
import org.tekfive.chalk.audit.data.DataRecord
import org.tekfive.chalk.audit.data.DisclosureDeniedException
import org.tekfive.chalk.audit.search.SearchNarrowing
import org.tekfive.chalk.classification.ClassificationResources
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.CounterpartyRating
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.SensitivityFilter
import org.tekfive.chalk.classification.SensitivityLevel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class PolicyScenariosPostgresTest : LedgerScenario() {
    private fun sendsOf(record: DataRecord): List<AuditEntry> {
        val sends = SearchNarrowing(eventTypes = setOf(EventType.DISCLOSED))
        return search.aboutRecord(investigator, record.id, sends).result.entries.map { it.entry }
    }

    @Test
    fun `US-09 a data type added while running is recorded in full and tracked from then on`() {
        at("10:30")
        val passport = handle.transaction {
            val added = DataType("Passport number", null, searchable = true, NormalizationRule.IDENTIFIER_FOLD)
            DataType.create(added, admin1)
        }
        val statements = listOf(FieldClassification("passport", passport.id, reviewer))
        val traveler = audit.bringIn(workflow, ehr, ClassifiedData(statements), mapOf("passport" to "X-000-0001"))
        relay()

        val history = search.changesTo(investigator, ClassificationResources.dataType.ref(passport.id.toString()))
        val found = search.byValue(investigator, passport, "x0000001")
        val earlier = search.aboutRecord(investigator, g1.id).result.entries.first().entry

        val created = history.entries.single().entry
        assertEquals(
            listOf("create", admin1, definedVersion + 2),
            listOf(created.action, created.actor, created.policyVersion),
        )
        val definition = created.payload?.obj("after")
        assertEquals("Passport number", definition?.string("name"))
        assertEquals(true, definition?.get("searchable")?.boolean)
        assertEquals(setOf(traveler.id), found.recordIds)
        assertEquals(definedVersion, earlier.policyVersion)
    }

    @Test
    fun `US-10 a label put on a record is recorded, raises the level, and stays on the entries of its time`() {
        at("10:30")
        audit.applyLabel(admin1, g3.id, cui.id)
        at("10:45")
        send(g3, billing, run101, "mrn")
        at("12:00")
        audit.removeLabel(admin1, g3.id, cui.id)
        at("12:15")
        send(g3, billing, run101, "mrn")
        relay()

        val entries = search.aboutRecord(investigator, g3.id).result.entries.map { it.entry }.drop(1)

        val applied = entries.first()
        assertEquals(
            listOf(EventType.LABEL_APPLIED, admin1, time("10:30"), cui.id.toString()),
            listOf(applied.eventType, applied.actor, applied.occurredAt, applied.payload?.string("labelId")),
        )
        val labelled = entries[1]
        assertEquals(restricted.id.toString(), levelOf(labelled))
        assertEquals(AuditFailureMode.BLOCK, labelled.failureMode)
        assertEquals(listOf(cui.id.toString()), labelled.payload?.array("labelIds")?.items?.map { it.reqString })
        val afterRemoval = entries.last()
        assertEquals(internal.id.toString(), levelOf(afterRemoval))
        assertEquals(emptyList<String>(), afterRemoval.payload?.array("labelIds")?.items?.map { it.reqString })
    }

    @Test
    fun `US-11 the level depends on the combination sent, and a rule change does not reach back`() {
        at("10:30")
        send(g3, billing, run101, "name")
        send(g3, billing, run101, "name", "birthdate")
        send(g3, billing, run101, "name", "birthdate", "ssn")
        at("13:00")
        handle.transaction {
            sensitive.filter = SensitivityFilter.any(
                SensitivityFilter.dataType(name.id),
                SensitivityFilter.dataType(diagnosis.id),
            )
            SensitivityLevel.update(sensitive, admin2)
        }
        at("13:05")
        send(g3, billing, run101, "name")
        relay()

        val intents = sendsOf(g3).filter { it.action == DataAudit.ACTION_INTENT }

        assertEquals(
            listOf(internal.id, sensitive.id, restricted.id, sensitive.id).map { it.toString() },
            intents.map { levelOf(it) },
        )
        assertEquals(AuditFailureMode.BLOCK, intents[2].failureMode)
        assertEquals(
            listOf(definedVersion + 1, definedVersion + 1, definedVersion + 1, definedVersion + 2),
            intents.map { it.policyVersion },
        )
    }

    @Test
    fun `US-12 a definition's history shows each change, who made it, and what it was before`() {
        at("14:00")
        val dashboardHistoryId = CounterpartyRating.resourceOf(dashboard)
        handle.transaction { CounterpartyRating.delete(dashboardRating, admin1) }
        relay()

        val researchHistory = search.changesTo(investigator, CounterpartyRating.resourceOf(research)).entries
        val dashboardHistory = search.changesTo(investigator, dashboardHistoryId).entries
        val byAdmin2 = search.byActor(investigator, admin2).entries

        assertEquals(
            listOf("create" to admin1, "update" to admin2),
            researchHistory.map { it.entry.action to it.entry.actor },
        )
        assertEquals(listOf(time("08:00"), time("10:00")), times(researchHistory))
        val lowered = researchHistory.last().entry.payload
        assertEquals(sensitive.id.toString(), lowered?.obj("before")?.string("levelId"))
        assertEquals(internal.id.toString(), lowered?.obj("after")?.string("levelId"))

        assertEquals(listOf("create", "delete"), actions(dashboardHistory))
        val lastCopy = dashboardHistory.last().entry.payload?.obj("before")
        assertEquals("dashboard", lastCopy?.string("counterpartyId"))
        assertEquals(internal.id.toString(), lastCopy?.string("levelId"))
        assertEquals(listOf("update"), actions(byAdmin2))
    }

    @Test
    fun `US-14 a data entry names the policy version it was decided under, and that version can be read back`() {
        at("10:15")
        assertThrows(DisclosureDeniedException::class.java) { send(g3, research, run101, "diagnosis") }
        relay()

        val toResearch = search.byCounterparty(investigator, research).entries.map { it.entry }
        val delivered = toResearch.first { it.action == DataAudit.ACTION_DELIVERED }
        val refused = toResearch.single { it.action == DataAudit.ACTION_DENIED }
        val rating = CounterpartyRating.resourceOf(research)
        val ratingThen = search.definitionAt(investigator, rating, checkNotNull(delivered.policyVersion))
        val ratingAfter = search.definitionAt(investigator, rating, checkNotNull(refused.policyVersion))

        assertEquals(listOf(definedVersion, definedVersion + 1), listOf(delivered.policyVersion, refused.policyVersion))
        assertEquals(DataAudit.REASON_RATING, refused.reasonCode)
        assertEquals(sensitive.id.toString(), ratingThen?.entry?.payload?.obj("after")?.string("levelId"))
        assertEquals(internal.id.toString(), ratingAfter?.entry?.payload?.obj("after")?.string("levelId"))
        assertEquals(null, search.definitionAt(investigator, rating, 0))
    }
}
