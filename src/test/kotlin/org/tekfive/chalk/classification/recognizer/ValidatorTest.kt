package org.tekfive.chalk.classification.recognizer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ValidatorTest {
    @Test
    fun `a card number is valid only with a correct check digit`() {
        assertEquals(ValidationOutcome.VALID, Validator.LUHN.validate("4111 1111 1111 1111"))
        assertEquals(ValidationOutcome.VALID, Validator.LUHN.validate("4111-1111-1111-1111"))
        assertEquals(ValidationOutcome.INVALID, Validator.LUHN.validate("4111 1111 1111 1112"))
        assertEquals(ValidationOutcome.INVALID, Validator.LUHN.validate("4111 1111 1111 111x"))
    }

    @Test
    fun `a provider identifier is checked with its fixed prefix`() {
        assertEquals(ValidationOutcome.VALID, Validator.NPI_LUHN.validate("1234567893"))
        assertEquals(ValidationOutcome.VALID, Validator.NPI_LUHN.validate("1234-567-893"))
        assertEquals(ValidationOutcome.INVALID, Validator.NPI_LUHN.validate("1234567890"))
        assertEquals(ValidationOutcome.INVALID, Validator.NPI_LUHN.validate("1111111112"))
    }

    @Test
    fun `numbers never issued as an SSN are ruled out and others are left undecided`() {
        assertEquals(ValidationOutcome.NOT_APPLICABLE, Validator.SSN_RULES.validate("536-12-3456"))
        assertEquals(ValidationOutcome.NOT_APPLICABLE, Validator.SSN_RULES.validate("536123456"))
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("000-12-3456"))
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("666-12-3456"))
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("536-00-3456"))
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("536-12-0000"))
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("078-05-1120"))
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("536-12 3456"))
        // A number that begins with 9 is a taxpayer identification number.
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("912-70-1234"))
        assertEquals(ValidationOutcome.INVALID, Validator.SSN_RULES.validate("999999999"))
    }
}
