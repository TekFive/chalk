package org.tekfive.chalk.scenarios

import org.tekfive.chalk.anonymization.AnonymizationMethod
import org.tekfive.chalk.anonymization.AnonymizationProfile
import org.tekfive.chalk.anonymization.Anonymizer
import org.tekfive.chalk.anonymization.Treatment
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.model.ClassificationModel.GLINER
import org.tekfive.chalk.classification.model.ClassificationModel.MEDICAL
import org.tekfive.chalk.classification.model.ClassificationModel.SPACY
import org.tekfive.chalk.scenarios.accuracy.LabeledDocument
import org.tekfive.chalk.scenarios.accuracy.LabeledSample
import org.tekfive.chalk.scenarios.accuracy.LeakMeasurement
import org.tekfive.chalk.scenarios.accuracy.LeakReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Anonymizes the labeled samples of `src/test/resources/accuracy` with every data type redacted, and fails when
 * more of the labeled data can still be read than could when the ceilings below were set. Each scenario writes
 * its full report, with every place left readable, under `build/reports/accuracy`.
 *
 * A ceiling sits a few points over the measured figure. Lower a ceiling when the figure improves. Each scenario
 * also limits how much unlabeled text may be replaced, because an anonymizer that replaced everything would leak
 * nothing.
 */
class AnonymizationLeakScenarios : Scenario() {
    private val samples = listOf("identifiers", "clinical", "secrets", "lookalikes").flatMap { LabeledSample.load(it) }
    private val documentNames = listOf(
        "key-personnel-resume",
        "cui-performance-work-statement",
        "solicitation-instructions",
        "ach-vendor-enrollment",
        "export-controlled-technical-report",
        "classified-training-memo",
        "cpars-legacy-marking",
    )

    @Test
    fun `redacting by the recognizers leaves no identifier they always find, and little of the rest`() {
        val anonymizer = redacting("leak-recognizers", recognizers())
        val measurement = LeakMeasurement(anonymizer) { sample, template -> sample.canBeRecognized(template) }

        val report = measurement.measure("leak-recognizers", samples)
        report.write()

        assertAtMost(SAMPLE_LEAK_CEILING, report.leakRate, "leak rate", report)
        val replaced = report.unlabeledReplacedShare
        assertAtMost(SAMPLE_UNLABELED_CEILING, replaced, "share of unlabeled text replaced", report)
        val neverLeft = listOf(
            DataTypeTemplate.US_SSN,
            DataTypeTemplate.CREDIT_CARD,
            DataTypeTemplate.MEDICAL_RECORD_NUMBER,
            DataTypeTemplate.US_NPI,
            DataTypeTemplate.US_MBI,
            DataTypeTemplate.AWS_SECRET_ACCESS_KEY,
        )
        assertEquals(neverLeft.map { 0.0 }, neverLeft.map { report.leakRateOf(it) })
    }

    @Test
    fun `redacting whole documents by the recognizers leaves little of what they can find`() {
        val anonymizer = redacting("leak-documents", markings(), recognizers())
        val measurement = LeakMeasurement(anonymizer) { sample, template -> sample.canBeRecognized(template) }

        val report = measurement.measureDocuments("leak-documents", documentNames.map { LabeledDocument.load(it) })
        report.write()

        assertAtMost(DOCUMENT_LEAK_CEILING, report.leakRate, "leak rate", report)
        val replaced = report.unlabeledReplacedShare
        assertAtMost(DOCUMENT_UNLABELED_CEILING, replaced, "share of unlabeled text replaced", report)
    }

    @Test
    @NeedsModels
    fun `redacting by every stage leaves little of the labeled samples`() {
        val stages = arrayOf(recognizers(), model(SPACY), model(MEDICAL), model(GLINER))
        val anonymizer = redacting("leak-all-stages", *stages)
        val measurement = LeakMeasurement(anonymizer) { sample, template ->
            sample.canBeRecognized(template) || ClassificationModel.entries.any { knows(it, template) }
        }

        val report = measurement.measure("leak-all-stages", samples)
        report.write()

        assertAtMost(ALL_STAGES_SAMPLE_LEAK_CEILING, report.leakRate, "leak rate", report)
        val replaced = report.unlabeledReplacedShare
        assertAtMost(ALL_STAGES_SAMPLE_UNLABELED_CEILING, replaced, "share of unlabeled text replaced", report)
    }

    @Test
    @NeedsModels
    fun `redacting whole documents by every stage leaves little of their people, dates, and contact details`() {
        val anonymizer = redacting("leak-documents-all-stages", markings(), recognizers(), model(SPACY), model(GLINER))
        val measurement = LeakMeasurement(anonymizer) { sample, template ->
            sample.canBeRecognized(template) || knows(SPACY, template) || knows(GLINER, template)
        }

        val documents = documentNames.map { LabeledDocument.load(it) }
        val report = measurement.measureDocuments("leak-documents-all-stages", documents)
        report.write()

        assertAtMost(ALL_STAGES_DOCUMENT_LEAK_CEILING, report.leakRate, "leak rate", report)
        val replaced = report.unlabeledReplacedShare
        assertAtMost(ALL_STAGES_DOCUMENT_UNLABELED_CEILING, replaced, "share of unlabeled text replaced", report)
    }

    private fun knows(model: ClassificationModel, template: DataTypeTemplate): Boolean {
        return model.labels.any { it.template == template }
    }

    private fun redacting(name: String, vararg stages: StageSpec): Anonymizer {
        val classifier = pipeline(name, *stages)
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact()))
        return db.transaction { Anonymizer.load(classifier, profile) }
    }

    private fun assertAtMost(ceiling: Double, actual: Double, what: String, report: LeakReport) {
        assertTrue(actual <= ceiling) { "The $what of ${report.name} is $actual, over its ceiling of $ceiling." }
    }

    companion object {
        // A few points over what was measured when these were set. Lower one when its figure improves.
        const val SAMPLE_LEAK_CEILING = 0.19
        const val SAMPLE_UNLABELED_CEILING = 0.05
        const val DOCUMENT_LEAK_CEILING = 0.15
        const val DOCUMENT_UNLABELED_CEILING = 0.03
        const val ALL_STAGES_SAMPLE_LEAK_CEILING = 0.07
        const val ALL_STAGES_SAMPLE_UNLABELED_CEILING = 0.08
        const val ALL_STAGES_DOCUMENT_LEAK_CEILING = 0.06
        const val ALL_STAGES_DOCUMENT_UNLABELED_CEILING = 0.04
    }
}
