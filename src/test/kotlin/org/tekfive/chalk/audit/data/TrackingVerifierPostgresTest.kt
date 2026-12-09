package org.tekfive.chalk.audit.data

import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.FieldClassification
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class TrackingVerifierPostgresTest : BatchAuditFixture() {
    private fun filteredCopy(from: DataRecord, kept: List<Boolean>): DataRecord {
        val edges = listOf(LineageEdge("patient.ssn", FieldRef(from.id, "patient.ssn"), "copy"))
        val outputs = ClassifiedData(listOf(FieldClassification("patient.ssn", ssn.id, reviewer)))
        val rows = mapOf(from.id to RowMap.Filter(kept))
        return audit.deriveBatch(clerk, runType.ref("run-1"), edges, outputs, kept.count { it }, rows)
    }

    @Test
    fun `tracking that matches its entries is intact, and an entry without detail is counted apart`() {
        val batch = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        clock.now = day(20)
        filteredCopy(batch, listOf(true, false))
        relay.run()
        val verifier = TrackingVerifier(dataChain, handle)

        val whole = verifier.verify()
        clock.now = day(40)
        entries.prune(operator, setOf(EventType.ENTERED), day(1))
        val afterPruning = verifier.verify()

        assertEquals(listOf(true, true), listOf(whole.isIntact, afterPruning.isIntact))
        assertEquals(listOf(2L, 0L), listOf(whole.entriesChecked, whole.entriesWithoutDetail))
        assertEquals(listOf(1L, 1L), listOf(afterPruning.entriesChecked, afterPruning.entriesWithoutDetail))
    }

    @Test
    fun `a row pointed at another subject and a changed row map are each found`() {
        val batch = patientRows(listOf("MR-1001" to "900-12-3456", "MR-1002" to "900-65-4321"))
        val copy = filteredCopy(batch, listOf(true, false))
        val untouched = patientRows(listOf("MR-1003" to "900-11-2222"))
        relay.run()

        handle.transaction {
            val swapped = checkNotNull(RecordSubjects.find(batch.id)).reversed()
            RecordSubjects.update({ RecordSubjects.recordId eq batch.id }) {
                it[numbers] = PackedNumbers.pack(swapped)
            }
            RecordLinks.update({ RecordLinks.outputRecordId eq copy.id }) {
                it[map] = RowMap.Filter(listOf(false, true)).pack()
            }
        }
        val found = TrackingVerifier(dataChain, handle).verify()

        assertEquals(listOf(batch.id, copy.id), found.mismatches.map { it.recordId })
        assertEquals(listOf(1L, 2L), found.mismatches.map { it.sequence })
        assertEquals(listOf(3L, false), listOf(found.entriesChecked, found.isTruncated))
        assertEquals(false, untouched.id in found.mismatches.map { it.recordId })
    }
}
