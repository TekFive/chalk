package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.tekfive.jfk.Json
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class PipelineClassifierTest {
    private val now = Instant.parse("2026-03-01T12:00:00Z")
    private val ssn = idOf(DataTypeTemplate.US_SSN)
    private val card = idOf(DataTypeTemplate.CREDIT_CARD)
    private val email = idOf(DataTypeTemplate.EMAIL_ADDRESS)
    private val phone = idOf(DataTypeTemplate.PHONE_NUMBER)
    private val date = idOf(DataTypeTemplate.DATE_TIME)
    private val mrn = idOf(DataTypeTemplate.MEDICAL_RECORD_NUMBER)
    private val npi = idOf(DataTypeTemplate.US_NPI)
    private val common = listOf(
        DataTypeTemplate.US_SSN,
        DataTypeTemplate.CREDIT_CARD,
        DataTypeTemplate.EMAIL_ADDRESS,
        DataTypeTemplate.PHONE_NUMBER,
        DataTypeTemplate.DATE_TIME,
        DataTypeTemplate.MEDICAL_RECORD_NUMBER,
        DataTypeTemplate.US_NPI,
    ).map { StageDataType(idOf(it), it.name, it.contextTerms, it.recognizers) }

    // Any id will do, as long as one template always gets the same one.
    private fun idOf(template: DataTypeTemplate): UUID {
        return UUID(0, template.id.toLong())
    }

    private fun pattern(name: String, regex: String): Recognizer {
        return Recognizer(name, RecognizerKind.PATTERN, patterns = listOf(ScoredPattern("Code", regex, 0.9)))
    }

    private fun only(vararg recognizers: Recognizer): List<StageDataType> {
        return listOf(StageDataType(UUID.randomUUID(), "TEST", emptyList(), recognizers.toList()))
    }

    private fun definition(threshold: Double, dataTypes: List<StageDataType>): PipelineDefinition {
        return PipelineDefinition(
            pipelineId = UUID.randomUUID(),
            name = "Test",
            contextWindow = 5,
            contextBoost = 0.35,
            contextFloor = 0.4,
            stages = listOf(StageDefinition("All", threshold, dataTypes)),
        )
    }

    private fun classify(
        values: Map<String, String>,
        threshold: Double = 0.5,
        dataTypes: List<StageDataType> = common,
    ): ClassifiedData {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        return PipelineClassifier(definition(threshold, dataTypes), "digest-1", clock).classify(values)
    }

    private fun inspect(values: Map<String, String>): Inspection {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        return PipelineClassifier(definition(threshold = 0.5, common), "digest-1", clock).inspect(values)
    }

    private fun places(finding: FieldFinding): List<String> {
        return finding.spans.map { "${it.start}-${it.end}" }
    }

    @Test
    fun `each place a data type is found is reported once with its position, whatever number of patterns match it`() {
        val text = "SSN 536-12-3456, then SSN 536-65-4321. Write to pat.example@clinic.example."

        val inspection = inspect(mapOf("note" to text))

        val found = inspection.findings.associateBy { it.dataTypeId }
        assertEquals(setOf(ssn, email), found.keys)
        assertEquals(listOf("4-15", "26-37"), places(found.getValue(ssn)))
        assertEquals(2, found.getValue(ssn).count)
        assertEquals(listOf("48-74"), places(found.getValue(email)))
        assertEquals("pat.example@clinic.example", text.substring(48, 74))
        assertEquals(false, found.getValue(ssn).isWholeValue)
        assertEquals(setOf(ssn, email), inspection.classified.dataTypeIds)
    }

    @Test
    fun `a value named by its field alone is reported as a whole value with no position`() {
        val inspection = inspect(mapOf("patient.ssn" to "not on file", "patient.note" to "SSN 536-12-3456"))

        val byPath = inspection.findings.filter { it.dataTypeId == ssn }.associateBy { it.path }
        assertEquals(listOf(true, 0, 0), wholeCountSpans(byPath.getValue("patient.ssn")))
        assertEquals(listOf(false, 1, 1), wholeCountSpans(byPath.getValue("patient.note")))
    }

    private fun wholeCountSpans(finding: FieldFinding): List<Any> {
        return listOf(finding.isWholeValue, finding.count, finding.spans.size)
    }

    @Test
    fun `a value that holds a data type more often than places are kept is still counted in full`() {
        val addresses = (1..150).map { "person$it@clinic.example" }

        val finding = inspect(mapOf("list" to addresses.joinToString(" "))).findings.single()

        assertEquals(150, finding.count)
        assertTrue(finding.spans.size < 150)
        assertEquals("0-22", places(finding).first())
    }

    @Test
    fun `each standard data type is found in a value written the usual way`() {
        val found = classify(
            mapOf(
                "a" to "536-12-3456",
                "b" to "4111 1111 1111 1111",
                "c" to "pat.example@clinic.example",
                "d" to "call (415) 555-0132 after noon",
                "e" to "1984-07-09",
                "f" to "see MRN: A1234567 for history",
                "g" to "provider 1234567893",
            ),
        )

        assertEquals(setOf(ssn), found.dataTypeIdsAt("a"))
        assertEquals(setOf(card), found.dataTypeIdsAt("b"))
        assertEquals(setOf(email), found.dataTypeIdsAt("c"))
        assertEquals(setOf(phone), found.dataTypeIdsAt("d"))
        assertEquals(setOf(date), found.dataTypeIdsAt("e"))
        assertEquals(setOf(mrn), found.dataTypeIdsAt("f"))
        assertEquals(setOf(npi), found.dataTypeIdsAt("g"))
        assertTrue(found.isComplete)
    }

    @Test
    fun `ordinary text and numbers are given no data type`() {
        val found = classify(
            mapOf(
                "note" to "Follow up in two weeks about the knee.",
                "count" to "42",
                "reference" to "536123456",
                "blank" to "  ",
            ),
        )

        assertEquals(emptyList<Any>(), found.fields)
        assertTrue(found.isComplete)
    }

    @Test
    fun `a failed checksum drops the match and a passed one makes it certain`() {
        val found = classify(
            mapOf("good" to "4111 1111 1111 1111", "bad" to "4111 1111 1111 1112", "other" to "1234567890"),
            threshold = 0.0,
        )

        val source = found.fields.single { it.path == "good" }.source as ClassificationSource.Detected
        assertEquals(1.0, source.score)
        assertEquals("CreditCardRecognizer/All Credit Cards (weak)", source.detector)
        assertEquals("digest-1", source.classifierVersion)
        assertEquals(now, source.at)
        assertFalse(card in found.dataTypeIdsAt("bad"))
        assertFalse(npi in found.dataTypeIdsAt("other"))
    }

    @Test
    fun `a context term before the match or in the field name raises a weak match over the threshold`() {
        val found = classify(
            mapOf(
                "comment" to "patient SSN 536123456 confirmed",
                "socialNumber" to "536123456",
                "order" to "order 536123456 confirmed",
                "far" to "ssn was asked about, then much later the number given in passing was 536123456",
            ),
            threshold = 0.4,
        )

        assertEquals(setOf(ssn), found.dataTypeIdsAt("comment"))
        assertEquals(setOf(ssn), found.dataTypeIdsAt("socialNumber"))
        assertEquals(emptySet<UUID>(), found.dataTypeIdsAt("order"))
        assertEquals(emptySet<UUID>(), found.dataTypeIdsAt("far"))
    }

    @Test
    fun `a field name alone classifies the value and only the last part of the path counts`() {
        val found = classify(
            mapOf(
                "patient.homePhone" to "ask at the front desk",
                "patient.contacts[0].email" to "none given",
                "phone.kind" to "landline",
            ),
        )

        assertEquals(setOf(phone), found.dataTypeIdsAt("patient.homePhone"))
        assertEquals(setOf(email), found.dataTypeIdsAt("patient.contacts[0].email"))
        assertEquals(emptySet<UUID>(), found.dataTypeIdsAt("phone.kind"))
    }

    @Test
    fun `a deny list finds its terms only as whole words`() {
        val diagnosis = only(
            Recognizer(
                "Diagnosis terms",
                RecognizerKind.DENY_LIST,
                terms = listOf("HIV", "hepatitis C"),
                termScore = 0.9,
            ),
        )

        val found = classify(
            mapOf("a" to "History of hepatitis c, treated.", "b" to "Tested for hiv.", "c" to "Archived notes"),
            dataTypes = diagnosis,
        )

        assertEquals(setOf("a", "b"), found.paths)
        val source = found.fields.first().source as ClassificationSource.Detected
        assertEquals(0.9, source.score)
        assertEquals("Diagnosis terms/terms", source.detector)
    }

    @Test
    fun `a pattern marked whole value does not match part of a value`() {
        val code = only(
            Recognizer(
                "Badge",
                RecognizerKind.PATTERN,
                patterns = listOf(ScoredPattern("Code", "B[0-9]{5}", 0.9, wholeValue = true)),
            ),
        )

        val found = classify(mapOf("a" to "B12345", "b" to "badge B12345 lost"), dataTypes = code)

        assertEquals(setOf("a"), found.paths)
    }

    @Test
    fun `text longer than one piece is examined whole, and what two pieces share is found once where it is`() {
        val badge = only(pattern("Badge", "B[0-9]{5}"))
        // The first badge lies in the stretch both pieces hold. The second lies past the end of the first piece.
        val text = "${"x ".repeat(49_500)}B11111 ${"y ".repeat(1_500)}B22222 ${"z".repeat(120_000)} B33333"
        val clock = Clock.fixed(now, ZoneOffset.UTC)

        val inspection = PipelineClassifier(definition(0.5, badge), "digest-1", clock).inspect(mapOf("note" to text))

        val finding = inspection.findings.single()
        assertEquals(3, finding.count)
        assertEquals(listOf("99000-99006", "102007-102013", "222015-222021"), places(finding))
        assertEquals(listOf("B11111", "B22222", "B33333"), finding.spans.map { text.substring(it.start, it.end) })
        assertTrue(inspection.classified.isComplete)
        assertEquals(text.length.toLong(), inspection.coverage.characters)
    }

    @Test
    fun `a part a pattern was stopped on is named as a gap and the other parts are still classified`() {
        val slowAndBadge = listOf(
            StageDataType(UUID(0, 901), "SLOW", emptyList(), listOf(pattern("Slow", "(.*a){12}c"))),
            StageDataType(UUID(0, 902), "BADGE", emptyList(), listOf(pattern("Badge", "B[0-9]{5}"))),
        )
        val clock = Clock.fixed(now, ZoneOffset.UTC)

        val inspection = PipelineClassifier(definition(0.5, slowAndBadge), "digest-1", clock).inspect(
            mapOf("a" to "a".repeat(60), "b" to "badge B12345", "c" to "   "),
        )

        val coverage = inspection.coverage
        assertEquals(listOf("a" to GapReason.PATTERN_STOPPED), coverage.gaps.map { it.path to it.reason })
        assertEquals(listOf(2, 1, 0), listOf(coverage.parts, coverage.incompleteParts, coverage.leftOutParts))
        assertEquals(72L, coverage.characters)
        assertFalse(inspection.classified.isComplete)
        assertEquals(setOf("b"), inspection.classified.paths)
    }

    @Test
    fun `content the application leaves out makes the classification incomplete`() {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        val examination = PipelineClassifier(definition(0.5, common), "digest-1", clock).begin()
        examination.add(listOf(ContentPart("p1.b1", "SSN 536-12-3456", ContentKind.DOCUMENT_BODY, page = 1)))
        val before = examination.classified()

        examination.leaveOut(40)
        val inspection = examination.finish()

        assertTrue(before.isComplete)
        assertFalse(inspection.classified.isComplete)
        assertEquals(setOf(ssn), inspection.classified.dataTypeIds)
        val coverage = inspection.coverage
        assertEquals(listOf(1, 0, 40), listOf(coverage.parts, coverage.incompleteParts, coverage.leftOutParts))
    }

    @Test
    fun `a pattern that would run without end is stopped and the result is incomplete`() {
        val slow = only(
            Recognizer(
                "Slow",
                RecognizerKind.PATTERN,
                patterns = listOf(ScoredPattern("Nested", "(.*a){12}c", 0.9)),
            ),
        )

        val found = classify(mapOf("a" to "a".repeat(60)), dataTypes = slow)

        assertFalse(found.isComplete)
        assertEquals(emptyList<Any>(), found.fields)
    }

    @Test
    fun `a definition classifies the same after it is written as text and read back`() {
        val original = definition(0.5, common)
        val restored = PipelineDefinition.fromJson(Json.parse(original.toJsonString()).reqObj)
        val clock = Clock.fixed(now, ZoneOffset.UTC)

        val found = PipelineClassifier(restored, "digest-2", clock).classify(
            mapOf("a" to "4111 1111 1111 1111", "b" to "4111 1111 1111 1112", "ssn" to "unknown"),
        )

        assertEquals(original.toJsonString(), restored.toJsonString())
        assertEquals(setOf(card), found.dataTypeIdsAt("a"))
        assertEquals(emptySet<UUID>(), found.dataTypeIdsAt("b"))
        assertEquals(setOf(ssn), found.dataTypeIdsAt("ssn"))
    }

    @Test
    fun `an expression that does not compile is rejected without quoting it`() {
        val broken = only(
            Recognizer("Broken", RecognizerKind.PATTERN, patterns = listOf(ScoredPattern("Bad", "([0-9]", 0.9))),
        )

        val error = assertThrows(IllegalArgumentException::class.java) {
            classify(mapOf("a" to "1"), dataTypes = broken)
        }

        assertEquals("The expression of 'Broken/Bad' does not compile.", error.message)
    }
}
