package org.tekfive.chalk.classification.recognizer

import org.tekfive.jfk.FromJsonObject
import org.tekfive.jfk.ToJsonObject

/** How a recognizer looks for a data type. */
enum class RecognizerKind {
    /** Regular expressions run over the value. */
    PATTERN,

    /** A list of exact words or phrases looked for in the value. */
    DENY_LIST,

    /**
     * Regular expressions run over the field's name, read as lowercase words with one space between them. A
     * match begins at the start of a word and says the whole value is of the data type.
     */
    FIELD_NAME,

    /**
     * Regular expressions that must each match a whole line of the text. It finds a handling marking such as a
     * banner, which stands on a line by itself, and not a sentence that mentions one. It states a label.
     */
    MARKING,
}

/**
 * One regular expression and how sure a match is, from 0 to 1. With [wholeValue] the expression must match the
 * entire value, not a part of it.
 *
 * In a recognizer of a label, a group named `tokens` holds the categories and controls a marking names. They are
 * read with [MarkingVocabulary].
 */
class ScoredPattern(
    val name: String,
    val regex: String,
    val score: Double,
    val wholeValue: Boolean = false,
) : ToJsonObject {
    companion object : FromJsonObject<ScoredPattern> {
        /**
         * A pattern that finds [phrase] whatever white space separates its words, so a legend is found when its
         * lines are wrapped differently.
         */
        fun forPhrase(name: String, phrase: String, score: Double): ScoredPattern {
            val words = phrase.split(' ').map { Regex.escape(it) }
            return ScoredPattern(name, words.joinToString("\\s+"), score)
        }
    }
}

/**
 * One way of finding a data type in a value or its field name. Recognizers are written in code, as part of a data
 * type template, and are copied into each published pipeline version.
 *
 * [patterns] apply to PATTERN, FIELD_NAME and MARKING, [terms] and [termScore] to DENY_LIST. A [validator] checks
 * the text a pattern matched, for example with a checksum.
 *
 * [appliesTo] lists the kinds of content the recognizer reads. Empty means every kind. A FIELD_NAME recognizer
 * reads only kinds that have a field name, whatever is listed.
 */
class Recognizer(
    val name: String,
    val kind: RecognizerKind,
    val patterns: List<ScoredPattern> = emptyList(),
    val terms: List<String> = emptyList(),
    val termScore: Double = 0.0,
    val validator: Validator? = null,
    val appliesTo: List<ContentKind> = emptyList(),
) : ToJsonObject {
    companion object : FromJsonObject<Recognizer> {
        private const val FIELD_NAME_SCORE = 0.6

        /**
         * A recognizer that classifies a value by its field name, with one pattern for each expression.
         *
         * An expression is matched in the field's own name, where `^` and `$` are the ends of that name and a
         * lookbehind can see the name of what holds the field. An expression that does not match there is tried
         * across both names, so `patient.?id` finds the field `id` of `patient`.
         */
        fun forFieldName(name: String, vararg regexes: String): Recognizer {
            val patterns = regexes.mapIndexed { index, regex ->
                ScoredPattern("Field ${index + 1}", regex, FIELD_NAME_SCORE)
            }
            return Recognizer(name, RecognizerKind.FIELD_NAME, patterns)
        }

        /** A recognizer whose [patterns] must each match a whole line, read in the kinds of content given. */
        fun forMarking(name: String, appliesTo: List<ContentKind>, vararg patterns: ScoredPattern): Recognizer {
            return Recognizer(name, RecognizerKind.MARKING, patterns.toList(), appliesTo = appliesTo)
        }
    }
}
