package org.tekfive.chalk.classification

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NormalizationRuleTest {
    @Test
    fun `the same value written two ways has one standard form`() {
        assertEquals("900123456", NormalizationRule.DIGITS.normalize("900-12-3456"))
        assertEquals("900123456", NormalizationRule.DIGITS.normalize("900 12 3456"))
        assertEquals("5025550100", NormalizationRule.PHONE.normalize("+1 (502) 555-0100"))
        assertEquals("5025550100", NormalizationRule.PHONE.normalize("502.555.0100"))
        assertEquals("nina o'malley", NormalizationRule.NAME_FOLD.normalize("Niña  O'Malley "))
        assertEquals("MR000123", NormalizationRule.IDENTIFIER_FOLD.normalize("mr-000123"))
        assertEquals("E119", NormalizationRule.CODE_FOLD.normalize("e11.9"))
        assertEquals("A-12", NormalizationRule.CODE_FOLD.normalize(" a-12 "))
        assertEquals("pat.example@example.com", NormalizationRule.EMAIL.normalize("  Pat.Example@Example.COM "))
        assertEquals("40202", NormalizationRule.ZIP5.normalize("40202-1234"))
    }

    @Test
    fun `dates and times are moved to UTC`() {
        assertEquals("2026-05-01", NormalizationRule.ISO_DATE.normalize("2026-04-30T22:00:00-04:00"))
        assertEquals("2026-04-30", NormalizationRule.ISO_DATE.normalize("2026-04-30"))
        assertEquals("2026-05-01T02:00:00Z", NormalizationRule.ISO_INSTANT.normalize("2026-04-30T22:00:00-04:00"))
    }

    @Test
    fun `a phone number with another country code keeps it`() {
        assertEquals("442071230000", NormalizationRule.PHONE.normalize("+44 20 7123 0000"))
    }

    @Test
    fun `exact keeps the value as written`() {
        assertEquals(" ABC ", NormalizationRule.EXACT.normalize(" ABC "))
    }

    @Test
    fun `a value with no form under a rule gives null`() {
        assertNull(NormalizationRule.DIGITS.normalize("no digits here"))
        assertNull(NormalizationRule.ZIP5.normalize("2134"))
        assertNull(NormalizationRule.ISO_DATE.normalize("next Tuesday"))
        assertNull(NormalizationRule.ISO_INSTANT.normalize("2026-04-30T22:00:00"))
        assertNull(NormalizationRule.NAME_FOLD.normalize("   "))
        assertNull(NormalizationRule.EMAIL.normalize(""))
    }
}
