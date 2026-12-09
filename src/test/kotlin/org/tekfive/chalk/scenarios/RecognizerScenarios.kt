package org.tekfive.chalk.scenarios

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.Inspection
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** What the recognizers of every data type together say about fields and sentences that are easy to misread. */
class RecognizerScenarios : Scenario() {
    @Test
    fun `a field's name is read as whole words, together with the name of what holds the field`() {
        val pipeline = pipeline("Names", recognizers())
        // No value has a shape a pattern finds, so each answer comes from the field's name alone.
        val values = listOf(
            "patient.social_security_number",
            "patient.ethnicity",
            "payee.taxpayer_id_number",
            "session.ip_address",
            "donation.wallet_address",
            "contact.homeEmailAddress",
            "procedure.icd_10_pcs_code",
            "patient.sex_assigned_at_birth",
            "patient.id",
            "patient.name",
            "bank.name",
            "plan_name",
            "phone.type",
            "study.status",
        ).associateWith { "withheld" }

        val found = typesByPath(pipeline.inspect(values))

        assertEquals(
            mapOf(
                "patient.social_security_number" to setOf(DataTypeTemplate.US_SSN),
                "patient.ethnicity" to setOf(DataTypeTemplate.RACE_ETHNICITY),
                "session.ip_address" to setOf(DataTypeTemplate.IP_ADDRESS),
                "donation.wallet_address" to setOf(DataTypeTemplate.CRYPTO),
                "contact.homeEmailAddress" to setOf(DataTypeTemplate.EMAIL_ADDRESS),
                "procedure.icd_10_pcs_code" to setOf(DataTypeTemplate.ICD_10_PCS_CODE),
                "patient.sex_assigned_at_birth" to setOf(DataTypeTemplate.SEX_ASSIGNED_AT_BIRTH),
                "patient.id" to setOf(DataTypeTemplate.PATIENT_IDENTIFIER),
                "patient.name" to setOf(DataTypeTemplate.PERSON),
            ),
            found,
        )
    }

    @Test
    fun `a number is reported as what its shape and the words around it say, and not as every type it could be`() {
        val pipeline = pipeline("Numbers", recognizers())
        val parts = listOf(
            ContentPart("itin", "He has no SSN and files taxes under ITIN 945-82-6017.", ContentKind.TEXT),
            ContentPart("batch", "Processed batch 123456780 with 0 errors.", ContentKind.TEXT),
            ContentPart("routing", "Use routing number 123456780 for the deposit.", ContentKind.TEXT),
            ContentPart("driver", "Installed version 10.2.1.4 of the driver.", ContentKind.TEXT),
            ContentPart("login", "Login from 198.51.100.23 was rejected.", ContentKind.TEXT),
            ContentPart("mail", "Write to marcus.delgado@agency.example about the visit.", ContentKind.TEXT),
            ContentPart("patient.nhs_number", "943 476 5919"),
            ContentPart("document.version", "10.2.1.4"),
        )

        val found = typesByPath(pipeline.inspect(parts))

        assertEquals(
            mapOf(
                "itin" to setOf(DataTypeTemplate.US_ITIN),
                "routing" to setOf(DataTypeTemplate.ABA_ROUTING_NUMBER),
                "login" to setOf(DataTypeTemplate.IP_ADDRESS),
                "mail" to setOf(DataTypeTemplate.EMAIL_ADDRESS),
                "patient.nhs_number" to setOf(DataTypeTemplate.UK_NHS),
                "document.version" to setOf(DataTypeTemplate.METADATA),
            ),
            found,
        )
    }

    private fun typesByPath(inspection: Inspection): Map<String, Set<DataTypeTemplate>> {
        val templates = DataTypeTemplate.entries.associateBy { dataType(it).id }
        val found = mutableMapOf<String, MutableSet<DataTypeTemplate>>()
        for (finding in inspection.findings) {
            found.getOrPut(finding.path) { mutableSetOf() } += templates.getValue(finding.dataTypeId)
        }
        return found
    }
}
