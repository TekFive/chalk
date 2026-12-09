package org.tekfive.chalk.classification.recognizer

/** These rules can only rule a number out. A number that passes them all is not proven to be an SSN. */
internal object SsnRules {
    private val DELIMITERS = setOf('.', '-', ' ')
    private val NEVER_ISSUED_AREAS = setOf("000", "666")
    private val PLACEHOLDERS = setOf("123456789", "987654320", "078051120")
    private const val TAXPAYER_NUMBER_START = '9'
    private const val LENGTH = 9
    private const val GROUP_START = 3
    private const val SERIAL_START = 5

    fun validate(matched: String): ValidationOutcome {
        val delimiters = matched.filter { it in DELIMITERS }.toSet()
        if (delimiters.size > 1) {
            return ValidationOutcome.INVALID
        }
        val digits = matched.filter { it.isDigit() }
        if (digits.length != LENGTH || digits.all { it == digits[0] }) {
            return ValidationOutcome.INVALID
        }

        // The group and the serial number are never all zeros.
        if (digits.substring(GROUP_START, SERIAL_START) == "00" || digits.substring(SERIAL_START) == "0000") {
            return ValidationOutcome.INVALID
        }
        if (digits.substring(0, GROUP_START) in NEVER_ISSUED_AREAS || digits in PLACEHOLDERS) {
            return ValidationOutcome.INVALID
        }
        // No SSN begins with 9. A number that does is a taxpayer identification number.
        if (digits[0] == TAXPAYER_NUMBER_START) {
            return ValidationOutcome.INVALID
        }
        return ValidationOutcome.NOT_APPLICABLE
    }
}
