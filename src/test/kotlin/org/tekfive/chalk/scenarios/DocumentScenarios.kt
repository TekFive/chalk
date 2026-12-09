package org.tekfive.chalk.scenarios

import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.data.DataRecord
import org.tekfive.chalk.audit.data.DataSubject
import org.tekfive.chalk.audit.data.DisclosureDeniedException
import org.tekfive.chalk.audit.search.SearchNarrowing
import org.tekfive.chalk.classification.DataLabelTemplate
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.chalk.scenarios.accuracy.LabeledDocument
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DocumentScenarios : Scenario() {
    @Test
    fun `a document's own marking decides its level, and a partner rated below that level is refused it`() {
        val controlled = level("Controlled", 365, labels = listOf(DataLabelTemplate.CUI))
        val contacts = recognizers(DataTypeTemplate.EMAIL_ADDRESS, DataTypeTemplate.IP_ADDRESS)
        val documents = pipeline("Documents", markings(), contacts)
        val teammate = counterparty("synthetic-teammate", controlled)
        val vendor = counterparty("synthetic-vendor")

        val marked = bringIn(documents, LabeledDocument.load("cui-performance-work-statement"))
        val unmarked = bringIn(documents, LabeledDocument.load("solicitation-instructions"))
        audit.disclose(operator, teammate, listOf(DataSubject(marked.id))) { }
        audit.disclose(operator, vendor, listOf(DataSubject(unmarked.id))) { }
        assertThrows(DisclosureDeniedException::class.java) {
            audit.disclose(operator, vendor, listOf(DataSubject(marked.id))) { }
        }
        relay()

        val sends = SearchNarrowing(eventTypes = setOf(EventType.DISCLOSED))
        val toTeammate = search.byCounterparty(investigator, teammate, sends).entries.map { it.entry.decision }
        val toVendor = search.byCounterparty(investigator, vendor, sends).entries
        assertEquals(setOf(AuditDecision.ALLOWED), toTeammate.toSet())
        assertEquals(
            listOf(AuditDecision.ALLOWED, AuditDecision.ALLOWED, AuditDecision.DENIED),
            toVendor.map { it.entry.decision },
        )
        assertEquals(setOf(teammate), search.distributionOf(investigator, marked.id).fieldsByCounterparty().keys)
        assertEquals(true, chainVerifier.verify().isIntact)
    }

    /** Examines [document] a page at a time, as an application reads a long file, and brings in what was found. */
    private fun bringIn(classifier: PipelineClassifier, document: LabeledDocument): DataRecord {
        val examination = classifier.begin()
        for (page in document.parts.groupBy { it.page }.values) {
            examination.add(page.map { ContentPart(it.path, it.text, it.kind, it.page) })
        }
        val values = document.parts.associate { it.path to it.text }
        return audit.bringIn(clerk, importType.ref(document.name), examination.finish().classified, values)
    }
}
