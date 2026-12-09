package org.tekfive.chalk.classification.recognizer

/** Presidio MedicalLicenseRecognizer's weighted DEA check digit, without Luhn digit folding. */
internal object DeaChecksum {
    private const val PREFIX_LENGTH = 2
    private const val DIGIT_COUNT = 7
    private const val EVEN_WEIGHT = 2
    private const val MODULUS = 10

    fun validate(matched: String): ValidationOutcome {
        val sanitized = matched.replace("-", "").replace(" ", "")
        val digits = LuhnChecksum.digitsOf(sanitized.drop(PREFIX_LENGTH))
            ?: return ValidationOutcome.INVALID
        if (digits.size != DIGIT_COUNT) {
            return ValidationOutcome.INVALID
        }

        var sum = -digits.last()
        for (index in 0 until digits.lastIndex) {
            val weight = if (index % EVEN_WEIGHT == 0) { 1 } else { EVEN_WEIGHT }
            sum += weight * digits[index]
        }
        return if (sum % MODULUS == 0) { ValidationOutcome.VALID } else { ValidationOutcome.INVALID }
    }
}
