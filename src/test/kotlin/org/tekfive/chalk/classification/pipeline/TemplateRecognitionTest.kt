package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataTypeTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

class TemplateRecognitionTest {
    private val templates = DataTypeTemplate.entries.associateBy { UUID(0, it.id.toLong()) }

    private val classifier: PipelineClassifier by lazy {
        val dataTypes = templates.map { (id, template) ->
            StageDataType(id, template.name, template.contextTerms, template.recognizers)
        }
        val definition = PipelineDefinition(
            pipelineId = UUID.randomUUID(),
            name = "Everything",
            contextWindow = 5,
            contextBoost = 0.35,
            contextFloor = 0.4,
            stages = listOf(StageDefinition("All", 0.5, dataTypes)),
        )
        PipelineClassifier(definition, "digest", Clock.systemUTC())
    }

    private fun templatesAt(result: ClassifiedData, path: String): Set<DataTypeTemplate> {
        return result.dataTypeIdsAt(path).map { templates.getValue(it) }.toSet()
    }

    /** The templates stated for [value] at a path whose name says nothing. */
    private fun found(value: String): Set<DataTypeTemplate> {
        val result = classifier.classify(mapOf("x" to value))
        assertTrue(result.isComplete)
        return templatesAt(result, "x")
    }

    @Test
    fun `no two templates share an id or a name`() {
        val all = DataTypeTemplate.entries

        assertEquals(all.size, all.map { it.id }.toSet().size)
        assertEquals(all.size, all.map { it.displayName.lowercase() }.toSet().size)
    }

    @Test
    fun `identifiers with a check digit are found only when it is correct`() {
        assertTrue(DataTypeTemplate.IBAN_CODE in found("pay to GB82 WEST 1234 5698 7654 32 today"))
        assertEquals(emptySet<DataTypeTemplate>(), found("pay to GB82 WEST 1234 5698 7654 33 today"))
        assertTrue(DataTypeTemplate.UK_NHS in found("943 476 5919"))
        assertTrue(DataTypeTemplate.UK_NHS !in found("943 476 5918"))
        assertTrue(DataTypeTemplate.ABA_ROUTING_NUMBER in found("routing 021000021"))
        assertTrue(DataTypeTemplate.ABA_ROUTING_NUMBER !in found("routing 021000022"))
        assertTrue(DataTypeTemplate.CRYPTO in found("send to 1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"))
        assertTrue(DataTypeTemplate.CRYPTO !in found("send to 1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNb"))
    }

    @Test
    fun `network addresses, links and secrets are found in text`() {
        assertTrue(DataTypeTemplate.IP_ADDRESS in found("connected from 192.0.2.44 at noon"))
        assertTrue(DataTypeTemplate.IP_ADDRESS !in found("version 300.1.2.999 released"))
        assertTrue(DataTypeTemplate.MAC_ADDRESS in found("device 00:1B:44:11:3A:B7 joined"))
        assertTrue(DataTypeTemplate.URL in found("see https://portal.clinic.example/visits/12 for details"))
        assertTrue(DataTypeTemplate.AWS_ACCESS_KEY_ID in found("key AKIAIOSFODNN7EXAMPLE was rotated"))
        assertTrue(DataTypeTemplate.PRIVATE_KEY in found("-----BEGIN PRIVATE KEY-----\nMIIEvQ\n-----END PRIVATE KEY-----"))
    }

    @Test
    fun `clinical codes and sensitive terms are found in text`() {
        assertTrue(DataTypeTemplate.ICD_10_CM_CODE in found("ICD-10: E11.9"))
        assertTrue(DataTypeTemplate.HIV_STATUS in found("Patient is HIV positive."))
        assertTrue(DataTypeTemplate.BLOOD_TYPE in found("blood type: O negative"))
        assertTrue(DataTypeTemplate.US_MBI in found("Medicare 1EG4-TE5-MK73"))
    }

    @Test
    fun `a template without recognizers is still classified by nothing and plain text stays unclassified`() {
        assertEquals(emptySet<DataTypeTemplate>(), found("Follow up in two weeks about the knee."))
        assertEquals(emptySet<DataTypeTemplate>(), found("42"))
    }

    @Test
    fun `a field name classifies a value for a data type that has no value pattern`() {
        val result = classifier.classify(mapOf("patient.lastName" to "Example", "visit.diagnosis" to "pending"))

        assertEquals(setOf(DataTypeTemplate.PERSON), templatesAt(result, "patient.lastName"))
        val source = result.fields.first { it.path == "patient.lastName" }.source as ClassificationSource.Detected
        assertEquals(0.6, source.score)
        assertTrue(DataTypeTemplate.MEDICAL_DISEASE_DISORDER in templatesAt(result, "visit.diagnosis"))
    }
}
