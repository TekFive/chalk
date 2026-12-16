package org.tekfive.chalk.classification

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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

    private val internalFilter = SensitivityFilter.dataType(name)
    private val restrictedFilter = SensitivityFilter.allDataTypes(name, birthdate)

    private val public = level("Public", rank = 0, fallback = true)
    private val internal = level("Internal", rank = 1, filter = internalFilter)
    private val restricted = level("Restricted", rank = 2, filter = restrictedFilter)
    private val policy = SensitivityPolicy(listOf(public, internal, restricted))

    private fun level(
        name: String,
        rank: Int,
        fallback: Boolean = false,
        filter: SensitivityFilter? = null,
    ): SensitivityLevel {
        val level = SensitivityLevel(
            name,
            null,
            rank,
            AuditFailureMode.BLOCK,
            null,
            fallback,
            "#FDE68A",
            "#78350F",
            filter = filter,
        )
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
        val decision = merged.evaluate(policy)
        assertEquals(restricted, decision.level)
        assertFalse(decision.usedFallback)
        assertEquals(listOf(restrictedFilter), decision.matchedLeaves)
    }

    @Test
    fun `data that was not fully examined is handled at the strictest level`() {
        val nothingFound = ClassifiedData(emptyList())
        val notExamined = ClassifiedData(emptyList(), isComplete = false)

        assertEquals(public, nothingFound.level(policy))
        assertEquals(restricted, notExamined.level(policy))
        assertEquals(false, nothingFound.merge(notExamined).isComplete)

        val incompleteDecision = notExamined.evaluate(policy)
        assertEquals(restricted, incompleteDecision.level)
        assertTrue(incompleteDecision.usedFallback)
        assertEquals(emptyList<SensitivityFilter>(), incompleteDecision.matchedLeaves)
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
