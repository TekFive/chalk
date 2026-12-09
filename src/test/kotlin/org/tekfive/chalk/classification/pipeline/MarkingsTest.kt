package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.DataLabelTemplate
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.tekfive.jfk.Json
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class MarkingsTest {
    private val clock = Clock.fixed(Instant.parse("2026-03-01T12:00:00Z"), ZoneOffset.UTC)
    private val cui = idOf(DataLabelTemplate.CUI)

    private fun idOf(template: DataLabelTemplate): UUID {
        return UUID(1, template.id.toLong())
    }

    /** A pipeline with one markings stage for every label template, stored as text and read back. */
    private fun classifier(): PipelineClassifier {
        val labels = DataLabelTemplate.entries.map { StageLabel(idOf(it), it.name, it.recognizers) }
        val stage = StageDefinition("Markings", 0.5, emptyList(), StageKind.MARKINGS, labels = labels)
        val definition = PipelineDefinition(UUID.randomUUID(), "Test", 5, 0.35, 0.4, listOf(stage))
        val restored = PipelineDefinition.fromJson(Json.parse(definition.toJsonString()).reqObj)
        return PipelineClassifier(restored, "digest-1", clock)
    }

    private fun header(text: String, page: Int = 1): ContentPart {
        return ContentPart("header", text, ContentKind.DOCUMENT_HEADER, page)
    }

    private fun body(text: String, page: Int = 1): ContentPart {
        return ContentPart("p$page.b1", text, ContentKind.DOCUMENT_BODY, page)
    }

    private fun opening(text: String): ContentPart {
        return ContentPart("p1.b1", text, ContentKind.DOCUMENT_OPENING, page = 1)
    }

    private fun statedBy(vararg parts: ContentPart): Set<DataLabelTemplate> {
        val stated = classifier().inspect(parts.toList()).classified.labelIds
        return DataLabelTemplate.entries.filter { idOf(it) in stated }.toSet()
    }

    @Test
    fun `a banner in the page headers states CUI with what it names, and the same line in body text does not count`() {
        val inspection = classifier().inspect(
            listOf(
                header("CUI//SP-CTI/PRVCY//NOFORN", page = 1),
                header("CUI//SP-CTI/PRVCY//NOFORN", page = 2),
                body("The cover sheet was marked\nCUI//SP-CTI\nby the contractor.", page = 2),
            ),
        )

        val finding = inspection.labelFindings.single()
        assertEquals(setOf(cui), inspection.classified.labelIds)
        assertEquals(listOf(true, 2, 2, 1), listOf(finding.isStated, finding.count, finding.pages, finding.mentions))
        assertEquals(setOf("SP-CTI", "PRVCY"), finding.categories)
        assertEquals(setOf("NOFORN"), finding.controls)
        val places = finding.places.map { "${it.path}:${it.page}:${it.start}-${it.end}" }
        assertEquals(listOf("header:1:0-25", "header:2:0-25"), places)
        // Two pages agree, so the banner's 0.9 is raised by the pipeline's boost of 0.35, up to 1.
        assertEquals(1.0, finding.score)
    }

    @Test
    fun `a marking seen only in body text is reported for review and states nothing`() {
        val inspection = classifier().inspect(listOf(body("Each page must be marked\nCUI\nat the top.")))

        val finding = inspection.labelFindings.single()
        assertEquals(emptySet<UUID>(), inspection.classified.labelIds)
        assertEquals(cui, finding.labelId)
        assertEquals(listOf(false, 0, 1), listOf(finding.isStated, finding.count, finding.mentions))
    }

    @Test
    fun `a banner is read however the page spaced it, and a sentence that names CUI is not a banner`() {
        val spaced = classifier().inspect(listOf(header("   CUI  //  SP-CTI   ")))
        val sentence = classifier().inspect(listOf(header("This page discusses CUI handling"), header("cui", page = 2)))

        assertEquals(setOf("SP-CTI"), spaced.labelFindings.single().categories)
        assertEquals("3-18", spaced.labelFindings.single().places.map { "${it.start}-${it.end}" }.single())
        assertEquals(emptyList<LabelFinding>(), sentence.labelFindings)
    }

    @Test
    fun `a designation block states CUI, and a banner with it makes the finding surer`() {
        val block = opening(
            "Controlled by: Office of Synthetic Programs\nCUI Category: PRVCY\n" +
                "Limited Dissemination Control: FEDCON\nPOC: Pat Example, 555-0100",
        )

        val alone = classifier().inspect(listOf(block)).labelFindings.single()
        val withBanner = classifier().inspect(listOf(header("CUI"), block)).labelFindings.single()

        assertEquals(listOf(true, 1, 0.9), listOf(alone.isStated, alone.count, alone.score))
        assertEquals(setOf("PRVCY"), alone.categories)
        assertEquals(setOf("FEDCON"), alone.controls)
        assertEquals(1.0, withBanner.score)
    }

    @Test
    fun `a file property and a line of unstructured text can each carry the banner`() {
        val property = ContentPart("Sensitivity", "CUI//SP-PRVCY", ContentKind.DOCUMENT_PROPERTY)
        val text = ContentPart("file", "CUI\n\nMeeting notes from Tuesday.\n", ContentKind.TEXT)

        assertEquals(setOf(DataLabelTemplate.CUI), statedBy(property))
        assertEquals(setOf(DataLabelTemplate.CUI), statedBy(text))
    }

    @Test
    fun `each kind of marking states its own label`() {
        val warning = "WARNING - This document contains technical data whose export is\nrestricted by the Arms " +
            "Export Control Act (Title 22, U.S.C., Sec 2751, et seq.)"
        val proposal = "This proposal includes data that shall not be\n  disclosed outside the Government"
        val statementC = "DISTRIBUTION STATEMENT C. Distribution authorized to U.S. Government agencies and their " +
            "contractors."

        assertEquals(setOf(DataLabelTemplate.CLASSIFIED), statedBy(header("SECRET//NOFORN")))
        val commingled = statedBy(header("SECRET//CUI//SP-CTI"))
        assertEquals(setOf(DataLabelTemplate.CLASSIFIED, DataLabelTemplate.CUI), commingled)
        assertEquals(setOf(DataLabelTemplate.LIMITED_DISTRIBUTION), statedBy(opening(statementC)))
        assertEquals(setOf(DataLabelTemplate.EXPORT_CONTROLLED), statedBy(body(warning)))
        assertEquals(setOf(DataLabelTemplate.PROPRIETARY), statedBy(opening(proposal)))
        assertEquals(setOf(DataLabelTemplate.PROPRIETARY), statedBy(header("CONFIDENTIAL")))
        assertEquals(setOf(DataLabelTemplate.LEGACY_MARKING), statedBy(header("UNCLASSIFIED//FOUO")))
    }

    @Test
    fun `a public release statement and ordinary headers state no label`() {
        val release = opening("DISTRIBUTION STATEMENT A. Approved for public release: distribution is unlimited.")

        assertEquals(emptySet<DataLabelTemplate>(), statedBy(release, header("Quarterly report"), header("Page 3")))
    }

    @Test
    fun `a recognizer of markings cannot belong to a data type`() {
        val marking = Recognizer.forMarking("Banner", ContentKind.markingZones, ScoredPattern("Line", "CUI", 0.9))
        val dataType = StageDataType(UUID.randomUUID(), "TEST", emptyList(), listOf(marking))
        val stage = StageDefinition("All", 0.5, listOf(dataType))
        val definition = PipelineDefinition(UUID.randomUUID(), "Test", 5, 0.35, 0.4, listOf(stage))

        assertThrows(IllegalArgumentException::class.java) { PipelineClassifier(definition, "digest-1", clock) }
    }
}
