package org.tekfive.chalk.classification

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ClassifiedDataTest {
    private val at = Instant.ofEpochMilli(1_800_000_000_000)
    private val person = ClassificationSource.Manual("synthetic-reviewer", at)
    private val classifier = ClassificationSource.Detected("v1", "pattern:ssn", 0.9, at)
    private val name = UUID.randomUUID()
    private val birthdate = UUID.randomUUID()
    private val ssn = UUID.randomUUID()

    private val public = level("Public", rank = 0, fallback = true)
    private val internal = level("Internal", rank = 1)
    private val restricted = level("Restricted", rank = 2)
    private val policy = SensitivityPolicy(
        listOf(public, internal, restricted),
        listOf(
            SensitivityRuleTerms(internal.id, setOf(name), emptySet()),
            SensitivityRuleTerms(restricted.id, setOf(name, birthdate), emptySet()),
        ),
    )

    private fun level(name: String, rank: Int, fallback: Boolean = false): SensitivityLevel {
        val level = SensitivityLevel(name, null, rank, AuditFailureMode.BLOCK, null, fallback, "#FDE68A", "#78350F")
        level.linkToDB(UUID.randomUUID())
        return level
    }

    @Test
    fun `a classifier adds to what a person stated and both sources are kept`() {
        val manual = ClassifiedData(listOf(FieldClassification("patient.name", name, person)))
        val detected = ClassifiedData(
            listOf(
                FieldClassification("patient.name", name, classifier),
                FieldClassification("patient.dob", birthdate, classifier),
            ),
        )

        val merged = manual.merge(detected)

        assertEquals(setOf("patient.name", "patient.dob"), merged.paths)
        assertEquals(setOf(name, birthdate), merged.dataTypeIds)
        assertEquals(
            setOf(person, classifier),
            merged.fields.filter { it.path == "patient.name" }.map { it.source }.toSet(),
        )
        assertEquals(internal, manual.level(policy))
        assertEquals(restricted, merged.level(policy))
    }

    @Test
    fun `data that was not fully examined is handled at the strictest level`() {
        val nothingFound = ClassifiedData(emptyList())
        val notExamined = ClassifiedData(emptyList(), isComplete = false)

        assertEquals(public, nothingFound.level(policy))
        assertEquals(restricted, notExamined.level(policy))
        assertEquals(false, nothingFound.merge(notExamined).isComplete)
    }

    @Test
    fun `the level of part of the data comes from that part only`() {
        val data = ClassifiedData(
            listOf(
                FieldClassification("patient.name", name, person),
                FieldClassification("patient.dob", birthdate, person),
                FieldClassification("patient.ssn", ssn, person),
            ),
        )

        val nameOnly = data.only(setOf("patient.name"))

        assertEquals(setOf(name), nameOnly.dataTypeIdsAt("patient.name"))
        assertEquals(emptySet<UUID>(), nameOnly.dataTypeIdsAt("patient.dob"))
        assertEquals(internal, nameOnly.level(policy))
        assertEquals(restricted, data.level(policy))
    }
}
