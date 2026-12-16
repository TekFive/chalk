package org.tekfive.chalk.classification

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class SensitivityPolicyTest {
    private val name = UUID.randomUUID()
    private val birthdate = UUID.randomUUID()
    private val ssn = UUID.randomUUID()
    private val diagnosis = UUID.randomUUID()
    private val controlled = UUID.randomUUID()

    private val nameLeaf = SensitivityFilter.dataType(name)
    private val nameAndBirthdateLeaf = SensitivityFilter.allDataTypes(name, birthdate)
    private val ssnLeaf = SensitivityFilter.dataType(ssn)
    private val controlledLeaf = SensitivityFilter.label(controlled)

    private val public = level("Public", rank = 0, fallback = true)
    private val internal = level("Internal", rank = 1, filter = nameLeaf)
    private val restricted = level(
        "Restricted",
        rank = 2,
        filter = SensitivityFilter.any(nameAndBirthdateLeaf, ssnLeaf, controlledLeaf),
    )

    private val policy = SensitivityPolicy(listOf(public, internal, restricted))

    private fun level(
        name: String,
        rank: Int,
        fallback: Boolean = false,
        filter: SensitivityFilter? = null,
    ): SensitivityLevel {
        return SensitivityLevel(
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
    }

    @Test
    fun `a combination filter needs every data type it lists`() {
        assertEquals("Internal", policy.levelFor(setOf(name), emptySet()).name)
        assertEquals("Public", policy.levelFor(setOf(birthdate), emptySet()).name)
        assertEquals("Restricted", policy.levelFor(setOf(name, birthdate), emptySet()).name)
    }

    @Test
    fun `the strictest matching level wins whatever order the levels are in`() {
        val reversed = SensitivityPolicy(listOf(restricted, internal, public))

        assertEquals("Restricted", policy.levelFor(setOf(name, ssn), emptySet()).name)
        assertEquals("Restricted", reversed.levelFor(setOf(name, ssn), emptySet()).name)
    }

    @Test
    fun `a label alone can set the level`() {
        assertEquals("Restricted", policy.levelFor(emptySet(), setOf(controlled)).name)
        assertEquals("Restricted", policy.levelFor(setOf(name), setOf(controlled)).name)
    }

    @Test
    fun `evaluate returns matched leaves and fallback flag`() {
        val matched = policy.evaluate(setOf(name, birthdate, ssn), emptySet())
        assertEquals("Restricted", matched.level.name)
        assertFalse(matched.usedFallback)
        assertEquals(listOf(nameAndBirthdateLeaf, ssnLeaf), matched.matchedLeaves)

        val fallbackDecision = policy.evaluate(setOf(birthdate), emptySet())
        assertEquals("Public", fallbackDecision.level.name)
        assertTrue(fallbackDecision.usedFallback)
        assertEquals(emptyList<SensitivityFilter>(), fallbackDecision.matchedLeaves)
    }

    @Test
    fun `category filter matches newly added data types in those categories`() {
        val identityLeaf = SensitivityFilter.anyCategory(DataCategory.DIRECT_IDENTITY, DataCategory.INDIRECT_IDENTITY)
        val clinicalLeaf = SensitivityFilter.anyCategory(DataCategory.CLINICAL)
        val hipaaLevel = level(
            "HIPAA",
            rank = 2,
            filter = SensitivityFilter.all(identityLeaf, clinicalLeaf),
        )
        val newLabResult = UUID.randomUUID()
        val categories = mapOf(
            name to DataCategory.DIRECT_IDENTITY,
            birthdate to DataCategory.INDIRECT_IDENTITY,
            diagnosis to DataCategory.CLINICAL,
            newLabResult to DataCategory.CLINICAL,
        )
        val hipaaPolicy = SensitivityPolicy(listOf(public, hipaaLevel), dataTypeCategories = categories)

        val diagnosisOnly = hipaaPolicy.evaluate(setOf(diagnosis), emptySet())
        assertEquals("Public", diagnosisOnly.level.name)
        assertTrue(diagnosisOnly.usedFallback)

        val phi = hipaaPolicy.evaluate(setOf(birthdate, newLabResult), emptySet())
        assertEquals("HIPAA", phi.level.name)
        assertFalse(phi.usedFallback)
        assertEquals(listOf(identityLeaf, clinicalLeaf), phi.matchedLeaves)
    }

    @Test
    fun `unmatched data gets the fallback level`() {
        assertEquals("Public", policy.levelFor(emptySet(), emptySet()).name)
        assertEquals("Public", policy.levelFor(setOf(UUID.randomUUID()), setOf(UUID.randomUUID())).name)
    }

    @Test
    fun `unmatched data gets the strictest level when no fallback is chosen`() {
        val open = level("Open", rank = 0)
        val plainRestricted = level("Restricted", rank = 2)
        val noFallback = SensitivityPolicy(listOf(open, plainRestricted))

        val decision = noFallback.evaluate(setOf(name), emptySet())
        assertEquals("Restricted", decision.level.name)
        assertTrue(decision.usedFallback)
        assertEquals(emptyList<SensitivityFilter>(), decision.matchedLeaves)
    }

    @Test
    fun `no level can be chosen when none is defined`() {
        val empty = SensitivityPolicy(emptyList())

        assertThrows(IllegalStateException::class.java) { empty.levelFor(setOf(name), emptySet()) }
    }
}
