package org.tekfive.chalk.classification.pipeline

/**
 * One line of text that could be a marking. [start] and [end] are where the line is in the text, without the
 * spaces around it. [tidied] is the line as a marking pattern reads it: runs of spaces reduced to one and no
 * spaces around a slash, so `CUI // SP-CTI` reads as `CUI//SP-CTI` however a page was laid out or scanned.
 */
internal class MarkingLine(val start: Int, val end: Int, val tidied: String) {
    companion object {
        // A banner or a legend title is a few words. A longer line is a sentence, and reading it would only cost
        // time.
        private const val MAX_LENGTH = 300
        private val SPACES = Regex("\\s+")
        private val AROUND_SLASH = Regex(" ?/ ?")

        fun of(text: String): List<MarkingLine> {
            val lines = mutableListOf<MarkingLine>()
            var lineStart = 0
            while (lineStart <= text.length) {
                val lineBreak = text.indexOf('\n', lineStart)
                val lineEnd = if (lineBreak < 0) {
                    text.length
                } else {
                    lineBreak
                }
                val line = trimmed(text, lineStart, lineEnd)
                if (line != null) {
                    lines += line
                }
                lineStart = lineEnd + 1
            }
            return lines
        }

        private fun trimmed(text: String, lineStart: Int, lineEnd: Int): MarkingLine? {
            var start = lineStart
            var end = lineEnd
            while (start < end && text[start].isWhitespace()) {
                start++
            }
            while (end > start && text[end - 1].isWhitespace()) {
                end--
            }
            if (start == end || end - start > MAX_LENGTH) {
                return null
            }
            val tidied = text.substring(start, end).replace(SPACES, " ").replace(AROUND_SLASH, "/")
            return MarkingLine(start, end, tidied)
        }
    }
}
