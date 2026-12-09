package org.tekfive.chalk.classification.recognizer

internal object NpiChecksum {
    // The checksum of an NPI is computed as if the number began with this prefix.
    private const val CMS_PREFIX = "80840"

    fun validate(matched: String): ValidationOutcome {
        val number = matched.replace("-", "").replace(" ", "")
        if (number.isEmpty()) {
            return ValidationOutcome.INVALID
        }
        val digits = LuhnChecksum.digitsOf(CMS_PREFIX + number)
        if (digits == null || !LuhnChecksum.isValid(digits)) {
            return ValidationOutcome.INVALID
        }

        // A number such as 1111111112 passes the checksum but is a placeholder, not an issued identifier.
        val body = number.dropLast(1)
        if (body.isNotEmpty() && body.all { it == body[0] }) {
            return ValidationOutcome.INVALID
        }
        return ValidationOutcome.VALID
    }
}
