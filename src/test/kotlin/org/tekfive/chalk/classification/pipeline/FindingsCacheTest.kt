package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.model.ModelAnalysis
import org.tekfive.chalk.classification.model.ModelMatch
import org.tekfive.chalk.classification.model.ModelProvider
import org.tekfive.chalk.classification.model.ModelRequest
import org.tekfive.chalk.classification.model.ModelUnavailable
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Finds the word "Ada" as a person and counts how often it is asked. It fails while [isDown] is set. */
class CountingModels : ModelProvider() {
    override val manifestDigest = "manifest-1"
    var requests = 0
    var isDown = false

    override fun analyze(request: ModelRequest): ModelAnalysis {
        requests++
        if (isDown) {
            throw ModelUnavailable("The model worker gave no answer.")
        }
        val matches = mutableListOf<ModelMatch>()
        for (unit in request.units) {
            val start = unit.text.indexOf("Ada")
            if (start >= 0) {
                matches += ModelMatch(unit.unitId, start, start + 3, "person", 0.9)
            }
        }
        return ModelAnalysis(matches, emptySet())
    }
}

/** A cache whose entries the test can read and change, as someone with access to its store could. */
private class OpenCache : FindingsCache(ByteArray(32) { 7 }) {
    val entries = HashMap<String, String>()

    override fun read(key: String): String? {
        return entries[key]
    }

    override fun write(key: String, pipelineDigest: String, entry: String) {
        entries[key] = entry
    }
}

class FindingsCacheTest {
    private val clock = Clock.fixed(Instant.parse("2026-03-01T12:00:00Z"), ZoneOffset.UTC)
    private val person = UUID(0, 1)
    private val models = CountingModels()

    private fun classifier(cache: FindingsCache, digest: String = "digest-1"): PipelineClassifier {
        val labels = listOf(StageModelLabel("person", person, "PERSON"))
        val model = StageModel("gliner", 0.3, true, "manifest-1", labels)
        val stage = StageDefinition("Names", 0.5, emptyList(), StageKind.MODEL, model)
        val definition = PipelineDefinition(UUID(0, 9), "Test", 5, 0.35, 0.4, listOf(stage))
        return PipelineClassifier(definition, digest, clock, models, cache)
    }

    private fun block(path: String, text: String, page: Int): ContentPart {
        return ContentPart(path, text, ContentKind.DOCUMENT_BODY, page)
    }

    private fun placesOf(inspection: Inspection): List<String> {
        return inspection.findings.map { finding ->
            val span = finding.spans.single()
            "${finding.path}:${span.page}:${span.start}-${span.end}"
        }
    }

    @Test
    fun `a block examined before is not examined again, wherever in the document it now is`() {
        val classifier = classifier(MemoryFindingsCache(10))

        val first = classifier.inspect(listOf(block("p1.b1", "Signed, Ada", page = 1)))
        val second = classifier.inspect(listOf(block("p9.b4", "Signed, Ada", page = 9)))

        assertEquals(1, models.requests)
        assertEquals(listOf("p1.b1:1:8-11"), placesOf(first))
        assertEquals(listOf("p9.b4:9:8-11"), placesOf(second))
    }

    @Test
    fun `a field under another name and content under another version are examined again`() {
        val cache = MemoryFindingsCache(10)

        classifier(cache).inspect(mapOf("note" to "Signed, Ada"))
        classifier(cache).inspect(mapOf("note" to "Signed, Ada"))
        val sameSoFar = models.requests
        classifier(cache).inspect(mapOf("author" to "Signed, Ada"))
        classifier(cache, digest = "digest-2").inspect(mapOf("note" to "Signed, Ada"))

        assertEquals(listOf(1, 3), listOf(sameSoFar, models.requests))
    }

    @Test
    fun `a part a stage failed on is examined again, and is kept once the stage has run`() {
        val classifier = classifier(MemoryFindingsCache(10))
        models.isDown = true
        val failed = classifier.inspect(mapOf("note" to "Signed, Ada"))
        models.isDown = false

        val examined = classifier.inspect(mapOf("note" to "Signed, Ada"))
        classifier.inspect(mapOf("note" to "Signed, Ada"))

        assertEquals(listOf(false, true), listOf(failed.classified.isComplete, examined.classified.isComplete))
        assertEquals(setOf(person), examined.classified.dataTypeIds)
        assertEquals(2, models.requests)
    }

    @Test
    fun `a full cache lets go of the entry used longest ago`() {
        val classifier = classifier(MemoryFindingsCache(1))

        classifier.inspect(mapOf("note" to "Signed, Ada"))
        classifier.inspect(mapOf("note" to "Signed, Grace"))
        classifier.inspect(mapOf("note" to "Signed, Ada"))

        assertEquals(3, models.requests)
    }

    @Test
    fun `an entry changed where it is stored is not believed`() {
        val cache = OpenCache()
        val classifier = classifier(cache)
        classifier.inspect(mapOf("note" to "Signed, Ada"))
        val key = cache.entries.keys.single()
        // Someone with access to the store empties the findings, so the name would go unreported.
        val seal = cache.entries.getValue(key).substringBefore(":")
        cache.entries[key] = """$seal:{"places":[],"names":[],"markings":[]}"""

        val inspection = classifier.inspect(mapOf("note" to "Signed, Ada"))

        assertEquals(setOf(person), inspection.classified.dataTypeIds)
        assertEquals(2, models.requests)
        assertEquals(false, cache.entries.values.single().contains("Ada"))
    }
}
