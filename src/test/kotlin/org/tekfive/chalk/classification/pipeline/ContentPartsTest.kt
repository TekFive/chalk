package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.tekfive.jfk.Json
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ContentPartsTest {
    private val clock = Clock.fixed(Instant.parse("2026-03-01T12:00:00Z"), ZoneOffset.UTC)
    private val badge = UUID(0, 900)
    private val ssn = UUID(0, DataTypeTemplate.US_SSN.id.toLong())

    private val badgeInHeaders = StageDataType(
        badge,
        "BADGE",
        emptyList(),
        listOf(
            Recognizer(
                "Badge",
                RecognizerKind.PATTERN,
                patterns = listOf(ScoredPattern("Code", "B[0-9]{5}", 0.9)),
                appliesTo = listOf(ContentKind.DOCUMENT_HEADER, ContentKind.DOCUMENT_FOOTER),
            ),
        ),
    )
    private val socialSecurity = DataTypeTemplate.US_SSN.let {
        StageDataType(ssn, it.name, it.contextTerms, it.recognizers)
    }

    private fun classifier(vararg dataTypes: StageDataType): PipelineClassifier {
        val stage = StageDefinition("All", 0.5, dataTypes.toList())
        val definition = PipelineDefinition(UUID.randomUUID(), "Test", 5, 0.35, 0.4, listOf(stage))
        val restored = PipelineDefinition.fromJson(Json.parse(definition.toJsonString()).reqObj)
        return PipelineClassifier(restored, "digest-1", clock)
    }

    @Test
    fun `a recognizer reads only the kinds of content it names, also after its pipeline is stored as text`() {
        val inspection = classifier(badgeInHeaders).inspect(
            listOf(
                ContentPart("header", "Visitor B12345", ContentKind.DOCUMENT_HEADER, page = 1),
                ContentPart("p1.b1", "The badge B12345 was lost.", ContentKind.DOCUMENT_BODY, page = 1),
                ContentPart("footer", "B54321", ContentKind.DOCUMENT_FOOTER, page = 1),
                ContentPart("badge", "B12345"),
            ),
        )

        assertEquals(setOf("header", "footer"), inspection.classified.paths)
    }

    @Test
    fun `a field name says what a field holds and says nothing about a block of a document`() {
        val inspection = classifier(socialSecurity).inspect(
            listOf(
                ContentPart("patient.ssn", "not on file", ContentKind.FIELD),
                ContentPart("People.ssn", "not on file", ContentKind.TABLE_CELL),
                ContentPart("ssn", "not on file", ContentKind.DOCUMENT_BODY),
                ContentPart("ssn.note", "not on file", ContentKind.TEXT),
            ),
        )

        assertEquals(setOf("patient.ssn", "People.ssn"), inspection.classified.paths)
    }

    @Test
    fun `content added a few parts at a time is classified as if given at once, and each place names its page`() {
        val pages = listOf(
            ContentPart("header", "Visitor B12345", ContentKind.DOCUMENT_HEADER, page = 1),
            ContentPart("header", "Visitor B12345 and B77777", ContentKind.DOCUMENT_HEADER, page = 2),
            ContentPart("p2.b1", "Their number is 536-12-3456.", ContentKind.DOCUMENT_BODY, page = 2),
        )
        val classifier = classifier(badgeInHeaders, socialSecurity)

        val examination = classifier.begin()
        examination.add(pages.take(1))
        val afterFirstPage = examination.classified().dataTypeIds
        examination.add(pages.drop(1))
        val inspection = examination.finish()

        assertEquals(setOf(badge), afterFirstPage)
        val atOnce = classifier.inspect(pages)
        assertEquals(atOnce.classified.fields.map { it.path to it.dataTypeId }, fieldsOf(inspection))
        assertEquals(setOf("header" to badge, "p2.b1" to ssn), fieldsOf(inspection).toSet())
        val inHeaders = inspection.findings.single { it.dataTypeId == badge }
        assertEquals(3, inHeaders.count)
        assertEquals(listOf("1:8-14", "2:8-14", "2:19-25"), inHeaders.spans.map { "${it.page}:${it.start}-${it.end}" })
    }

    private fun fieldsOf(inspection: Inspection): List<Pair<String, UUID>> {
        return inspection.classified.fields.map { it.path to it.dataTypeId }
    }
}
