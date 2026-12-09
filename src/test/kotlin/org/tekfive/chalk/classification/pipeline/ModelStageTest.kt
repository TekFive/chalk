package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.model.ModelAnalysis
import org.tekfive.chalk.classification.model.ModelMatch
import org.tekfive.chalk.classification.model.ModelProvider
import org.tekfive.chalk.classification.model.ModelRequest
import org.tekfive.chalk.classification.model.ModelUnavailable
import org.tekfive.chalk.classification.model.StubWorker
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.tekfive.jfk.Json
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ModelStageTest {
    private val now = Instant.parse("2026-03-01T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val person = UUID(0, 1)
    private val location = UUID(0, 2)
    private val ssn = UUID(0, 3)

    /** Answers with what the test prepared and remembers what it was asked. */
    private class FakeModels(
        override val manifestDigest: String = "manifest-1",
        private val answer: (ModelRequest) -> ModelAnalysis,
    ) : ModelProvider() {
        val requests = mutableListOf<ModelRequest>()

        override fun analyze(request: ModelRequest): ModelAnalysis {
            requests += request
            return answer(request)
        }
    }

    private fun modelStage(
        threshold: Double,
        isPrompted: Boolean = true,
        manifestDigest: String = "manifest-1",
    ): StageDefinition {
        val labels = listOf(
            StageModelLabel("person", person, "PERSON"),
            StageModelLabel("address", location, "LOCATION"),
            StageModelLabel("postal code", location, "LOCATION"),
        )
        val model = StageModel("gliner", 0.3, isPrompted, manifestDigest, labels)
        return StageDefinition("Names", threshold, emptyList(), StageKind.MODEL, model)
    }

    private fun definition(vararg stages: StageDefinition): PipelineDefinition {
        return PipelineDefinition(UUID.randomUUID(), "Test", 5, 0.35, 0.4, stages.toList())
    }

    private fun found(vararg matches: ModelMatch, failed: Set<Int> = emptySet()): (ModelRequest) -> ModelAnalysis {
        return { ModelAnalysis(matches.toList(), failed) }
    }

    @Test
    fun `a model stage states the data type of each label that reaches the threshold`() {
        val models = FakeModels(
            answer = found(
                ModelMatch(0, 0, 3, "person", 0.9),
                ModelMatch(0, 0, 3, "person", 0.7),
                ModelMatch(1, 0, 5, "address", 0.6),
                ModelMatch(1, 6, 11, "postal code", 0.4),
                ModelMatch(1, 0, 5, "organization", 0.99),
            ),
        )
        val classifier = PipelineClassifier(definition(modelStage(0.5)), "digest-1", clock, models)

        val result = classifier.classify(mapOf("note" to "Ada lives here", "city" to "Paris 75001", "empty" to " "))

        val fields = result.fields.associate { (it.path to it.dataTypeId) to it.source }
        assertEquals(
            mapOf(
                ("note" to person) to ClassificationSource.Detected("digest-1", "gliner/person", 0.9, now),
                ("city" to location) to ClassificationSource.Detected("digest-1", "gliner/address", 0.6, now),
            ),
            fields,
        )
        assertTrue(result.isComplete)
    }

    @Test
    fun `a prompted model is given the stage's labels and a fixed one is given none`() {
        val prompted = FakeModels(answer = found())
        val fixed = FakeModels(answer = found())

        PipelineClassifier(definition(modelStage(0.5)), "d", clock, prompted).classify(mapOf("a" to "x", "b" to "y"))
        val fixedStage = modelStage(0.5, isPrompted = false)
        PipelineClassifier(definition(fixedStage), "d", clock, fixed).classify(mapOf("a" to "x"))

        val request = prompted.requests.single()
        assertEquals("gliner", request.modelKey)
        assertEquals(0.3, request.candidateThreshold)
        assertEquals(listOf("person", "address", "postal code"), request.labels)
        assertEquals(listOf(0 to "x", 1 to "y"), request.units.map { it.unitId to it.text })
        assertEquals(emptyList<String>(), fixed.requests.single().labels)
    }

    @Test
    fun `a model is sent the content that can hold sentences and not page headers or file properties`() {
        val models = FakeModels(answer = found(ModelMatch(1, 0, 3, "person", 0.9)))
        val classifier = PipelineClassifier(definition(modelStage(0.5)), "d", clock, models)

        val inspection = classifier.inspect(
            listOf(
                ContentPart("header", "Prepared by Ada", ContentKind.DOCUMENT_HEADER, page = 1),
                ContentPart("p1.b1", "The first block", ContentKind.DOCUMENT_BODY, page = 1),
                ContentPart("author", "Ada", ContentKind.DOCUMENT_PROPERTY),
                ContentPart("p1.b2", "Ada wrote this", ContentKind.DOCUMENT_BODY, page = 1),
            ),
        )

        assertEquals(listOf("The first block", "Ada wrote this"), models.requests.single().units.map { it.text })
        assertEquals(setOf("p1.b2"), inspection.classified.paths)
    }

    @Test
    fun `a model that gives no answer is named as the gap of each part it would have read`() {
        val models = FakeModels(answer = { throw ModelUnavailable("The model worker gave no answer.") })
        val classifier = PipelineClassifier(definition(modelStage(0.5)), "d", clock, models)

        val inspection = classifier.inspect(
            listOf(
                ContentPart("header", "Prepared by Ada", ContentKind.DOCUMENT_HEADER, page = 1),
                ContentPart("p1.b1", "Ada wrote this", ContentKind.DOCUMENT_BODY, page = 1),
            ),
        )

        val gaps = inspection.coverage.gaps.map { Triple(it.path, it.page, it.reason) }
        assertEquals(listOf(Triple("p1.b1", 1, GapReason.MODEL_UNAVAILABLE)), gaps)
        assertEquals(false, inspection.classified.isComplete)
    }

    @Test
    fun `a value the model failed on leaves the result incomplete and states nothing for it`() {
        val models = FakeModels(
            answer = found(ModelMatch(0, 0, 3, "person", 0.9), ModelMatch(1, 0, 3, "person", 0.9), failed = setOf(0)),
        )
        val classifier = PipelineClassifier(definition(modelStage(0.5)), "digest-1", clock, models)

        val result = classifier.classify(mapOf("first" to "Ada", "second" to "Bob"))

        assertEquals(setOf("second"), result.paths)
        assertFalse(result.isComplete)
    }

    @Test
    fun `a model that gives no answer leaves the result incomplete and keeps what recognizers found`() {
        val template = DataTypeTemplate.US_SSN
        val recognizers = StageDefinition(
            "Identifiers",
            0.5,
            listOf(StageDataType(ssn, template.name, template.contextTerms, template.recognizers)),
        )
        val models = FakeModels(answer = { throw ModelUnavailable("A model worker failed.") })
        val classifier = PipelineClassifier(definition(recognizers, modelStage(0.5)), "digest-1", clock, models)

        val result = classifier.classify(mapOf("ssn" to "536-90-4399"))

        assertEquals(setOf(ssn), result.dataTypeIds)
        assertFalse(result.isComplete)
    }

    @Test
    fun `a version with a model stage needs a provider that runs the same manifest`() {
        val definition = definition(modelStage(0.5, manifestDigest = "manifest-1"))

        assertThrows(IllegalArgumentException::class.java) { PipelineClassifier(definition, "d", clock) }
        assertThrows(IllegalStateException::class.java) {
            PipelineClassifier(definition, "d", clock, FakeModels(manifestDigest = "manifest-2", answer = found()))
        }
    }

    @Test
    fun `a model stage survives being stored as text`() {
        val text = definition(modelStage(0.5)).toJsonString()

        val restored = PipelineDefinition.fromJson(Json.parse(text).reqObj)

        val models = FakeModels(answer = found(ModelMatch(0, 0, 3, "address", 0.8)))
        val result = PipelineClassifier(restored, "digest-2", clock, models).classify(mapOf("home" to "12 Elm"))
        assertEquals(setOf(location), result.dataTypeIds)
        assertEquals(listOf("person", "address", "postal code"), models.requests.single().labels)
    }

    @Test
    fun `a stage that does not fit its kind is refused`() {
        val stage = modelStage(0.5)
        val withoutModel = StageDefinition("Names", 0.5, emptyList(), StageKind.MODEL, null)
        val recognizersWithModel = StageDefinition("Names", 0.5, emptyList(), StageKind.RECOGNIZERS, stage.model)
        val models = FakeModels(answer = found())

        for (broken in listOf(withoutModel, recognizersWithModel)) {
            assertThrows(IllegalArgumentException::class.java) {
                PipelineClassifier(definition(broken), "d", clock, models)
            }
        }
    }

    @Test
    fun `a model stage classifies through a real worker process`() {
        assumeTrue(StubWorker.isAvailable, "python3 3.10 or newer is needed to run the worker")
        StubWorker.pool().use { workers ->
            val model = StageModel(
                key = "spacy",
                candidateThreshold = 0.85,
                isPrompted = false,
                manifestDigest = workers.manifestDigest,
                labels = listOf(StageModelLabel("PERSON", person, "PERSON")),
            )
            val stage = StageDefinition("Names", 0.5, emptyList(), StageKind.MODEL, model)

            val result = PipelineClassifier(definition(stage), "digest-1", clock, workers)
                .classify(mapOf("note" to "Seen by Alice today", "other" to "nothing"))

            assertEquals(
                listOf(Triple("note", person, ClassificationSource.Detected("digest-1", "spacy/PERSON", 0.85, now))),
                result.fields.map { Triple(it.path, it.dataTypeId, it.source) },
            )
            assertTrue(result.isComplete)
        }
    }
}
