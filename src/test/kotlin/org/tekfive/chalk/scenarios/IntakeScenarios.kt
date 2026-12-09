package org.tekfive.chalk.scenarios

import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.data.DataSubject
import org.tekfive.chalk.audit.data.FieldRef
import org.tekfive.chalk.classification.DataTypeTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class IntakeScenarios : Scenario() {
    @Test
    fun `a value a pipeline found is the value the record is later found by, with everyone who touched it`() {
        val intake = pipeline("Intake", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val values = mapOf(
            "patient.ssn" to "536-90-4399",
            "patient.contact" to "Send the results to m.okafor@example.test before Friday.",
        )
        val billing = counterparty("synthetic-billing")

        val record = audit.bringIn(clerk, importType.ref("import-1"), intake.classify(values), values)
        audit.access(clinician, listOf(DataSubject(record.id, setOf("patient.ssn"))), runType.ref("run-1"))
        audit.disclose(operator, billing, listOf(DataSubject(record.id))) { }
        relay()
        val found = search.byValue(investigator, dataType(DataTypeTemplate.US_SSN), "536 90 4399")
        val sent = search.distributionOf(investigator, record.id)

        assertEquals(setOf(record.id), found.recordIds)
        assertEquals(
            listOf(EventType.ENTERED, EventType.ACCESSED, EventType.DISCLOSED, EventType.DISCLOSED),
            found.result.entries.map { it.entry.eventType },
        )
        assertEquals(listOf(clerk, clinician, operator, operator), found.result.entries.map { it.entry.actor })
        assertEquals(setOf(billing), sent.fieldsByCounterparty().keys)
        assertEquals(
            setOf("patient.ssn", "patient.contact"),
            sent.fieldsByCounterparty().getValue(billing).map { it.path }.toSet(),
        )
        assertEquals(true, chainVerifier.verify().isIntact)
        assertEquals(true, trackingVerifier.verify().isIntact)
    }

    @Test
    fun `a value added to a record after it came in is found and changed like one that came in with it`() {
        val intake = pipeline("Intake", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val ssn = dataType(DataTypeTemplate.US_SSN)
        val first = mapOf("patient.contact" to "m.okafor@example.test")
        val later = mapOf("patient.ssn" to "536-90-4399")

        val record = audit.bringIn(clerk, importType.ref("import-1"), intake.classify(first), first)
        val before = search.byValue(investigator, ssn, "536-90-4399")
        clock.now = day(1)
        audit.addValues(clinician, record.id, intake.classify(later), later)
        audit.changeValue(clerk, FieldRef(record.id, "patient.ssn"), "536-90-4400")
        relay()
        val old = search.byValue(investigator, ssn, "536-90-4399")
        val new = search.byValue(investigator, ssn, "536-90-4400")

        assertEquals(emptySet<UUID>(), before.recordIds)
        assertEquals(listOf(setOf(record.id), setOf(record.id)), listOf(old.recordIds, new.recordIds))
        assertEquals(
            listOf(EventType.ENTERED, EventType.VALUE_ADDED, EventType.VALUE_CHANGED),
            new.result.entries.map { it.entry.eventType },
        )
        assertEquals(listOf(clerk, clinician, clerk), new.result.entries.map { it.entry.actor })
        assertEquals(true, chainVerifier.verify().isIntact)
        assertEquals(true, trackingVerifier.verify().isIntact)
    }
}
