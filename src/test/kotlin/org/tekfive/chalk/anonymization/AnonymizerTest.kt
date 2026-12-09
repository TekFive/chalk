package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.model.ModelAnalysis
import org.tekfive.chalk.classification.model.ModelMatch
import org.tekfive.chalk.classification.model.ModelProvider
import org.tekfive.chalk.classification.model.ModelRequest
import org.tekfive.chalk.classification.pipeline.GapReason
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.chalk.classification.pipeline.PipelineDefinition
import org.tekfive.chalk.classification.pipeline.StageDataType
import org.tekfive.chalk.classification.pipeline.StageDefinition
import org.tekfive.chalk.classification.pipeline.StageKind
import org.tekfive.chalk.classification.pipeline.StageModel
import org.tekfive.chalk.classification.pipeline.StageModelLabel
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The cases the scenarios cannot reach: a stage that fails, a model's answer, and a pipeline whose recognizers are
 * written for the test. No test here needs a database.
 */
class AnonymizerTest {
    private val now = Instant.parse("2027-01-15T08:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val badge = DataType("Badge", null, searchable = false, NormalizationRule.EXACT)
    private val card = DataType("Card", null, searchable = false, NormalizationRule.DIGITS)
    private val person = DataType("Person", null, searchable = false, NormalizationRule.NAME_FOLD)
    private val slow = DataType("Slow", null, searchable = false, NormalizationRule.EXACT)
    private val dataTypes = listOf(badge, card, person, slow)

    private val badgePattern = pattern(badge, "Badge", "B[0-9]{5}")
    private val redactAll = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact()))

    private fun pattern(dataType: DataType, name: String, regex: String): StageDataType {
        val recognizer = Recognizer(name, RecognizerKind.PATTERN, patterns = listOf(ScoredPattern("Code", regex, 0.9)))
        return StageDataType(dataType.id, name.uppercase(), emptyList(), listOf(recognizer))
    }

    private fun recognizers(vararg dataTypes: StageDataType): StageDefinition {
        return StageDefinition("Recognizers", 0.5, dataTypes.toList())
    }

    private fun anonymizer(
        profile: AnonymizationProfile,
        vararg stages: StageDefinition,
        models: ModelProvider? = null,
    ): Anonymizer {
        val definition = PipelineDefinition(UUID.randomUUID(), "Test", 5, 0.35, 0.4, stages.toList())
        return Anonymizer(PipelineClassifier(definition, "digest-1", clock, models), profile, dataTypes)
    }

    /** Answers every request with [matches]. */
    private class FakeModels(private val matches: List<ModelMatch>) : ModelProvider() {
        override val manifestDigest = "manifest-1"

        override fun analyze(request: ModelRequest): ModelAnalysis {
            return ModelAnalysis(matches, emptySet())
        }
    }

    @Test
    fun `content with a part that could not be examined is refused, and nothing is returned`() {
        val anonymizer = anonymizer(redactAll, recognizers(pattern(slow, "Slow", "(.*a){12}c"), badgePattern))

        val refused = assertThrows(IncompleteExamination::class.java) {
            anonymizer.anonymize(mapOf("a" to "a".repeat(60), "b" to "badge B12345"))
        }

        assertEquals(listOf("a" to GapReason.PATTERN_STOPPED), refused.gaps.map { it.path to it.reason })
        assertEquals("Nothing was anonymized, because 1 of the parts could not be fully examined.", refused.message)
    }

    @Test
    fun `a profile that redacts gaps replaces the unexamined part whole and anonymizes the rest`() {
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Redact()),
            onGap = GapAction.REDACT_PART,
        )
        val anonymizer = anonymizer(profile, recognizers(pattern(slow, "Slow", "(.*a){12}c"), badgePattern))

        val anonymized = anonymizer.anonymize(mapOf("a" to "a".repeat(60), "b" to "badge B12345"))

        assertEquals(mapOf("a" to "[NOT EXAMINED]", "b" to "badge [Badge]"), anonymized.values())
        assertEquals(listOf("a" to GapReason.PATTERN_STOPPED), anonymized.gaps.map { it.path to it.reason })
    }

    @Test
    fun `a model's answer that stops inside a word and takes in a space is replaced as whole words`() {
        val label = StageModelLabel("person", person.id, "PERSON")
        val model = StageModel("gliner", 0.3, isPrompted = true, manifestDigest = "manifest-1", labels = listOf(label))
        val stage = StageDefinition("Names", 0.5, emptyList(), StageKind.MODEL, model)
        // Positions 7 to 17 are " Priya Ram": the space before the name and all but the last two letters.
        val models = FakeModels(listOf(ModelMatch(0, 7, 17, "person", 0.9)))

        val anonymizer = anonymizer(redactAll, stage, models = models)
        val anonymized = anonymizer.anonymize(mapOf("note" to "Seen by Priya Raman today."))

        assertEquals(mapOf("note" to "Seen by [Person] today."), anonymized.values())
    }

    @Test
    fun `a stricter method called for inside a value replaces the whole value in place of the field's own`() {
        val byName = Recognizer.forFieldName("Card field", "card")
        val cardField = StageDataType(card.id, "CARD", emptyList(), listOf(byName))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byDataType = mapOf(
                card.id to Treatment(AnonymizationMethod.Mask(keepLast = 4)),
                badge.id to Treatment(AnonymizationMethod.Redact()),
            ),
        )
        val anonymizer = anonymizer(profile, recognizers(cardField, badgePattern))

        val anonymized = anonymizer.anonymize(
            mapOf("payment.card" to "4111 1111 1111 1111", "backup.card" to "4111 1111 1111 1111 B12345"),
        )

        assertEquals(mapOf("payment.card" to "**** **** **** 1111", "backup.card" to "[Badge]"), anonymized.values())
    }

    @Test
    fun `a mask keeps the last characters only when more than that many are hidden`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Mask(keepLast = 4)))
        val values = mapOf(
            "long" to "4111-1111-1111-1234",
            "exact" to "AB12",
            "short" to "7a",
            "accented" to "Zoë Müller",
        )
        val stated = ClassificationSource.Manual("synthetic-admin", now)
        val declared = ClassifiedData(values.keys.map { FieldClassification(it, card.id, stated) })

        val anonymized = anonymizer(profile, recognizers(badgePattern)).anonymize(values, declared)

        assertEquals(
            mapOf("long" to "****-****-****-1234", "exact" to "****", "short" to "**", "accented" to "*** **ller"),
            anonymized.values(),
        )
    }

    @Test
    fun `a profile that names a data type the anonymizer was not given is refused`() {
        val unknown = UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1b00ff")
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byDataType = mapOf(unknown to Treatment(AnonymizationMethod.Redact())),
        )

        val refused = assertThrows(IllegalArgumentException::class.java) {
            anonymizer(profile, recognizers(badgePattern))
        }

        assertEquals("The profile names a data type that is not defined.", refused.message)
    }

    @Test
    fun `removing a data type inside text is refused when the treatment is written`() {
        val refused = assertThrows(IllegalArgumentException::class.java) {
            Treatment(AnonymizationMethod.Remove)
        }

        assertEquals(
            "Remove applies to a whole value. Name another method for the data type inside text.",
            refused.message,
        )
    }
}
