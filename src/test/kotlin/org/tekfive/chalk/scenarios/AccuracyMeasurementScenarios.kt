package org.tekfive.chalk.scenarios

import org.tekfive.chalk.anonymization.AnonymizationMethod
import org.tekfive.chalk.anonymization.AnonymizationProfile
import org.tekfive.chalk.anonymization.Anonymizer
import org.tekfive.chalk.anonymization.Treatment
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.scenarios.accuracy.AccuracyMeasurement
import org.tekfive.chalk.scenarios.accuracy.LabeledSample
import org.tekfive.chalk.scenarios.accuracy.LeakMeasurement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AccuracyMeasurementScenarios : Scenario() {
    @Test
    fun `a measurement counts what was found, what was missed, and what was reported without a label`() {
        val classifier = pipeline("Numbers", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val samples = listOf(
            LabeledSample.parse("found", "TEXT note :: SSN [[US_SSN|536-90-4399]] is on file."),
            LabeledSample.parse("missed", "TEXT note :: Write to [[EMAIL_ADDRESS|the usual mailbox]] instead."),
            LabeledSample.parse("unlabeled", "TEXT note :: SSN 671-22-9043 is on file."),
            LabeledSample.parse("optional", "TEXT note :: SSN [[?US_SSN|318-44-7702]] is on file."),
            LabeledSample.parse("other type", "TEXT note :: Seen by [[PERSON|Priya Raman]] in March."),
        )
        val scored = setOf(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS)

        val measurement = AccuracyMeasurement(classifier, everyDataType()) { _, template -> template in scored }
        val report = measurement.measure("self-check", samples)

        assertEquals(listOf(2, 1), listOf(report.expected, report.found))
        assertEquals(listOf("missed" to "the usual mailbox"), report.missed.map { it.sampleId to it.text })
        assertEquals(listOf("unlabeled" to "671-22-9043"), report.wrong.map { it.sampleId to it.text })
        assertEquals(listOf(0.5, 0.5), listOf(report.precision, report.recall))
        assertEquals(1.0, report.recallOf(DataTypeTemplate.US_SSN))
    }

    @Test
    fun `a leak measurement counts a place as hidden only when none of it is left, and counts what else changed`() {
        val classifier = pipeline("Redacted", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact()))
        val anonymizer = db.transaction { Anonymizer.load(classifier, profile) }
        val samples = listOf(
            LabeledSample.parse("hidden", "TEXT note :: SSN [[US_SSN|536-90-4399]] is on file."),
            LabeledSample.parse("untouched", "TEXT note :: Write to [[EMAIL_ADDRESS|the usual mailbox]] instead."),
            LabeledSample.parse("partly", "TEXT note :: Reach [[EMAIL_ADDRESS|m.okafor@example.test or the desk]]."),
            LabeledSample.parse("unlabeled", "TEXT note :: SSN 671-22-9043 is on file."),
            LabeledSample.parse("optional", "TEXT note :: SSN [[?US_SSN|318-44-7702]] is on file."),
            LabeledSample.parse("other type", "TEXT note :: Seen by [[PERSON|Priya Raman]] in March."),
        )
        val scored = setOf(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS)

        val report = LeakMeasurement(anonymizer) { _, template -> template in scored }.measure("self-check", samples)

        assertEquals(listOf(3, 1), listOf(report.labeled, report.hidden))
        val left = listOf("untouched" to "the usual mailbox", "partly" to "##################### or the desk")
        assertEquals(left, report.leaks.map { it.sampleId to it.remaining })
        assertEquals(listOf(0.0, 1.0), scored.map { report.leakRateOf(it) })
        assertEquals(2.0 / 3.0, report.leakRate)
        // 74 letters and digits sit outside every label, and the nine digits of the unlabeled SSN were replaced.
        assertEquals(listOf(74, 9), listOf(report.unlabeledCharacters, report.unlabeledReplaced))
    }
}
