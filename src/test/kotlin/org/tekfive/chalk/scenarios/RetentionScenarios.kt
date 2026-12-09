package org.tekfive.chalk.scenarios

import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.data.RecordPruner
import org.tekfive.chalk.classification.DataTypeTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class RetentionScenarios : Scenario() {
    @Test
    fun `what a pipeline finds decides the level, and the level decides how long the history is kept`() {
        level("Protected", 365, dataTypes = listOf(DataTypeTemplate.US_MBI))
        val intake = pipeline("Intake", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.US_MBI))
        val shortLived = mapOf("patient.ssn" to "536-90-4399")
        val longLived = mapOf("beneficiary.mbi" to "1EG4-TE5-MK73")
        val source = importType.ref("import-1")
        audit.bringIn(clerk, source, intake.classify(shortLived), shortLived)
        clock.now = day(10)
        val second = audit.bringIn(clerk, source, intake.classify(longLived), longLived)
        relay()

        clock.now = day(60)
        val entered = setOf(EventType.ENTERED)
        val pruned = entryPruner.prune(operator, entered, day(5))
        val removed = recordPruner.prune(operator)
        relay()
        val gone = search.byValue(investigator, dataType(DataTypeTemplate.US_SSN), "536-90-4399")
        val kept = search.byValue(investigator, dataType(DataTypeTemplate.US_MBI), "1EG4TE5MK73")

        assertEquals(listOf(1, 1), listOf(pruned.removed, removed.records))
        assertEquals(listOf(emptySet<UUID>(), setOf(second.id)), listOf(gone.recordIds, kept.recordIds))
        assertEquals(listOf("prune", RecordPruner.ACTION), gone.trace.prunings.map { it.entry.action })
        assertEquals(listOf(EventType.ENTERED), kept.result.entries.map { it.entry.eventType })
        assertEquals(clerk, kept.result.entries.single().entry.actor)
        assertThrows(IllegalArgumentException::class.java) { entryPruner.prune(operator, entered, day(15)) }
        assertEquals(true, chainVerifier.verify().isIntact)
    }
}
