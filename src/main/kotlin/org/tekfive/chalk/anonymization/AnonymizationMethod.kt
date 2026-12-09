package org.tekfive.chalk.anonymization

import org.tekfive.ack.Ack
import org.tekfive.chalk.classification.DataType
import java.util.UUID

/**
 * One way of hiding a value. A profile names a method for each data type.
 *
 * When several findings cover the same text, the method that leaves the least of the original is applied. From
 * the least left to the most: [Remove], [Redact], [Pseudonym], [Shift], [YearOnly], [Mask], [Keep].
 */
sealed class AnonymizationMethod {
    /** Higher leaves less of the original. It decides between methods that apply to the same text. */
    internal abstract val strictness: Int

    /** Returns what [original] becomes, or null when the value is taken out altogether. */
    internal abstract fun replace(original: String, context: MethodContext): String?

    /**
     * True when nothing of the original can be read in what the method leaves. A method that leaves part of it,
     * such as a mask, has to be applied with a look at the value, in case that part is a stricter finding.
     */
    internal open val hidesEverything: Boolean
        get() = false

    /** True when the method works only with an [AnonymizationKey]. */
    internal open val needsKey: Boolean
        get() = false

    /**
     * True when each original gets a replacement of its own, so a mapping can turn the replacement back. A
     * placeholder or a mask stands for many originals and cannot be turned back.
     */
    internal open val isRestorable: Boolean
        get() = false

    /** Whether what the method leaves is still a value of [type]. Most methods leave text that is not. */
    internal open fun leaves(type: ValueType): Boolean {
        return type == ValueType.TEXT
    }

    /** Leaves the value as it is. */
    object Keep : AnonymizationMethod() {
        override val strictness = 0

        override fun replace(original: String, context: MethodContext): String {
            return original
        }

        override fun leaves(type: ValueType): Boolean {
            return true
        }
    }

    /**
     * Hides the letters and digits of the value behind `*` and leaves its first [keepFirst] and last [keepLast]
     * of them readable, so `4111-1111-1111-1234` with the last 4 kept becomes `****-****-****-1234`, and a ZIP
     * code with the first 3 kept becomes `981**`. Spaces and punctuation stay where they are. A value with no
     * more letters and digits than are kept is hidden completely, because keeping them would show all of it.
     */
    class Mask(val keepFirst: Int = 0, val keepLast: Int = 0) : AnonymizationMethod() {
        init {
            require(keepFirst >= 0 && keepLast >= 0) { "The number of characters a mask keeps cannot be negative." }
        }

        override val strictness = 10

        override fun replace(original: String, context: MethodContext): String {
            val codePoints = original.codePoints().toArray()
            val maskable = codePoints.count { Character.isLetterOrDigit(it) }
            val isShown = maskable > keepFirst + keepLast

            val masked = StringBuilder(original.length)
            var seen = 0
            for (codePoint in codePoints) {
                if (!Character.isLetterOrDigit(codePoint)) {
                    masked.appendCodePoint(codePoint)
                    continue
                }
                val isKept = isShown && (seen < keepFirst || seen >= maskable - keepLast)
                if (isKept) {
                    masked.appendCodePoint(codePoint)
                } else {
                    masked.append(MASK_CHARACTER)
                }
                seen++
            }
            return masked.toString()
        }
    }

    /**
     * Leaves only the year of a date, so a birthdate of `03/14/1984` becomes `1984`. A value that must stay a
     * date becomes the first day of that year. A value with no four-digit year in it is redacted.
     */
    object YearOnly : AnonymizationMethod() {
        override val strictness = 30
        override val hidesEverything = true

        override fun replace(original: String, context: MethodContext): String? {
            val year = DateText.yearOf(original)
                ?: return context.unreadable()
            return when (context.type) {
                ValueType.DATE -> "$year-01-01"
                ValueType.DATE_TIME -> "$year-01-01T00:00:00Z"
                else -> year.toString()
            }
        }

        override fun leaves(type: ValueType): Boolean {
            return type == ValueType.TEXT || type == ValueType.DATE || type == ValueType.DATE_TIME
        }
    }

    /**
     * Moves a date by a hidden number of days, at most [maxDays] earlier or later and never zero. The date is
     * written back in the form it had. Every date anonymized with the same scope moves by the same number of
     * days, so the time between two events of one person stays true while the dates themselves do not.
     *
     * A date written as numbers with the day and month in doubt, such as `03/04/2027`, is read month first unless
     * [isDayFirst]. A value that is not a date in a form the method reads is redacted.
     */
    class Shift(val maxDays: Int, val isDayFirst: Boolean = false) : AnonymizationMethod() {
        init {
            require(maxDays >= 1) { "A date must be moved by at least one day." }
        }

        override val strictness = 40
        override val hidesEverything = true
        override val needsKey = true

        override fun replace(original: String, context: MethodContext): String? {
            val key = checkNotNull(context.key) { "Shifting a date needs an anonymization key." }
            val drawn = key.number(SHIFT_PURPOSE, listOf(context.scope ?: "")) % (maxDays * 2L)
            // The draw is spread over the days before and the days after, leaving out zero.
            val days = if (drawn < maxDays) {
                drawn - maxDays
            } else {
                drawn - maxDays + 1
            }
            val shifted = DateText.shift(original, days, isDayFirst)
            if (shifted == null) {
                return context.unreadable()
            }
            return shifted
        }

        override fun leaves(type: ValueType): Boolean {
            return type == ValueType.TEXT || type == ValueType.DATE || type == ValueType.DATE_TIME
        }
    }

    /**
     * Puts a made-up token where the value was, such as `Person-7F3A9C21`. The token comes from the key and the
     * value in its standard form, so the same person gets the same token in every document and table, however
     * the name was spelled, and two people get different ones. A value that must stay a number gets digits.
     *
     * The token begins with [prefix], or without one with the data type's name.
     */
    class Pseudonym(val prefix: String? = null) : AnonymizationMethod() {
        override val strictness = 60
        override val hidesEverything = true
        override val needsKey = true
        override val isRestorable = true

        override fun replace(original: String, context: MethodContext): String {
            val key = checkNotNull(context.key) { "A pseudonym needs an anonymization key." }
            val parts = listOf(context.dataTypeId?.toString() ?: "", context.standardFormOf(original))
            if (context.type == ValueType.NUMBER) {
                val digits = original.count { it.isDigit() }.coerceIn(MIN_DIGITS, AnonymizationKey.MAX_CHARACTERS)
                return key.digits(PSEUDONYM_PURPOSE, parts, digits)
            }
            val token = key.hex(PSEUDONYM_PURPOSE, parts, pseudonymCharacters())
            if (prefix != null) {
                return "$prefix-$token"
            }
            return "${context.tokenPrefix()}-$token"
        }

        override fun leaves(type: ValueType): Boolean {
            return type == ValueType.TEXT || type == ValueType.NUMBER
        }
    }

    /**
     * Puts a placeholder where the value was. Without a [placeholder] it is the data type's name in square
     * brackets, such as `[US Social Security Number]`. Every value of the data type gets the same placeholder,
     * so a redacted value cannot be restored.
     */
    class Redact(val placeholder: String? = null) : AnonymizationMethod() {
        override val strictness = 80
        override val hidesEverything = true

        override fun replace(original: String, context: MethodContext): String {
            if (placeholder != null) {
                return placeholder
            }
            return context.placeholder()
        }
    }

    /**
     * Takes the value out, so a field of a record is absent from the result. It applies to a whole value only: a
     * profile names another method for the same data type found inside longer text.
     */
    object Remove : AnonymizationMethod() {
        override val strictness = 100
        override val hidesEverything = true

        override fun replace(original: String, context: MethodContext): String? {
            return null
        }

        override fun leaves(type: ValueType): Boolean {
            return true
        }
    }

    internal companion object {
        const val MASK_CHARACTER = '*'
        const val UNNAMED_PLACEHOLDER = "[REDACTED]"
        const val UNNAMED_PREFIX = "Value"
        const val SHIFT_PURPOSE = "shift"
        const val PSEUDONYM_PURPOSE = "pseudonym"

        /** A number of fewer digits has too few values to give each original its own. */
        const val MIN_DIGITS = 6

        val pseudonymCharacters = Ack.int(
            "ANONYMIZATION_PSEUDONYM_CHARACTERS",
            8,
            min = 6,
            max = AnonymizationKey.MAX_CHARACTERS,
            description = "Hexadecimal characters in a pseudonym's token. Each character multiplies by 16 how " +
                "many different values can be told apart before two share a token.",
        )
    }
}

/** What a method may read about the value it replaces, besides the value itself. */
internal class MethodContext(
    val dataTypeId: UUID?,
    /** The data type whose rule chose the method. Null for one the anonymizer was not given. */
    val dataType: DataType?,
    /** What the value must still be afterward. */
    val type: ValueType = ValueType.TEXT,
    val key: AnonymizationKey? = null,
    /** What the application says the content belongs to, such as one person or one document. */
    val scope: String? = null,
) {
    /**
     * What a value becomes when a method cannot read it: a placeholder, or nothing when the value must stay
     * something a placeholder is not.
     */
    fun unreadable(): String? {
        if (type != ValueType.TEXT) {
            return null
        }
        return placeholder()
    }

    fun placeholder(): String {
        if (dataType == null) {
            return AnonymizationMethod.UNNAMED_PLACEHOLDER
        }
        return "[${dataType.name}]"
    }

    /** The data type's name with its spaces closed up, so a token is one word. */
    fun tokenPrefix(): String {
        if (dataType == null) {
            return AnonymizationMethod.UNNAMED_PREFIX
        }
        return dataType.name.trim().replace(SPACES, "-")
    }

    /** The value as the data type's normalization rule writes it, so two spellings of one value are equal. */
    fun standardFormOf(original: String): String {
        if (dataType == null) {
            return original.trim()
        }
        return dataType.normalizationRule.normalize(original) ?: original.trim()
    }

    private companion object {
        val SPACES = Regex("\\s+")
    }
}
