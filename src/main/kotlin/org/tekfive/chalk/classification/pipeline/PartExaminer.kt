package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.recognizer.MarkingVocabulary
import org.tekfive.chalk.classification.recognizer.ValidationOutcome
import org.tekfive.chalk.classification.recognizer.Validator
import org.slf4j.LoggerFactory
import org.tekfive.ack.Ack
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * A stretch of a part's text that is examined at once. [offset] is where it begins in the part. Its first
 * [seenBefore] characters are also the last of the piece before it, so a match that ends within them was already
 * found there and is not kept again.
 */
internal class Piece(val offset: Int, val text: String, val seenBefore: Int, val budget: RegexBudget) {
    /** The lines of the piece that could be a marking, found the first time a recognizer asks for them. */
    val lines: List<MarkingLine> by lazy { MarkingLine.of(text) }

    fun isRepeat(end: Int): Boolean {
        return end <= seenBefore
    }
}

/**
 * A field's name as a field-name rule reads it: the words of the name of what holds the field, then the words of
 * the field's own name, in lowercase with one space between words. `patient.homePhone` is read as
 * `patient home phone`, and the field's own name begins at [ownStart].
 */
internal class FieldName(val text: String, val ownStart: Int)

/** Where a field-name rule matched in a field's name, kept until every stage has run. */
internal class NameMatch(
    val dataTypeId: UUID,
    val detector: String,
    val score: Double,
    val start: Int,
    val end: Int,
) {
    val length: Int
        get() = end - start

    /** True when [other] lies wholly inside this match and is shorter. */
    fun takesIn(other: NameMatch): Boolean {
        return start <= other.start && other.end <= end && length > other.length
    }
}

/** One part while the stages examine it, with what they have found in it so far. */
internal class ExaminedPart(val part: ContentPart, val pieces: List<Piece>, val nameBudget: RegexBudget) {
    val findings = PartFindings()
    val nameMatches = mutableListOf<NameMatch>()

    /** Null for content whose path does not name what the value is. */
    val fieldName: FieldName? = if (part.kind.hasFieldName) {
        PartExaminer.fieldNameOf(part.path)
    } else {
        null
    }
    val pathWords: List<String> = if (part.kind.hasFieldName) {
        PartExaminer.wordsOf(part.path)
    } else {
        emptyList()
    }
}

/**
 * Runs the recognizers of a stage over one part.
 *
 * A score starts as the pattern's own. A validator then drops the match, leaves the score, or raises it to 1. A
 * context term in the field name or just before the match raises it by the pipeline's boost. A counter term there
 * drops the match.
 */
internal class PartExaminer(private val pipeline: CompiledPipeline) {
    /**
     * Prepares [part] for the stages. Text longer than one piece is cut into pieces that overlap, so something
     * that lies across the end of one piece is whole in the next.
     *
     * @throws IllegalStateException if the configured overlap is not less than half the piece length.
     */
    fun open(part: ContentPart): ExaminedPart {
        val length = pieceLength()
        val overlap = pieceOverlap()
        check(overlap * 2 < length) { "CLASSIFICATION_PIECE_OVERLAP must be less than half the piece length." }

        val text = part.text
        val pieces = mutableListOf<Piece>()
        var start = 0
        var seenBefore = 0
        while (true) {
            val end = pieceEnd(text, start, length, overlap)
            pieces += Piece(start, text.substring(start, end), seenBefore, newBudget())
            if (end == text.length) {
                break
            }
            start = end - overlap
            seenBefore = overlap
        }
        return ExaminedPart(part, pieces, newBudget())
    }

    /**
     * Where the piece that begins at [start] ends: after the last line break in its final stretch, or failing
     * that the last space, so a line or a word is not cut in two. Text with neither is cut at the full length.
     */
    private fun pieceEnd(text: String, start: Int, length: Int, overlap: Int): Int {
        val longest = start + length
        if (longest >= text.length) {
            return text.length
        }
        val earliest = longest - overlap
        val lineBreak = text.lastIndexOf('\n', longest - 1)
        if (lineBreak >= earliest) {
            return lineBreak + 1
        }
        for (index in longest - 1 downTo earliest) {
            if (text[index].isWhitespace()) {
                return index + 1
            }
        }
        // A character outside the basic plane is two positions. They are kept together.
        if (text[longest - 1].isHighSurrogate()) {
            return longest - 1
        }
        return longest
    }

    private fun newBudget(): RegexBudget {
        return RegexBudget(regexReadBudget())
    }

    fun examine(stage: CompiledStage, examined: ExaminedPart) {
        for (dataType in stage.dataTypes) {
            for (recognizer in dataType.recognizers) {
                if (!recognizer.reads(examined.part.kind)) {
                    continue
                }
                if (recognizer.readsFieldName) {
                    keepNameMatch(stage, recognizer, dataType, examined)
                } else {
                    for (piece in examined.pieces) {
                        keepValueMatches(stage, recognizer, dataType, examined, piece)
                    }
                }
            }
        }
        for (label in stage.labels) {
            for (recognizer in label.recognizers) {
                if (!recognizer.reads(examined.part.kind)) {
                    continue
                }
                for (piece in examined.pieces) {
                    keepMarkings(stage, recognizer, label, examined, piece)
                }
            }
        }
    }

    /**
     * Keeps every marking of [label] that [recognizer] finds in the piece. A match under the stage's threshold is
     * kept too, marked as not stating the label, so the application can show it to a person. So is a legend
     * inside quotation marks, which is a document telling its reader what a legend says and not carrying it.
     */
    private fun keepMarkings(
        stage: CompiledStage,
        recognizer: CompiledRecognizer,
        label: CompiledLabel,
        examined: ExaminedPart,
        piece: Piece,
    ) {
        for (pattern in recognizer.patterns) {
            val spans = if (recognizer.readsLines) {
                matchingLines(pattern, piece, examined.findings)
            } else {
                find(pattern.pattern, piece.text, piece.budget, examined.findings, pattern.hasTokens)
            }
            for (span in spans) {
                if (piece.isRepeat(span.end)) {
                    continue
                }
                val tokens = MarkingVocabulary.read(span.tokens ?: "")
                val isQuoted = !recognizer.readsLines && isQuoted(piece.text, span.start)
                examined.findings.markings += FoundMarking(
                    labelId = label.labelId,
                    recognizer = recognizer.name,
                    pattern = pattern.name,
                    score = pattern.score,
                    isStated = pattern.score >= stage.scoreThreshold && !isQuoted,
                    start = piece.offset + span.start,
                    end = piece.offset + span.end,
                    categories = tokens.categories,
                    controls = tokens.controls,
                )
            }
        }
    }

    /** True when [start] is inside quotation marks that were opened earlier on its line and not yet closed. */
    private fun isQuoted(text: String, start: Int): Boolean {
        val lineStart = text.lastIndexOf('\n', start - 1) + 1
        var isOpen = false
        for (index in lineStart until start) {
            when (text[index]) {
                '"' -> isOpen = !isOpen
                OPENING_QUOTE -> isOpen = true
                CLOSING_QUOTE -> isOpen = false
            }
        }
        return isOpen
    }

    /** The lines of the piece that [pattern] matches from their first character to their last. */
    private fun matchingLines(pattern: CompiledPattern, piece: Piece, findings: PartFindings): List<Span> {
        val spans = mutableListOf<Span>()
        for (line in piece.lines) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(patternDeadlineMillis().toLong())
            val bounded = BoundedText(line.tidied, MIN_READS, deadline, piece.budget)
            try {
                val matcher = pattern.pattern.matcher(bounded)
                if (matcher.matches()) {
                    spans += Span(line.start, line.end, emptyList(), tokensOf(matcher, pattern.hasTokens))
                }
                bounded.finish()
            } catch (e: RegexLimitExceeded) {
                log.warn("A classification pattern was stopped: {}", e.message)
                findings.gaps += GapReason.PATTERN_STOPPED
                return spans
            }
        }
        return spans
    }

    private fun tokensOf(matcher: Matcher, hasTokens: Boolean): String? {
        if (!hasTokens) {
            return null
        }
        return matcher.group(CompiledPattern.TOKENS_GROUP)
    }

    private fun keepNameMatch(
        stage: CompiledStage,
        recognizer: CompiledRecognizer,
        dataType: CompiledDataType,
        examined: ExaminedPart,
    ) {
        val fieldName = examined.fieldName
            ?: return
        var best: NameMatch? = null
        for (pattern in recognizer.patterns) {
            val span = nameSpan(pattern.pattern, fieldName, examined)
                ?: continue
            val detector = "${recognizer.name}/${pattern.name}"
            val match = NameMatch(dataType.dataTypeId, detector, pattern.score, span.start, span.end)
            // Of two expressions that are equally sure, the one that matched more of the name is kept.
            val isBetter = best == null || match.score > best.score ||
                (match.score == best.score && match.length > best.length)
            if (isBetter) {
                best = match
            }
        }
        if (best != null && best.score >= stage.scoreThreshold) {
            examined.nameMatches += best
        }
    }

    /**
     * Where [pattern] matches in the field's own name. Failing that, where it matches across the name of what
     * holds the field and the field's own name, so `patient.id` is read as a patient id. A match in the holder's
     * name alone says nothing about the field.
     */
    private fun nameSpan(pattern: Pattern, name: FieldName, examined: ExaminedPart): Span? {
        val own = find(pattern, name.text, examined.nameBudget, examined.findings, from = name.ownStart)
        if (own.isNotEmpty() || name.ownStart == 0) {
            return own.firstOrNull()
        }
        val across = find(pattern, name.text, examined.nameBudget, examined.findings)
        return across.firstOrNull { it.start < name.ownStart && it.end > name.ownStart }
    }

    /**
     * Turns the field-name matches of every stage into the part's findings. A match that lies inside a longer
     * match of another data type is left out, so `ip_address` is an IP address and not also an address.
     */
    fun settleNames(examined: ExaminedPart) {
        for (match in examined.nameMatches) {
            val isInsideLonger = examined.nameMatches.any { it.dataTypeId != match.dataTypeId && it.takesIn(match) }
            if (!isInsideLonger) {
                examined.findings.names += FoundName(match.dataTypeId, match.detector, match.score)
            }
        }
        examined.nameMatches.clear()
    }

    /** Keeps every place in the piece that [recognizer] matches with a score the stage accepts. */
    private fun keepValueMatches(
        stage: CompiledStage,
        recognizer: CompiledRecognizer,
        dataType: CompiledDataType,
        examined: ExaminedPart,
        piece: Piece,
    ) {
        val text = piece.text
        for (pattern in recognizer.patterns) {
            val detector = "${recognizer.name}/${pattern.name}"
            for (span in find(pattern.pattern, text, piece.budget, examined.findings)) {
                if (pattern.wholeValue && (span.start != 0 || span.end != examined.part.text.length)) {
                    continue
                }
                val validated = validated(recognizer.validator, text, span, pattern)
                    ?: continue
                if (piece.isRepeat(validated.end)) {
                    continue
                }
                val words = wordsNear(examined.pathWords, text, span.start)
                if (hasTerm(dataType.counterTerms, words)) {
                    continue
                }
                val score = withContext(validated.score, dataType, words)
                if (score >= stage.scoreThreshold) {
                    val start = piece.offset + span.start
                    val end = piece.offset + validated.end
                    val valueStart = piece.offset + span.valueStart
                    val valueEnd = piece.offset + minOf(span.valueEnd, validated.end)
                    val id = dataType.dataTypeId
                    examined.findings.places += FoundPlace(id, detector, score, start, end, valueStart, valueEnd)
                }
            }
        }
    }

    private fun validated(validator: Validator?, text: String, span: Span, pattern: CompiledPattern): Validated? {
        // The IBAN expression matches optional trailing groups that may belong to the next word, so each shorter
        // ending is tried until one passes.
        val ends = if (validator == Validator.IBAN_MOD97) {
            span.groupEnds
        } else {
            listOf(span.end)
        }
        for (end in ends) {
            when (validator?.validate(text.substring(span.start, end))) {
                ValidationOutcome.VALID -> return Validated(MAX_SCORE, end)
                ValidationOutcome.NOT_APPLICABLE, null -> return Validated(pattern.score, end)
                ValidationOutcome.INVALID -> continue
            }
        }
        return null
    }

    /** The words of the path, then the last words before the match. */
    private fun wordsNear(pathWords: List<String>, text: String, matchStart: Int): List<String> {
        val before = text.substring(maxOf(0, matchStart - CONTEXT_CHARACTERS), matchStart)
        return pathWords + wordsOf(before).takeLast(pipeline.contextWindow)
    }

    private fun withContext(score: Double, dataType: CompiledDataType, words: List<String>): Double {
        if (!hasTerm(dataType.contextTerms, words)) {
            return score
        }
        return minOf(maxOf(score + pipeline.contextBoost, pipeline.contextFloor), MAX_SCORE)
    }

    private fun hasTerm(terms: List<String>, words: List<String>): Boolean {
        val phrase = words.joinToString(" ")
        for (term in terms) {
            // A term of several words can only be found across words. A single word also counts inside a longer
            // one, so "ssn" is found in "ssns".
            val isFound = if (term.contains(' ')) {
                phrase.contains(term)
            } else {
                words.any { it.contains(term) }
            }
            if (isFound) {
                return true
            }
        }
        return false
    }

    /**
     * The non-empty matches of [pattern] in [text]. Empty, with a gap recorded, when a limit is hit.
     *
     * With [from] only the text from that position on is searched. `^` then matches at that position, and a
     * lookbehind still sees the text before it.
     */
    private fun find(
        pattern: Pattern,
        text: String,
        budget: RegexBudget,
        findings: PartFindings,
        hasTokens: Boolean = false,
        from: Int = 0,
    ): List<Span> {
        val maxReads = maxOf(MIN_READS, READS_PER_CHARACTER * text.length)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(patternDeadlineMillis().toLong())
        val bounded = BoundedText(text, maxReads, deadline, budget)
        val spans = mutableListOf<Span>()
        try {
            val matcher = pattern.matcher(bounded)
            if (from > 0) {
                matcher.region(from, text.length)
                matcher.useTransparentBounds(true)
            }
            val valueGroup = pattern.namedGroups()[VALUE_GROUP]
            while (matcher.find()) {
                if (matcher.end() > matcher.start()) {
                    val span = Span(matcher.start(), matcher.end(), groupEnds(matcher), tokensOf(matcher, hasTokens))
                    if (valueGroup != null && matcher.start(valueGroup) >= 0) {
                        span.valueStart = matcher.start(valueGroup)
                        span.valueEnd = matcher.end(valueGroup)
                    }
                    spans += span
                }
            }
            bounded.finish()
        } catch (e: RegexLimitExceeded) {
            // Neither the expression nor the text is logged: the text is the data being classified.
            log.warn("A classification pattern was stopped: {}", e.message)
            findings.gaps += GapReason.PATTERN_STOPPED
            return emptyList()
        } catch (_: StackOverflowError) {
            log.warn("A classification pattern overflowed the stack")
            findings.gaps += GapReason.PATTERN_STOPPED
            return emptyList()
        }
        return spans
    }

    /** Where each capture group of a match ends, longest first, or the end of the match when it has no groups. */
    private fun groupEnds(matcher: Matcher): List<Int> {
        val ends = mutableListOf<Int>()
        for (group in matcher.groupCount() downTo 1) {
            val end = matcher.end(group)
            if (end > matcher.start()) {
                ends += end
            }
        }
        if (ends.isEmpty()) {
            ends += matcher.end()
        }
        return ends
    }

    private class Span(val start: Int, val end: Int, val groupEnds: List<Int>, val tokens: String? = null) {
        /** Where the value itself is. The whole match, unless the expression names a group [VALUE_GROUP]. */
        var valueStart = start
        var valueEnd = end
    }

    private class Validated(val score: Double, val end: Int)

    companion object {
        private val log = LoggerFactory.getLogger(PartExaminer::class.java)

        private const val MAX_SCORE = 1.0
        private const val CONTEXT_CHARACTERS = 200

        /** The group of an expression that holds the value, when the expression also reads words before it. */
        private const val VALUE_GROUP = "value"
        private const val OPENING_QUOTE = '\u201C'
        private const val CLOSING_QUOTE = '\u201D'

        // The costliest catalog expression, the one for links, reads a few hundred characters for each character
        // of text that has many periods. An expression that backtracks without end passes any such multiple.
        private const val MIN_READS = 100_000L
        private const val READS_PER_CHARACTER = 2_000L
        private val WORD_BREAK = Regex("[^\\p{L}\\p{N}]+")
        private val CAMEL_CASE_BREAK = Regex("(?<=[\\p{Ll}\\p{N}])(?=\\p{Lu})")
        private val INDEX_SUFFIX = Regex("(\\[[0-9]*])+$")

        private val pieceLength = Ack.int(
            "CLASSIFICATION_PIECE_LENGTH",
            100_000,
            min = 2,
            description = "Longest stretch of text, in characters, a classification pipeline examines at once. " +
                "Longer text is examined in overlapping pieces.",
        )

        private val pieceOverlap = Ack.int(
            "CLASSIFICATION_PIECE_OVERLAP",
            2_000,
            min = 1,
            description = "Characters two neighboring pieces of a long text share. It must be longer than the " +
                "longest thing a pattern finds with the words before it, and less than half the piece length.",
        )

        private val patternDeadlineMillis = Ack.int(
            "CLASSIFICATION_PATTERN_DEADLINE_MILLIS",
            2_000,
            min = 1,
            description = "Milliseconds one classification pattern may run over one piece of text.",
        )

        private val regexReadBudget = Ack.long(
            "CLASSIFICATION_REGEX_READ_BUDGET",
            2_000_000_000L,
            min = 1,
            description = "Characters the patterns of a pipeline may read in total over one piece of text.",
        )

        /**
         * The name of the field at [path]: the last part of the path, after the part before it, each without an
         * array index. `patient.phones[0]` gives `patient phones`, with `phones` as the field's own name.
         */
        fun fieldNameOf(path: String): FieldName {
            val parts = path.split('.', '/').map { it.replace(INDEX_SUFFIX, "") }.filter { it.isNotEmpty() }
            val own = wordsOf(parts.lastOrNull() ?: "").joinToString(" ")
            val holder = wordsOf(parts.dropLast(1).lastOrNull() ?: "").joinToString(" ")
            if (holder.isEmpty()) {
                return FieldName(own, 0)
            }
            return FieldName("$holder $own", holder.length + 1)
        }

        /** The words of [text] in lowercase, with a name such as `homePhone` split into its words. */
        fun wordsOf(text: String): List<String> {
            val spaced = text.replace(CAMEL_CASE_BREAK, " ")
            return spaced.split(WORD_BREAK).filter { it.isNotEmpty() }.map { it.lowercase() }
        }
    }
}
