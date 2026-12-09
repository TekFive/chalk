package org.tekfive.chalk.classification.recognizer

internal object LuhnChecksum {
    private const val DECIMAL_RADIX = 10
    private const val MAX_DIGIT = DECIMAL_RADIX - 1

    fun validate(matched: String): ValidationOutcome {
        val digits = digitsOf(matched.replace("-", "").replace(" ", ""))
        if (digits == null || digits.isEmpty()) {
            return ValidationOutcome.INVALID
        }
        if (isValid(digits)) {
            return ValidationOutcome.VALID
        }
        return ValidationOutcome.INVALID
    }

    /** From the rightmost digit, every second digit is doubled and its digits are summed. */
    fun isValid(digits: IntArray): Boolean {
        var sum = 0
        for (i in digits.indices) {
            val digit = digits[digits.size - 1 - i]
            if (i % 2 == 0) {
                sum += digit
                continue
            }
            val doubled = digit * 2
            sum += if (doubled > MAX_DIGIT) {
                doubled - MAX_DIGIT
            } else {
                doubled
            }
        }
        return sum % DECIMAL_RADIX == 0
    }

    /** Every character of [text] as a digit, or null when any character is not one. */
    fun digitsOf(text: String): IntArray? {
        val digits = IntArray(text.length)
        for (i in text.indices) {
            digits[i] = text[i].digitToIntOrNull()
                ?: return null
        }
        return digits
    }
}
