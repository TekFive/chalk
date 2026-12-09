package org.tekfive.chalk.classification.recognizer

/**
 * Presidio `IbanRecognizer.validate_result`: strip `-` and space, check the mod 97 digits,
 * then the country format. A format that only fits after upper-casing is NOT_APPLICABLE,
 * as in the source; anything else that fails is INVALID.
 */
internal object IbanChecksum {
    private const val COUNTRY_LENGTH = 2
    private const val HEADER_LENGTH = 4
    private const val MODULUS = 97
    private const val LETTER_BASE = 10
    private const val DECIMAL_RADIX = 10

    fun validate(matched: String): ValidationOutcome {
        val iban = matched.replace("-", "").replace(" ", "")
        if (iban.length < HEADER_LENGTH) {
            return ValidationOutcome.INVALID
        }

        if (!hasValidCheckDigits(iban)) {
            return ValidationOutcome.INVALID
        }

        if (IbanCountryFormats.matchesPrefix(iban)) {
            return ValidationOutcome.VALID
        }

        if (IbanCountryFormats.matchesPrefix(iban.uppercase())) {
            return ValidationOutcome.NOT_APPLICABLE
        }

        return ValidationOutcome.INVALID
    }

    /**
     * Rearranges to BBAN + country + "00", maps A..Z to 10..35, and expects
     * `98 - (number mod 97)` to equal the check digits. Any other character fails.
     */
    private fun hasValidCheckDigits(iban: String): Boolean {
        val upper = iban.uppercase()
        val rearranged = upper.substring(HEADER_LENGTH) + upper.substring(0, COUNTRY_LENGTH) + "00"

        var remainder = 0
        for (ch in rearranged) {
            val digits = when (ch) {
                in '0'..'9' -> ch.toString()
                in 'A'..'Z' -> (ch - 'A' + LETTER_BASE).toString()
                else -> return false
            }

            for (digit in digits) {
                remainder = (remainder * DECIMAL_RADIX + (digit - '0')) % MODULUS
            }
        }

        val expected = (98 - remainder).toString().padStart(2, '0')
        return expected == iban.substring(COUNTRY_LENGTH, HEADER_LENGTH)
    }
}
