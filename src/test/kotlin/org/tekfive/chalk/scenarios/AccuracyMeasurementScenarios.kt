package org.tekfive.chalk.scenarios

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.scenarios.accuracy.AccuracyMeasurement
import org.tekfive.chalk.scenarios.accuracy.LabeledSample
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
}
