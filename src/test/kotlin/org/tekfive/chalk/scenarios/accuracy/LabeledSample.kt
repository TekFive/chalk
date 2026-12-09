package org.tekfive.chalk.scenarios.accuracy

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.RecognizerKind

/** A stretch of a sample's text that holds one kind of data. [end] is not included. */
class ExpectedSpan(
    val template: DataTypeTemplate,
    val start: Int,
    val end: Int,
    /**
     * Other data types that are also a right answer for this place, such as an account number for a bank account
     * number. Reporting one of them counts as finding the place.
     */
    val alsoRight: Set<DataTypeTemplate> = emptySet(),
    /**
     * True for a place a classifier may report or leave out, such as "woman" in a sentence for a gender identity.
     * It is not counted as labeled, and reporting it is not wrong.
     */
    val isOptional: Boolean = false,
) {
    fun accepts(template: DataTypeTemplate): Boolean {
        return template == this.template || template in alsoRight
    }

    fun overlaps(start: Int, end: Int): Boolean {
        return start < this.end && this.start < end
    }
}

/**
 * One made-up piece of content and the data it holds, written by a person. A sample that holds nothing checks
 * that a classifier does not report text that only looks like sensitive data.
 */
class LabeledSample(
    /** The file and line the sample came from, such as `identifiers:12`. */
    val id: String,
    val path: String,
    val kind: ContentKind,
    val text: String,
    val expected: List<ExpectedSpan>,
    /** The page of a document the sample is on. Null for content that has no pages. */
    val page: Int? = null,
) {
    /**
     * True when a recognizer can find [template] in this sample. A recognizer reads a value's text, or a field's
     * name where the content has one.
     */
    fun canBeRecognized(template: DataTypeTemplate): Boolean {
        for (recognizer in template.recognizers) {
            if (recognizer.kind == RecognizerKind.PATTERN || recognizer.kind == RecognizerKind.DENY_LIST) {
                return true
            }
            if (recognizer.kind == RecognizerKind.FIELD_NAME && kind.hasFieldName) {
                return true
            }
        }
        return false
    }

    companion object {
        private const val SEPARATOR = " :: "
        private val MARKED = Regex("""\[\[(\??)([A-Z0-9_/]+)\|(.*?)]]""", RegexOption.DOT_MATCHES_ALL)

        /**
         * Reads the samples of `accuracy/[name].txt`. A line is `KIND path :: text`, or `KIND path@page :: text`
         * for a part of a document. Blank lines and lines that start with `#` are passed over. In the text:
         *
         * - `[[TEMPLATE|value]]` marks a value of a data type.
         * - `[[TEMPLATE/OTHER|value]]` marks one for which a second data type is also a right answer.
         * - `[[?TEMPLATE|value]]` marks one that may be reported or left out.
         * - `\n` is a line break.
         */
        fun load(name: String): List<LabeledSample> {
            val samples = mutableListOf<LabeledSample>()
            for ((number, line) in lines(name)) {
                samples.add(parse("$name:$number", line))
            }
            return samples
        }

        /** The lines of `accuracy/[name].txt` that hold something, each with its line number. */
        internal fun lines(name: String): List<Pair<Int, String>> {
            val resource = "/accuracy/$name.txt"
            val stream = requireNotNull(LabeledSample::class.java.getResourceAsStream(resource)) { "No $resource." }
            val all = stream.bufferedReader().use { it.readLines() }

            val kept = mutableListOf<Pair<Int, String>>()
            for ((index, line) in all.withIndex()) {
                if (line.isNotBlank() && !line.startsWith("#")) {
                    kept.add(Pair(index + 1, line))
                }
            }
            return kept
        }

        fun parse(id: String, line: String): LabeledSample {
            val head = line.substringBefore(SEPARATOR)
            require(head != line) { "Sample $id has no '$SEPARATOR'." }
            val kind = ContentKind.valueOf(head.substringBefore(' '))
            val place = head.substringAfter(' ').trim()
            val path = place.substringBefore('@')
            val page = place.substringAfter('@', "").toIntOrNull()
            val marked = line.substringAfter(SEPARATOR).replace("\\n", "\n")

            val text = StringBuilder()
            val expected = mutableListOf<ExpectedSpan>()
            var position = 0
            for (match in MARKED.findAll(marked)) {
                text.append(marked, position, match.range.first)
                val start = text.length
                text.append(match.groupValues[3])
                val templates = match.groupValues[2].split('/').map { DataTypeTemplate.valueOf(it) }
                val isOptional = match.groupValues[1].isNotEmpty()
                expected.add(ExpectedSpan(templates.first(), start, text.length, templates.drop(1).toSet(), isOptional))
                position = match.range.last + 1
            }
            text.append(marked, position, marked.length)
            return LabeledSample(id, path, kind, text.toString(), expected, page)
        }
    }
}
