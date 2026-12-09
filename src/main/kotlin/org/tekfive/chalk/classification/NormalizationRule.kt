package org.tekfive.chalk.classification

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType
import java.text.Normalizer
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * How a value is reduced to one standard form before it is fingerprinted, so the same value written two ways
 * gives the same fingerprint. Each data type names one rule.
 *
 * Changing what a rule returns makes every fingerprint already stored under it unsearchable. A changed rule must
 * be added as a new entry with a new id.
 */
enum class NormalizationRule(
    override val id: Int,
    override val displayName: String,
    val description: String,
) : DataEnum {
    EXACT(1, "Exact", "The value as written.") {
        override fun normalize(value: String): String? {
            return value
        }
    },

    NAME_FOLD(2, "Name", "Lowercase, without accents, with runs of spaces reduced to one.") {
        override fun normalize(value: String): String? {
            val decomposed = Normalizer.normalize(value, Normalizer.Form.NFKD)
            val unaccented = ACCENTS.replace(decomposed, "")
            return WHITESPACE.replace(unaccented, " ").trim().lowercase().ifEmpty { null }
        }
    },

    ISO_DATE(3, "Date", "A calendar date as YYYY-MM-DD. A date with a time is moved to UTC first.") {
        override fun normalize(value: String): String? {
            val text = value.trim()
            try {
                val utc = OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC)
                return utc.toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)
            } catch (_: DateTimeParseException) {
                return parseLocalDate(text)
            }
        }
    },

    DIGITS(4, "Digits", "The digits only.") {
        override fun normalize(value: String): String? {
            return digitsOf(value).ifEmpty { null }
        }
    },

    PHONE(5, "Phone number", "The digits only, without a leading 1 on an 11-digit number.") {
        override fun normalize(value: String): String? {
            val digits = digitsOf(value)
            if (digits.length == NANP_LENGTH_WITH_COUNTRY && digits.startsWith('1')) {
                return digits.substring(1)
            }
            return digits.ifEmpty { null }
        }
    },

    IDENTIFIER_FOLD(6, "Identifier", "Letters and digits only, in uppercase.") {
        override fun normalize(value: String): String? {
            return value.filter { it.isLetterOrDigit() }.uppercase().ifEmpty { null }
        }
    },

    CODE_FOLD(7, "Code", "Uppercase, without spaces or periods. Hyphens are kept.") {
        override fun normalize(value: String): String? {
            return value.filterNot { it.isWhitespace() || it == '.' }.uppercase().ifEmpty { null }
        }
    },

    EMAIL(8, "Email address", "Lowercase, without surrounding spaces.") {
        override fun normalize(value: String): String? {
            return value.trim().lowercase().ifEmpty { null }
        }
    },

    ISO_INSTANT(9, "Date and time", "A moment in time in UTC. The value must state its offset.") {
        override fun normalize(value: String): String? {
            try {
                return OffsetDateTime.parse(value.trim()).toInstant().toString()
            } catch (_: DateTimeParseException) {
                return null
            }
        }
    },

    ZIP5(10, "ZIP code", "The first five digits.") {
        override fun normalize(value: String): String? {
            val digits = digitsOf(value)
            if (digits.length < ZIP_LENGTH) {
                return null
            }
            return digits.substring(0, ZIP_LENGTH)
        }
    },
    ;

    /** Returns the standard form of [value], or null when the value has no form under this rule. */
    abstract fun normalize(value: String): String?

    companion object : DataEnumColumnType<NormalizationRule>() {
        private const val NANP_LENGTH_WITH_COUNTRY = 11
        private const val ZIP_LENGTH = 5
        private val ACCENTS = Regex("\\p{Mn}+")
        private val WHITESPACE = Regex("\\s+")

        private fun digitsOf(value: String): String {
            return value.filter { it.isDigit() }
        }

        private fun parseLocalDate(text: String): String? {
            try {
                return LocalDate.parse(text).format(DateTimeFormatter.ISO_LOCAL_DATE)
            } catch (_: DateTimeParseException) {
                return null
            }
        }
    }
}
