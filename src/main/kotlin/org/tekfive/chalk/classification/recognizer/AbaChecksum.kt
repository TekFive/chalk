package org.tekfive.chalk.classification.recognizer

/**
 * Presidio's ABA routing checksum. Only dashes are stripped by the source recognizer.
 *
 * It can only rule a number out. One nine-digit number in ten passes, so passing does not prove a routing number.
 */
internal object AbaChecksum {
    private const val DIGIT_COUNT = 9
    private const val MODULUS = 10
    private val WEIGHTS = intArrayOf(3, 7, 1)

    fun validate(matched: String): ValidationOutcome {
        val digits = LuhnChecksum.digitsOf(matched.replace("-", ""))
            ?: return ValidationOutcome.INVALID
        if (digits.size != DIGIT_COUNT) {
            return ValidationOutcome.INVALID
        }

        var total = 0
        for (index in digits.indices) {
            total += digits[index] * WEIGHTS[index % WEIGHTS.size]
        }

        return if (total % MODULUS == 0) {
            ValidationOutcome.NOT_APPLICABLE
        } else {
            ValidationOutcome.INVALID
        }
    }
}
