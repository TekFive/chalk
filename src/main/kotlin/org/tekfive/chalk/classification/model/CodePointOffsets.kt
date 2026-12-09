package org.tekfive.chalk.classification.model

/**
 * Converts positions counted in code points into positions in [text] as the JVM counts them. Python counts a
 * character outside the basic plane, such as an emoji, as one position and the JVM counts it as two, so every
 * position after such a character differs by one.
 */
internal class CodePointOffsets(private val text: String) {
    private val codePointCount = text.codePointCount(0, text.length)

    // With no such character in the text both counts agree and nothing needs converting.
    private val isIdentity = codePointCount == text.length

    /**
     * [codePoint] may equal the number of code points, for the end of a span that reaches the end of the text.
     *
     * @throws IllegalArgumentException if [codePoint] is outside the text.
     */
    fun toUtf16(codePoint: Int): Int {
        require(codePoint in 0..codePointCount) { "A position is outside the text." }
        if (isIdentity) {
            return codePoint
        }
        return text.offsetByCodePoints(0, codePoint)
    }
}
