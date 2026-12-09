package org.tekfive.chalk.scenarios

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.scenarios.accuracy.AccuracyMeasurement
import org.tekfive.chalk.scenarios.accuracy.AccuracyReport
import org.tekfive.chalk.scenarios.accuracy.LabeledDocument
import org.tekfive.chalk.scenarios.accuracy.LabeledSample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Measures what published pipelines find in the whole documents of `src/test/resources/accuracy/documents`:
 * contracting documents of several pages, each with the handling label its own markings state.
 */
class DocumentAccuracyScenarios : Scenario() {
    private val names = listOf(
        "key-personnel-resume",
        "cui-performance-work-statement",
        "solicitation-instructions",
        "ach-vendor-enrollment",
        "export-controlled-technical-report",
        "classified-training-memo",
        "cpars-legacy-marking",
    )
    private val documents = names.map { LabeledDocument.load(it) }

    @Test
    fun `a markings stage states the label of every marked document, and none for a document that mentions CUI`() {
        val report = measure("documents-recognizers", markings(), recognizers()) { sample, template ->
            canRecognize(sample, template)
        }

        val stated = listOf(
            "key-personnel-resume: PROPRIETARY",
            "cui-performance-work-statement: CUI",
            "export-controlled-technical-report: EXPORT_CONTROLLED",
            "export-controlled-technical-report: LIMITED_DISTRIBUTION",
            "classified-training-memo: CLASSIFIED",
            "cpars-legacy-marking: LEGACY_MARKING",
        )
        assertEquals(stated, report.labelsFound)
        assertEquals(emptyList<String>(), report.labelsMissed)
        // Section L quotes the proposal legend for offerors to use. That is not the solicitation's own marking.
        assertEquals(emptyList<String>(), report.labelsWrong)
        assertTrue(report.recall >= RECOGNIZER_RECALL_FLOOR) { "Recall fell to ${report.recall}." }
        assertTrue(report.precision >= RECOGNIZER_PRECISION_FLOOR) { "Precision fell to ${report.precision}." }
    }

    @Test
    @NeedsModels
    fun `every stage together finds the people, dates, and contact details inside the documents`() {
        val spacy = ClassificationModel.SPACY
        val gliner = ClassificationModel.GLINER
        val report = measure("documents-all-stages", markings(), recognizers(), model(spacy), model(gliner)) {
            sample,
            template,
            ->
            canRecognize(sample, template) || (spacy.labels + gliner.labels).any { it.template == template }
        }

        assertEquals(emptyList<String>(), report.labelsMissed)
        assertTrue(report.recall >= ALL_STAGES_RECALL_FLOOR) { "Recall fell to ${report.recall}." }
        assertTrue(report.precision >= ALL_STAGES_PRECISION_FLOOR) { "Precision fell to ${report.precision}." }
    }

    private fun measure(
        name: String,
        vararg stages: StageSpec,
        isScored: (LabeledSample, DataTypeTemplate) -> Boolean,
    ): AccuracyReport {
        val classifier = pipeline(name, *stages)
        val measurement = AccuracyMeasurement(classifier, everyDataType(), isScored)
        val report = measurement.measureDocuments(name, documents, everyLabel())
        report.write()
        return report
    }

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

    companion object {
        // A few points under what was measured when these were set. Raise one when its figure improves.
        const val RECOGNIZER_RECALL_FLOOR = 0.85
        const val RECOGNIZER_PRECISION_FLOOR = 0.90
        const val ALL_STAGES_RECALL_FLOOR = 0.93
        const val ALL_STAGES_PRECISION_FLOOR = 0.85
    }
}
