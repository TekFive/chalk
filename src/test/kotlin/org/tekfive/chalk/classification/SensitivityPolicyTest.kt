package org.tekfive.chalk.classification

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class SensitivityPolicyTest {
    private val name = UUID.randomUUID()
    private val birthdate = UUID.randomUUID()
    private val ssn = UUID.randomUUID()
    private val controlled = UUID.randomUUID()

    private val public = level("Public", rank = 0, fallback = true)
    private val internal = level("Internal", rank = 1)
    private val restricted = level("Restricted", rank = 2)

    private val rules = listOf(
        SensitivityRuleTerms(internal.id, setOf(name), emptySet()),
        SensitivityRuleTerms(restricted.id, setOf(name, birthdate), emptySet()),
        SensitivityRuleTerms(restricted.id, setOf(ssn), emptySet()),
        SensitivityRuleTerms(restricted.id, emptySet(), setOf(controlled)),
    )
    private val policy = SensitivityPolicy(listOf(public, internal, restricted), rules)

    private fun level(name: String, rank: Int, fallback: Boolean = false): SensitivityLevel {
        return SensitivityLevel(name, null, rank, AuditFailureMode.BLOCK, null, fallback, "#FDE68A", "#78350F")
    }

    @Test
    fun `a combination rule needs every data type it lists`() {
        assertEquals("Internal", policy.levelFor(setOf(name), emptySet()).name)
        assertEquals("Public", policy.levelFor(setOf(birthdate), emptySet()).name)
        assertEquals("Restricted", policy.levelFor(setOf(name, birthdate), emptySet()).name)
    }

    @Test
    fun `the strictest matching level wins whatever order the rules are in`() {
        val reversed = SensitivityPolicy(listOf(restricted, internal, public), rules.reversed())

        assertEquals("Restricted", policy.levelFor(setOf(name, ssn), emptySet()).name)
        assertEquals("Restricted", reversed.levelFor(setOf(name, ssn), emptySet()).name)
    }

    @Test
    fun `a label alone can set the level`() {
        assertEquals("Restricted", policy.levelFor(emptySet(), setOf(controlled)).name)
        assertEquals("Restricted", policy.levelFor(setOf(name), setOf(controlled)).name)
    }

    @Test
    fun `unmatched data gets the fallback level`() {
        assertEquals("Public", policy.levelFor(emptySet(), emptySet()).name)
        assertEquals("Public", policy.levelFor(setOf(UUID.randomUUID()), setOf(UUID.randomUUID())).name)
    }

    @Test
    fun `unmatched data gets the strictest level when no fallback is chosen`() {
        val open = level("Open", rank = 0)
        val noFallback = SensitivityPolicy(listOf(open, restricted), emptyList())

        assertEquals("Restricted", noFallback.levelFor(setOf(name), emptySet()).name)
    }

    @Test
    fun `no level can be chosen when none is defined`() {
        val empty = SensitivityPolicy(emptyList(), emptyList())

        assertThrows(IllegalStateException::class.java) { empty.levelFor(setOf(name), emptySet()) }
    }
}
