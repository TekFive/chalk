package org.tekfive.chalk.classification.recognizer

/** Presidio's invalidate-only check excludes zero and broadcast addresses. */
internal object MacRules {
    private const val HEX_LENGTH = 12
    private val SEPARATORS = setOf(':', '-', '.')

    fun validate(matched: String): ValidationOutcome {
        val hex = matched.filterNot { it in SEPARATORS }.uppercase()
        val valid = hex.length == HEX_LENGTH && hex.all { it in '0'..'9' || it in 'A'..'F' } &&
            !hex.all { it == '0' } && !hex.all { it == 'F' }
        return if (valid) { ValidationOutcome.NOT_APPLICABLE } else { ValidationOutcome.INVALID }
    }
}
