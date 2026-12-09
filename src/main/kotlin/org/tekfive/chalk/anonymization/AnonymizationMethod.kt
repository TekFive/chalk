package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.DataType

/**
 * One way of hiding a value. A profile names a method for each data type.
 *
 * When several findings cover the same text, the method that leaves the least of the original is applied. From
 * the least left to the most: [Remove], [Redact], [Mask], [Keep].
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
     * Hides the letters and digits of the value behind `*` and leaves its last [keepLast] of them readable, so
     * `4111-1111-1111-1234` with 4 kept becomes `****-****-****-1234`. Spaces and punctuation stay where they
     * are. A value with no more than [keepLast] letters and digits is hidden completely, because keeping them
     * would show all of it.
     */
    class Mask(val keepLast: Int) : AnonymizationMethod() {
        init {
            require(keepLast >= 0) { "The number of characters a mask keeps cannot be negative." }
        }

        override val strictness = 10

        override fun replace(original: String, context: MethodContext): String {
            val codePoints = original.codePoints().toArray()
            val maskable = codePoints.count { Character.isLetterOrDigit(it) }
            var toHide = if (maskable > keepLast) maskable - keepLast else maskable

            val masked = StringBuilder(original.length)
            for (codePoint in codePoints) {
                if (Character.isLetterOrDigit(codePoint) && toHide > 0) {
                    masked.append(MASK_CHARACTER)
                    toHide--
                } else {
                    masked.appendCodePoint(codePoint)
                }
            }
            return masked.toString()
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
            val dataType = context.dataType
                ?: return UNNAMED_PLACEHOLDER
            return "[${dataType.name}]"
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
    }
}

/** What a method may read about the value it replaces, besides the value itself. */
internal class MethodContext(
    /** The data type whose rule chose the method. Null for one the anonymizer was not given. */
    val dataType: DataType?,
)
