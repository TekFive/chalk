package org.tekfive.chalk.scenarios

import org.tekfive.chalk.audit.data.FieldRef
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class FoundValueScenarios : Scenario() {
    @Test
    fun `a record is found by a value inside its text only when the found values were given with it`() {
        val notes = pipeline("Notes", recognizers(*IN_A_NOTE))
        val text = "Called 206-555-0142 about SSN 536-90-4399 (MRN: 00482913). Reply to m.okafor@example.test."
        val first = mapOf("visit.note" to text)
        val second = mapOf("visit.note" to "Left a message at 425-555-0187. SSN 536-81-2204 is on the intake form.")

        val found = audit.foundValues()
        val classified = notes.inspect(first, found).classified
        val withFound = audit.bringIn(clerk, importType.ref("note-1"), classified, first, found = found)
        audit.bringIn(clerk, importType.ref("note-2"), notes.classify(second), second)
        relay()

        assertEquals(4, found.count)
        assertEquals(
            listOf(setOf(withFound.id), setOf(withFound.id), setOf(withFound.id), setOf(withFound.id)),
            listOf(
                recordsWith(DataTypeTemplate.US_SSN, "536 90 4399"),
                recordsWith(DataTypeTemplate.PHONE_NUMBER, "(206) 555-0142"),
                recordsWith(DataTypeTemplate.EMAIL_ADDRESS, "M.Okafor@example.test"),
                recordsWith(DataTypeTemplate.MEDICAL_RECORD_NUMBER, "00482913"),
            ),
        )
        assertEquals(emptySet<UUID>(), recordsWith(DataTypeTemplate.US_SSN, "536-81-2204"))
        assertEquals(
            listOf(FieldRef(withFound.id, "visit.note")),
            search.byValue(investigator, dataType(DataTypeTemplate.US_SSN), "536-90-4399").matches.map { it.field },
        )
        assertEquals(true, chainVerifier.verify().isIntact)
        assertEquals(true, trackingVerifier.verify().isIntact)
    }

    @Test
    fun `replacing a text ends the values found in the old text and starts the ones found in the new`() {
        val notes = pipeline("Notes", recognizers(*IN_A_NOTE))
        val written = mapOf("visit.note" to "Patient gave SSN 536-90-4399 at the desk.")
        val corrected = "Patient gave SSN 536-81-2204 at the desk."
        val before = audit.foundValues()
        val record = audit.bringIn(
            clerk,
            importType.ref("note-1"),
            notes.inspect(written, before).classified,
            written,
            found = before,
        )

        clock.now = day(2)
        val after = audit.foundValues()
        notes.inspect(mapOf("visit.note" to corrected), after)
        audit.changeValue(clerk, FieldRef(record.id, "visit.note"), corrected, found = after)
        relay()

        val old = search.byValue(investigator, dataType(DataTypeTemplate.US_SSN), "536-90-4399").matches
        val new = search.byValue(investigator, dataType(DataTypeTemplate.US_SSN), "536-81-2204").matches
        assertEquals(listOf(day(2)), old.map { it.heldUntil })
        assertEquals(listOf(day(2) to null), new.map { it.heldFrom to it.heldUntil })
        assertEquals(listOf(record.id, record.id), (old + new).map { it.field.recordId })
    }

    @Test
    fun `a document read a page at a time is found by a value on any of its pages`() {
        val documents = pipeline("Documents", recognizers(*IN_A_NOTE))
        val pages = listOf(
            ContentPart("report.body", "Intake summary for the March review.", page = 1),
            ContentPart("report.body", "The claimant's number is 536-90-4399, given by phone.", page = 2),
            ContentPart("report.body", "Questions go to claims.desk@example.test or 206-555-0142.", page = 3),
        )

        val found = audit.foundValues()
        val examination = documents.begin(found)
        for (page in pages) {
            examination.add(listOf(page))
        }
        val classified = examination.finish().classified
        val values = mapOf("report.body" to pages.joinToString("\n") { it.text })
        val record = audit.bringIn(clerk, importType.ref("report-1"), classified, values, found = found)
        relay()

        assertEquals(setOf(record.id), recordsWith(DataTypeTemplate.US_SSN, "536-90-4399"))
        assertEquals(setOf(record.id), recordsWith(DataTypeTemplate.EMAIL_ADDRESS, "claims.desk@example.test"))
        assertEquals(setOf(record.id), recordsWith(DataTypeTemplate.PHONE_NUMBER, "206.555.0142"))
        assertEquals(0, found.passedOver)
    }

    private fun recordsWith(template: DataTypeTemplate, value: String): Set<UUID> {
        return search.byValue(investigator, dataType(template), value).recordIds
    }

    private companion object {
        val IN_A_NOTE = arrayOf(
            DataTypeTemplate.US_SSN,
            DataTypeTemplate.PHONE_NUMBER,
            DataTypeTemplate.EMAIL_ADDRESS,
            DataTypeTemplate.MEDICAL_RECORD_NUMBER,
        )
    }
}
