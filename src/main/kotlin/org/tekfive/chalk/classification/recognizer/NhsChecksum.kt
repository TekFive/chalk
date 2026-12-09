package org.tekfive.chalk.classification.recognizer

/** Presidio's NHS checksum, including its space and dash sanitization. */
internal object NhsChecksum {
    private const val DIGIT_COUNT = 10
    private const val MODULUS = 11

    fun validate(matched: String): ValidationOutcome {
        val sanitized = matched.replace("-", "").replace(" ", "")
        val digits = LuhnChecksum.digitsOf(sanitized)
            ?: return ValidationOutcome.INVALID
        if (digits.size != DIGIT_COUNT) {
            return ValidationOutcome.INVALID
        }

        var total = 0
        for (index in digits.indices) {
            total += digits[index] * (DIGIT_COUNT - index)
        }

        return if (total % MODULUS == 0) {
            ValidationOutcome.VALID
        } else {
            ValidationOutcome.INVALID
        }
    }
}
