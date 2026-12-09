package org.tekfive.chalk.classification.model

private val WHITE_SPACE = Regex("\\s+")
private const val CODE_CHARACTERS = "_@="

/** Small words inside a name that are written in lowercase. */
private val NAME_PARTICLES = setOf(
    "and", "or", "of", "the", "de", "del", "della", "der", "di", "da", "du", "la", "le", "van", "von", "bin",
    "al", "el", "st",
)

/** Words a model takes for a person when they begin a sentence. None of them names anyone. */
private val NOT_NAMES = setOf(
    "i", "me", "my", "he", "him", "his", "she", "her", "hers", "they", "them", "their", "we", "us", "our",
    "you", "your", "nobody", "someone", "anyone", "everyone",
    "mother", "father", "mom", "dad", "son", "daughter", "brother", "sister", "wife", "husband", "spouse",
    "parent", "guardian", "child", "family",
    "patient", "pt", "applicant", "guarantor", "subscriber", "member", "beneficiary", "caller", "client",
    "customer", "user", "provider", "doctor", "dr", "nurse", "physician", "clinician", "contractor",
    "offeror", "employee", "mr", "mrs", "ms", "miss",
)

private val AGE = Regex("""\b\d{1,3}[- ]?(?:year|yr)s?[- ]old\b|\baged?\s*\d{1,3}\b""", RegexOption.IGNORE_CASE)

/** A year alone, a date with two or three numbers, or a time of day. */
private val NUMERIC_DATE = Regex(
    """(?:19|20)\d{2}|\d{1,2}[/.-]\d{1,2}(?:[/.-]\d{2,4})?|\d{1,2}/\d{4}|\d{4}[/.-]\d{1,2}(?:[/.-]\d{1,2})?""" +
        """|\d{1,2}:\d{2}(?::\d{2})?""",
)


/**
 * What the text of a model's answer must look like to be believed.
 *
 * A language model labels the words it is shown whatever they are, with a score that does not tell a right
 * answer from a wrong one: it calls a pronoun a person and a bare account number a date as surely as it names a
 * real person or date. A shape rules out the answers that cannot be what the label says.
 */
enum class AnswerShape {
    /** Any text. */
    ANY,

    /** Words of the language. Not the name of a setting, such as `api_key`. */
    WORDS,

    /** The name of a person or a group: capitalized words with no digits, and not only pronouns and roles. */
    NAME,

    /** A named place or an address. It has a capitalized word, and is not one code such as `M54.5`. */
    PLACE,

    /** A date or a time in words, or in a usual numeric form. Not a bare number, an age, or a setting's name. */
    DATE,
    ;

    fun accepts(text: String): Boolean {
        return when (this) {
            ANY -> true
            WORDS -> text.none { it in CODE_CHARACTERS }
            NAME -> isName(text)
            PLACE -> isPlace(text)
            DATE -> isDate(text)
        }
    }

    private fun isName(text: String): Boolean {
        if (text.any { it.isDigit() || it in CODE_CHARACTERS }) {
            return false
        }
        var hasName = false
        for (word in text.split(WHITE_SPACE)) {
            val letters = word.trim { !it.isLetter() }
            val lowercase = letters.lowercase()
            if (letters.isEmpty() || lowercase in NAME_PARTICLES) {
                continue
            }
            if (!letters[0].isUpperCase()) {
                return false
            }
            if (lowercase !in NOT_NAMES) {
                hasName = true
            }
        }
        return hasName
    }

    private fun isPlace(text: String): Boolean {
        // "Tacoma" names a place. "the front desk" and "room 415" do not.
        val hasName = text.split(WHITE_SPACE).any { word -> word.firstOrNull { it.isLetter() }?.isUpperCase() == true }
        if (!hasName) {
            return false
        }
        val isOneWord = text.trim().none { it.isWhitespace() }
        return !(isOneWord && text.any { it.isDigit() || it in CODE_CHARACTERS })
    }

    private fun isDate(text: String): Boolean {
        if (text.any { it in CODE_CHARACTERS } || AGE.containsMatchIn(text)) {
            return false
        }
        if (text.any { it.isLetter() }) {
            return true
        }
        return NUMERIC_DATE.matches(text.trim())
    }
}
