package org.tekfive.chalk.audit.data

import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.FieldClassification
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class RecordPrunerPostgresTest : BatchAuditFixture() {
    @Test
    fun `tracking of a record goes once its entries lost their detail, and a subject goes with its last record`() {
        val first = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        clock.now = day(10)
        val second = patientRows(listOf("MR-1002" to "900-65-4321"))
        relay.run()
        val known = subjectNumbers("MR-1001", "MR-1002")

        clock.now = day(40)
        val withDetail = records.prune(operator)
        entries.prune(operator, setOf(EventType.ENTERED), day(1))
        val removed = records.prune(operator)
        val again = records.prune(operator)
        relay.run()

        assertEquals(listOf(0, 1, 0), listOf(withDetail, removed, again).map { it.records })
        assertEquals(listOf(0, 1, 0), listOf(withDetail, removed, again).map { it.subjects })
        assertEquals(listOf(null, known[1]), subjectNumbers("MR-1001", "MR-1002"))
        val left = handle.transaction { DataRecord.findByIds(listOf(first.id, second.id)) }
        assertEquals(listOf(second.id), left.map { it.id })
        val gone = search.byValue(investigator, ssn, "900-12-3456")
        val kept = search.byValue(investigator, ssn, "900-65-4321")
        assertEquals(listOf(emptySet(), setOf(second.id)), listOf(gone.recordIds, kept.recordIds))
        assertEquals(listOf("prune", RecordPruner.ACTION), gone.trace.prunings.map { it.entry.action })
        val entry = gone.trace.prunings.last().entry
        assertEquals(listOf(1L, 1L), listOf("records", "subjects").map { entry.payload?.long(it) })
        assertEquals(operator, entry.actor)
    }

    @Test
    fun `a record in use, and a record another was made from, are kept`() {
        val source = patientRows(listOf("MR-1001" to "900-12-3456"))
        clock.now = day(1)
        val edges = listOf(LineageEdge("patient.ssn", FieldRef(source.id, "patient.ssn"), "copy"))
        val outputs = ClassifiedData(listOf(FieldClassification("patient.ssn", ssn.id, reviewer)))
        val sameRows = mapOf(source.id to RowMap.SameRows)
        val copy = audit.deriveBatch(clerk, runType.ref("run-1"), edges, outputs, 1, sameRows)
        clock.now = day(40)
        audit.access(clerk, listOf(DataSubject(copy.id)))
        relay.run()

        clock.now = day(41)
        entries.prune(operator, setOf(EventType.ENTERED, EventType.DERIVED), day(2))
        val whileInUse = records.prune(operator)
        clock.now = day(80)
        entries.prune(operator, setOf(EventType.ACCESSED), day(41))
        val copyGone = records.prune(operator)
        val sourceGone = records.prune(operator)

        assertEquals(listOf(0, 1, 1), listOf(whileInUse, copyGone, sourceGone).map { it.records })
        assertEquals(listOf(0, 0, 1), listOf(whileInUse, copyGone, sourceGone).map { it.subjects })
        assertEquals(0, handle.transaction { DataRecord.findByIds(listOf(source.id, copy.id)) }.size)
        assertThrows(IllegalArgumentException::class.java) {
            audit.access(clerk, listOf(DataSubject(source.id)))
        }
    }
}
