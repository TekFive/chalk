package org.tekfive.chalk.scenarios

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.model.ClassificationModel.GLINER
import org.tekfive.chalk.classification.model.ClassificationModel.MEDICAL
import org.tekfive.chalk.classification.model.ClassificationModel.SPACY
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.scenarios.accuracy.AccuracyMeasurement
import org.tekfive.chalk.scenarios.accuracy.AccuracyReport
import org.tekfive.chalk.scenarios.accuracy.LabeledSample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Measures what published pipelines find in the labeled samples of `src/test/resources/accuracy`, and fails when
 * a pipeline finds less than it did when the floors below were set. Each scenario writes its full report, with
 * every miss and every wrong report, under `build/reports/accuracy`.
 *
 * A floor sits a few points under the measured figure, so a model that answers slightly differently on another
 * machine still passes. Raise a floor when the figure improves.
 */
class ClassificationAccuracyScenarios : Scenario() {
    private val samples = listOf("identifiers", "clinical", "secrets", "lookalikes").flatMap { LabeledSample.load(it) }

    @Test
    fun `the recognizers find the identifiers, codes, and secrets of the labeled samples`() {
        val report = measure("recognizers", recognizers()) { sample, template -> canRecognize(sample, template) }

        assertAtLeast(0.87, report.recall, "recall", report)
        assertAtLeast(0.95, report.precision, "precision", report)
        val alwaysFound = listOf(
            DataTypeTemplate.US_SSN,
            DataTypeTemplate.CREDIT_CARD,
            DataTypeTemplate.MEDICAL_RECORD_NUMBER,
            DataTypeTemplate.US_NPI,
            DataTypeTemplate.US_MBI,
            DataTypeTemplate.AWS_SECRET_ACCESS_KEY,
        )
        assertEquals(alwaysFound.map { 1.0 }, alwaysFound.map { report.recallOf(it) })
    }

    @Test
    @NeedsModels
    fun `spaCy finds the people, places, and dates of the labeled samples`() {
        val report = measure("spacy", model(SPACY)) { _, template -> knows(SPACY, template) }

        assertAtLeast(0.80, report.recall, "recall", report)
        assertAtLeast(0.85, report.precision, "precision", report)
    }

    @Test
    @NeedsModels
    fun `the medical model finds the conditions, medications, and procedures of the labeled samples`() {
        val report = measure("medical", model(MEDICAL)) { _, template -> knows(MEDICAL, template) }

        assertAtLeast(0.70, report.recall, "recall", report)
        assertAtLeast(0.65, report.precision, "precision", report)
    }

    @Test
    @NeedsModels
    fun `GLiNER finds the people, contact details, and numbers of the labeled samples`() {
        val report = measure("gliner", model(GLINER)) { _, template -> knows(GLINER, template) }

        assertAtLeast(0.52, report.recall, "recall", report)
        assertAtLeast(0.74, report.precision, "precision", report)
    }

    @Test
    @NeedsModels
    fun `every stage together finds the labeled samples`() {
        val stages = arrayOf(recognizers(), model(SPACY), model(MEDICAL), model(GLINER))
        val report = measure("all-stages", *stages) { sample, template ->
            canRecognize(sample, template) || ClassificationModel.entries.any { knows(it, template) }
        }

        assertAtLeast(0.94, report.recall, "recall", report)
        assertAtLeast(0.83, report.precision, "precision", report)
    }

    private fun assertAtLeast(floor: Double, actual: Double, what: String, report: AccuracyReport) {
        assertTrue(actual >= floor) { "The $what of ${report.name} is $actual, under its floor of $floor." }
    }

    private fun knows(model: ClassificationModel, template: DataTypeTemplate): Boolean {
        return model.labels.any { it.template == template }
    }

    private fun measure(
        name: String,
        vararg stages: StageSpec,
        isScored: (LabeledSample, DataTypeTemplate) -> Boolean,
    ): AccuracyReport {
        val classifier = pipeline(name, *stages)
        val report = AccuracyMeasurement(classifier, everyDataType(), isScored).measure(name, samples)
        report.write()
        return report
    }

    /** A recognizer reads a value's text, or a field's name where the content has one. */
    private fun canRecognize(sample: LabeledSample, template: DataTypeTemplate): Boolean {
        for (recognizer in template.recognizers) {
            if (recognizer.kind == RecognizerKind.PATTERN || recognizer.kind == RecognizerKind.DENY_LIST) {
                return true
            }
            if (recognizer.kind == RecognizerKind.FIELD_NAME && sample.kind.hasFieldName) {
                return true
            }
        }
        return false
    }
}
