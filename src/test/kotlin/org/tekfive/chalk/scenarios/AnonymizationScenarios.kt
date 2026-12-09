package org.tekfive.chalk.scenarios

import org.tekfive.chalk.anonymization.AnonymizationMethod
import org.tekfive.chalk.anonymization.AnonymizationProfile
import org.tekfive.chalk.anonymization.Anonymizer
import org.tekfive.chalk.anonymization.Treatment
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataCategory
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

/** Content an application hides sensitive data in before it sends the content on. */
class AnonymizationScenarios : Scenario() {
    @Test
    fun `a record's fields are hidden whole and the same data inside a note is replaced where it stands`() {
        val intake = pipeline("Intake", recognizers(*IN_A_RECORD))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byDataType = mapOf(
                id(DataTypeTemplate.US_SSN) to Treatment(AnonymizationMethod.Remove, AnonymizationMethod.Redact()),
                id(DataTypeTemplate.CREDIT_CARD) to Treatment(AnonymizationMethod.Mask(keepLast = 4)),
                id(DataTypeTemplate.PHONE_NUMBER) to Treatment(AnonymizationMethod.Redact("[phone]")),
                id(DataTypeTemplate.MEDICAL_RECORD_NUMBER) to Treatment(AnonymizationMethod.Redact()),
            ),
        )
        val record = mapOf(
            "patient.ssn" to "536-90-4399",
            "payment.card_number" to "4111 1111 1111 1111",
            "patient.email" to "m.okafor@example.test",
            "visit.note" to "Called 206-555-0142 about SSN 536-90-4399 (MRN: 00482913). " +
                "Card 4111-1111-1111-1111 is on file.",
        )

        val anonymized = anonymizer(intake, profile).anonymize(record)

        assertEquals(
            mapOf(
                "payment.card_number" to "**** **** **** 1111",
                "patient.email" to "m.okafor@example.test",
                "visit.note" to "Called [phone] about SSN [US SSN] (MRN: [Medical Record Number]). " +
                    "Card ****-****-****-1111 is on file.",
            ),
            anonymized.values(),
        )
        assertEquals(listOf(true, false, false, false), anonymized.parts.map { it.isRemoved })
    }

    @Test
    fun `a value that appears more often than a classification reports places for is replaced every time`() {
        val notes = pipeline("Notes", recognizers(DataTypeTemplate.US_SSN))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact("[hidden]")))
        val log = "Looked up SSN 536-90-4399 again. ".repeat(150)

        val part = anonymizer(notes, profile).anonymize(mapOf("audit.log" to log)).parts.single()

        assertEquals("Looked up SSN [hidden] again. ".repeat(150), part.text)
        assertEquals(150, part.replacements.size)
    }

    @Test
    fun `a paged document comes back with the page and position of every replacement and none of the text`() {
        val documents = pipeline("Documents", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact()))
        val pages = listOf(
            ContentPart("report.body", "Intake summary for the March review.", ContentKind.DOCUMENT_BODY, page = 1),
            ContentPart(
                "report.body",
                "The claimant's number is 536-90-4399, given by phone.",
                ContentKind.DOCUMENT_BODY,
                page = 2,
            ),
            ContentPart("report.footer", "   ", ContentKind.DOCUMENT_FOOTER, page = 2),
            ContentPart(
                "report.body",
                "Questions go to claims.desk@example.test.",
                ContentKind.DOCUMENT_BODY,
                page = 3,
            ),
        )

        val anonymizer = anonymizer(documents, profile)
        val parts = pages.flatMap { anonymizer.anonymize(listOf(it)).parts }

        assertEquals(
            listOf(
                "Intake summary for the March review.",
                "The claimant's number is [US SSN], given by phone.",
                "   ",
                "Questions go to [Email Address].",
            ),
            parts.map { it.text },
        )
        val places = mutableListOf<List<Any?>>()
        for (part in parts) {
            for (one in part.replacements) {
                places += listOf(part.page, one.start, one.end, one.newStart, one.newEnd, one.isWholeValue)
            }
        }
        assertEquals(listOf(listOf(2, 25, 36, 25, 33, false), listOf(3, 16, 40, 16, 31, false)), places)
        assertEquals(
            listOf(setOf(id(DataTypeTemplate.US_SSN)), setOf(id(DataTypeTemplate.EMAIL_ADDRESS))),
            parts.flatMap { it.replacements }.map { it.dataTypeIds },
        )
    }

    @Test
    fun `a data type the application states for a field hides the value even when nothing in it is recognized`() {
        val intake = pipeline("Intake", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.PHONE_NUMBER))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byCategory = mapOf(DataCategory.DIRECT_IDENTITY to Treatment(AnonymizationMethod.Redact())),
        )
        val stated = ClassificationSource.Manual("synthetic-admin", start)
        val declared = ClassifiedData(listOf(FieldClassification("legacy.ref", id(DataTypeTemplate.US_SSN), stated)))
        val record = mapOf("legacy.ref" to "withheld-17", "legacy.note" to "withheld-17 was called on 206-555-0142")

        val anonymized = anonymizer(intake, profile).anonymize(record, declared)

        assertEquals(
            mapOf("legacy.ref" to "[US SSN]", "legacy.note" to "withheld-17 was called on [Phone Number]"),
            anonymized.values(),
        )
    }

    @Test
    fun `two data types found in the same stretch are replaced once, by the stricter method`() {
        val mail = pipeline("Mail", recognizers(DataTypeTemplate.EMAIL_ADDRESS, DataTypeTemplate.URL))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byDataType = mapOf(
                id(DataTypeTemplate.EMAIL_ADDRESS) to Treatment(AnonymizationMethod.Redact()),
                id(DataTypeTemplate.URL) to Treatment(AnonymizationMethod.Mask(keepLast = 0)),
            ),
        )
        val note = mapOf(
            "visit.note" to "Reset at https://portal.example.com/reset?user=m.okafor@example.com or see " +
                "https://portal.example.com/help today.",
        )

        val part = anonymizer(mail, profile).anonymize(note).parts.single()

        assertEquals("Reset at [Email Address] or see *****://******.*******.***/**** today.", part.text)
        assertEquals(
            listOf(
                setOf(id(DataTypeTemplate.URL), id(DataTypeTemplate.EMAIL_ADDRESS)),
                setOf(id(DataTypeTemplate.URL)),
            ),
            part.replacements.map { it.dataTypeIds },
        )
    }

    private fun id(template: DataTypeTemplate): UUID {
        return dataType(template).id
    }

    private fun anonymizer(classifier: PipelineClassifier, profile: AnonymizationProfile): Anonymizer {
        return db.transaction { Anonymizer.load(classifier, profile) }
    }

    private companion object {
        val IN_A_RECORD = arrayOf(
            DataTypeTemplate.US_SSN,
            DataTypeTemplate.CREDIT_CARD,
            DataTypeTemplate.PHONE_NUMBER,
            DataTypeTemplate.EMAIL_ADDRESS,
            DataTypeTemplate.MEDICAL_RECORD_NUMBER,
        )
    }
}
