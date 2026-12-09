package org.tekfive.chalk.anonymization

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.prf.PredefinedPrfParameters
import com.google.crypto.tink.prf.PrfConfig
import com.google.crypto.tink.prf.PrfSet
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
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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
    private val birth = DataType("Birthdate", null, searchable = false, NormalizationRule.ISO_DATE)
    private val age = DataType("Age", null, searchable = false, NormalizationRule.EXACT)
    private val dataTypes = listOf(badge, card, person, slow, birth, age)
    private val stated = ClassificationSource.Manual("synthetic-admin", now)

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
        key: AnonymizationKey? = null,
        synthetics: SyntheticValueSource? = null,
    ): Anonymizer {
        val definition = PipelineDefinition(UUID.randomUUID(), "Test", 5, 0.35, 0.4, stages.toList())
        val classifier = PipelineClassifier(definition, "digest-1", clock, models)
        return Anonymizer(classifier, profile, dataTypes, key, synthetics)
    }

    private fun newKey(): AnonymizationKey {
        PrfConfig.register()
        val keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        return AnonymizationKey(keys.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java))
    }

    /** States [dataType] for the whole value at each of [paths], as an application that knows its schema does. */
    private fun declared(dataType: DataType, paths: Collection<String>): ClassifiedData {
        return ClassifiedData(paths.map { FieldClassification(it, dataType.id, stated) })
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
        val anonymized = anonymizer(profile, recognizers(badgePattern)).anonymize(values, declared(card, values.keys))

        assertEquals(
            mapOf("long" to "****-****-****-1234", "exact" to "****", "short" to "**", "accented" to "*** **ller"),
            anonymized.values(),
        )
    }

    @Test
    fun `a mask can keep the start of a value, as for the first digits of a postal code`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Mask(keepFirst = 3)))
        val values = mapOf("zip" to "98101-4421", "short" to "981")

        val anonymized = anonymizer(profile, recognizers(badgePattern)).anonymize(values, declared(card, values.keys))

        assertEquals(mapOf("zip" to "981**-****", "short" to "***"), anonymized.values())
    }

    @Test
    fun `an age is put in a band, the oldest share one band, and only the number in a phrase changes`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Band(width = 10, top = 90)))
        val inText = pattern(age, "Age", "[0-9]+-year-old")
        val values = mapOf(
            "age" to "67",
            "oldest" to "93",
            "eighties" to "86.5",
            "years" to "45",
            "unknown" to "not given",
            "note" to "She is a 67-year-old retired teacher.",
        )

        val anonymized = anonymizer(profile, recognizers(inText)).anonymize(
            values,
            declared(age, listOf("age", "oldest", "eighties", "years", "unknown")),
            types = mapOf("years" to ValueType.NUMBER),
        )

        assertEquals(
            mapOf(
                "age" to "60-69",
                "oldest" to "90+",
                "eighties" to "80-89",
                "years" to "40",
                "unknown" to "[Age]",
                "note" to "She is a 60-69-year-old retired teacher.",
            ),
            anonymized.values(),
        )
    }

    @Test
    fun `a date is cut to its year, as text or as a date, and a value with no year is redacted`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.YearOnly))
        val inText = pattern(birth, "Date", "[0-9]{2}/[0-9]{2}/[0-9]{4}")
        val values = mapOf(
            "born" to "03/14/1984",
            "born_on" to "1984-03-14",
            "season" to "last spring",
            "note" to "Born 03/14/1984 in Riverton.",
        )

        val anonymized = anonymizer(profile, recognizers(inText)).anonymize(
            values,
            declared(birth, listOf("born", "born_on", "season")),
            types = mapOf("born_on" to ValueType.DATE),
        )

        assertEquals(
            mapOf(
                "born" to "1984",
                "born_on" to "1984-01-01",
                "season" to "[Birthdate]",
                "note" to "Born 1984 in Riverton.",
            ),
            anonymized.values(),
        )
    }

    @Test
    fun `a value that is not a date cannot be moved, so it is redacted, or removed where it must stay a date`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Shift(maxDays = 30)))
        val values = mapOf("seen" to "sometime in March", "seen_on" to "sometime in March")

        val anonymized = anonymizer(profile, recognizers(badgePattern), key = newKey()).anonymize(
            values,
            declared(birth, values.keys),
            types = mapOf("seen_on" to ValueType.DATE),
        )

        assertEquals(mapOf("seen" to "[Birthdate]"), anonymized.values())
    }

    @Test
    fun `a date in numbers is read month first, unless its first number can only be a day`() {
        val monthFirst = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Shift(maxDays = 30)))
        val dayFirst = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Shift(maxDays = 30, isDayFirst = true)),
        )
        val key = newKey()
        val values = mapOf(
            "in_doubt" to "03/04/2027",
            "march_4" to "2027-03-04",
            "april_3" to "2027-04-03",
            "day_13_first" to "13/01/2027",
            "month_1_first" to "01/13/2027",
            "january_13" to "2027-01-13",
        )
        val stated = declared(birth, values.keys)

        val byMonth = anonymizer(monthFirst, recognizers(badgePattern), key = key).anonymize(values, stated).values()
        val byDay = anonymizer(dayFirst, recognizers(badgePattern), key = key).anonymize(values, stated).values()

        val monthThenDay = DateTimeFormatter.ofPattern("MM/dd/uuuu")
        val dayThenMonth = DateTimeFormatter.ofPattern("dd/MM/uuuu")
        val january13 = LocalDate.parse(byMonth.getValue("january_13"))
        assertEquals(
            LocalDate.parse(byMonth.getValue("march_4")),
            LocalDate.parse(byMonth.getValue("in_doubt"), monthThenDay),
        )
        assertEquals(
            LocalDate.parse(byDay.getValue("april_3")),
            LocalDate.parse(byDay.getValue("in_doubt"), dayThenMonth),
        )
        assertEquals(
            listOf(january13, january13, january13, january13),
            listOf(
                LocalDate.parse(byMonth.getValue("day_13_first"), dayThenMonth),
                LocalDate.parse(byMonth.getValue("month_1_first"), monthThenDay),
                LocalDate.parse(byDay.getValue("day_13_first"), dayThenMonth),
                LocalDate.parse(byDay.getValue("month_1_first"), monthThenDay),
            ),
        )
        assertEquals(false, january13 == LocalDate.parse("2027-01-13"))
    }

    @Test
    fun `a number that must stay a number gets a pseudonym of digits, the same one each time`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Pseudonym()))
        val anonymizer = anonymizer(profile, recognizers(badgePattern), key = newKey())
        val values = mapOf("member" to "536904399", "other" to "536812204")
        val types = mapOf("member" to ValueType.NUMBER, "other" to ValueType.NUMBER)

        val first = anonymizer.anonymize(values, declared(card, values.keys), types).values()
        val second = anonymizer.anonymize(values, declared(card, values.keys), types).values()

        val member = first.getValue("member")
        assertEquals(first, second)
        assertEquals(listOf(true, true), first.values.map { Regex("[1-9][0-9]{8}").matches(it) })
        assertEquals(listOf(false, false), listOf(member == "536904399", member == first.getValue("other")))
    }

    @Test
    fun `a source with one value to give serves the first original, and the next gets a pseudonym`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Synthetic))
        val oneName = SyntheticValueSource { "Alex Kim" }
        val anonymizer = anonymizer(profile, recognizers(badgePattern), key = newKey(), synthetics = oneName)
        val values = mapOf("first" to "Imani Okafor", "second" to "Priya Raman", "third" to "IMANI  OKAFOR")
        val mapping = AnonymizationMapping()

        val anonymized = anonymizer.anonymize(values, declared(person, values.keys), mapping = mapping).values()

        assertEquals(listOf("Alex Kim", "Alex Kim"), listOf(anonymized["first"], anonymized["third"]))
        assertEquals(true, Regex("Person-[0-9A-F]{8}").matches(anonymized.getValue("second")))
        assertEquals("Imani Okafor met Priya Raman.", mapping.restore("Alex Kim met ${anonymized["second"]}."))
    }

    @Test
    fun `a made-up value that is blank or is the original is turned down for a pseudonym`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Synthetic))
        val echo = SyntheticValueSource { request ->
            if (request.shape.words == 2) {
                "imani okafor"
            } else {
                "  "
            }
        }
        val anonymizer = anonymizer(profile, recognizers(badgePattern), key = newKey(), synthetics = echo)
        val values = mapOf("full" to "Imani Okafor", "given" to "Imani")

        val anonymized = anonymizer.anonymize(values, declared(person, values.keys)).values()

        assertEquals(listOf(true, true), anonymized.values.map { Regex("Person-[0-9A-F]{8}").matches(it) })
    }

    @Test
    fun `a profile with a method that needs a key is refused when no key is given`() {
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Pseudonym()))

        val refused = assertThrows(IllegalArgumentException::class.java) {
            anonymizer(profile, recognizers(badgePattern))
        }

        assertEquals("The profile names a method that needs an anonymization key, and none was given.", refused.message)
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
