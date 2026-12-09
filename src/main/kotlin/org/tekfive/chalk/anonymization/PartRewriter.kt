package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.FoundPlace
import org.tekfive.chalk.classification.pipeline.PartFindings
import java.util.UUID

/** One data type found in a part, with the method its treatment names for where it was found. */
internal class Found(
    val dataTypeId: UUID,
    val score: Double,
    val start: Int,
    val end: Int,
    val method: AnonymizationMethod,
) {
    val isHidden: Boolean
        get() = method.strictness > AnonymizationMethod.Keep.strictness

    /** True when this finding decides the method over [other]: the stricter method, then the surer match. */
    fun outranks(other: Found): Boolean {
        if (method.strictness != other.method.strictness) {
            return method.strictness > other.method.strictness
        }
        return score > other.score
    }

    companion object {
        /** The finding that decides the method, or null when none of [found] is hidden. */
        fun strictest(found: List<Found>): Found? {
            var chosen: Found? = null
            for (one in found) {
                if (one.isHidden && (chosen == null || one.outranks(chosen))) {
                    chosen = one
                }
            }
            return chosen
        }
    }
}

/** Findings that overlap, replaced together as one stretch so no piece of any of them is left behind. */
internal class Stretch(first: Found) {
    val start = first.start
    var end = first.end
    var chosen = first
    val dataTypeIds = linkedSetOf(first.dataTypeId)

    fun add(found: Found) {
        end = maxOf(end, found.end)
        dataTypeIds += found.dataTypeId
        if (found.outranks(chosen)) {
            chosen = found
        }
    }
}

/**
 * Applies a profile to one part, from what a pipeline found in it.
 *
 * A data type is the whole value when the field's name or the application says so, or when its match leaves only
 * blank space around it. Any other match is a stretch inside the value.
 */
internal class PartRewriter(
    private val profile: AnonymizationProfile,
    private val dataTypesById: Map<UUID, DataType>,
    private val replacer: Replacer,
) {
    /**
     * [declared] are the data types the application states for the part's whole value. A value whose [type] is
     * not text is never a sentence, so everything found in it counts as the whole value.
     */
    fun rewrite(
        part: ContentPart,
        findings: PartFindings,
        declared: Set<UUID>,
        type: ValueType,
        call: Call,
        scope: String?,
        isDayFirst: Boolean? = null,
    ): AnonymizedPart {
        val text = part.text
        val firstFilled = text.indexOfFirst { !it.isWhitespace() }
        val lastFilled = text.indexOfLast { !it.isWhitespace() }
        val whole = mutableListOf<Found>()
        val inside = mutableListOf<Found>()

        for (dataTypeId in declared) {
            whole += wholeValue(dataTypeId, STATED_SCORE, text)
        }
        for (name in findings.names) {
            whole += wholeValue(name.dataTypeId, name.score, text)
        }
        for (place in findings.places) {
            val range = rangeOf(place, text)
            if (range.isEmpty()) {
                continue
            }
            // Nothing but blank space lies outside the match, so it is the whole value.
            val isWhole = range.first <= firstFilled && range.last >= lastFilled
            if (isWhole || type != ValueType.TEXT) {
                whole += wholeValue(place.dataTypeId, place.score, text)
            } else {
                val method = treatmentOf(place.dataTypeId).inText
                inside += Found(place.dataTypeId, place.score, range.first, range.last + 1, method)
            }
        }

        val hiddenInside = inside.filter { it.isHidden }
        val wholeChoice = Found.strictest(whole)
        if (wholeChoice != null) {
            return replaceWhole(part, wholeChoice, whole, hiddenInside, type, call, scope, isDayFirst)
        }
        return replaceInside(part, hiddenInside, call, scope, isDayFirst)
    }

    private fun wholeValue(dataTypeId: UUID, score: Double, text: String): Found {
        return Found(dataTypeId, score, 0, text.length, treatmentOf(dataTypeId).wholeValue)
    }

    private fun treatmentOf(dataTypeId: UUID): Treatment {
        return profile.treatmentOf(dataTypeId, dataTypesById[dataTypeId])
    }

    /**
     * Replaces the whole value. A stricter method called for by something inside the value is used in place of
     * the whole value's own, because a method such as a mask leaves part of the value readable and that part
     * could be the stricter finding.
     *
     * A method that would not leave a value of [type] gives way to removing the value: a number that must stay a
     * number cannot become a placeholder, and leaving it readable is not an option.
     */
    private fun replaceWhole(
        part: ContentPart,
        wholeChoice: Found,
        whole: List<Found>,
        inside: List<Found>,
        type: ValueType,
        call: Call,
        scope: String?,
        isDayFirst: Boolean?,
    ): AnonymizedPart {
        var chosen = wholeChoice
        val dataTypeIds = LinkedHashSet<UUID>()
        for (one in whole) {
            if (one.isHidden) {
                dataTypeIds += one.dataTypeId
            }
        }
        for (one in inside) {
            dataTypeIds += one.dataTypeId
            if (one.method.strictness > chosen.method.strictness) {
                chosen = one
            }
        }

        val method = if (chosen.method.leaves(type)) {
            chosen.method
        } else {
            AnonymizationMethod.Remove
        }
        val replaced = replacer.replace(method, chosen.dataTypeId, part.text, type, call, scope, isDayFirst)
        val newEnd = replaced?.length ?: 0
        val replacement = Replacement(
            dataTypeId = chosen.dataTypeId,
            dataTypeIds = dataTypeIds,
            method = method,
            start = 0,
            end = part.text.length,
            newStart = 0,
            newEnd = newEnd,
            isWholeValue = true,
        )
        return AnonymizedPart(part.path, part.kind, part.page, replaced, listOf(replacement))
    }

    private fun replaceInside(
        part: ContentPart,
        hidden: List<Found>,
        call: Call,
        scope: String?,
        isDayFirst: Boolean?,
    ): AnonymizedPart {
        val text = part.text
        if (hidden.isEmpty()) {
            return AnonymizedPart(part.path, part.kind, part.page, text, emptyList())
        }

        val rewritten = StringBuilder(text.length)
        val replacements = mutableListOf<Replacement>()
        var cursor = 0
        for (stretch in stretchesOf(hidden)) {
            rewritten.append(text, cursor, stretch.start)
            val chosen = stretch.chosen
            val original = text.substring(stretch.start, stretch.end)
            // A method for text never removes, so there is always something to put in its place.
            val type = ValueType.TEXT
            val made = replacer.replace(chosen.method, chosen.dataTypeId, original, type, call, scope, isDayFirst)
            val replaced = made ?: ""
            val newStart = rewritten.length
            rewritten.append(replaced)
            replacements += Replacement(
                dataTypeId = chosen.dataTypeId,
                dataTypeIds = stretch.dataTypeIds,
                method = chosen.method,
                start = stretch.start,
                end = stretch.end,
                newStart = newStart,
                newEnd = rewritten.length,
                isWholeValue = false,
            )
            cursor = stretch.end
        }
        rewritten.append(text, cursor, text.length)
        return AnonymizedPart(part.path, part.kind, part.page, rewritten.toString(), replacements)
    }

    /** Joins findings that overlap, in order of position. */
    private fun stretchesOf(hidden: List<Found>): List<Stretch> {
        val stretches = mutableListOf<Stretch>()
        for (found in hidden.sortedWith(compareBy({ it.start }, { it.end }))) {
            val last = stretches.lastOrNull()
            if (last != null && found.start < last.end) {
                last.add(found)
            } else {
                stretches += Stretch(found)
            }
        }
        return stretches
    }

    /**
     * The positions to replace for [place]. A pattern says where the value itself is. A model does not, and its
     * answer can stop inside a word or take in the space around the value, so its range is trimmed of blank
     * space and then widened to the ends of the words it touches.
     */
    private fun rangeOf(place: FoundPlace, text: String): IntRange {
        val valueStart = place.valueStart
        val valueEnd = place.valueEnd
        if (valueStart != null && valueEnd != null) {
            val start = valueStart.coerceIn(0, text.length)
            return start..<valueEnd.coerceIn(start, text.length)
        }

        var start = place.start.coerceIn(0, text.length)
        var end = place.end.coerceIn(start, text.length)
        while (start < end && text[start].isWhitespace()) {
            start++
        }
        while (end > start && text[end - 1].isWhitespace()) {
            end--
        }
        if (start == end) {
            return IntRange.EMPTY
        }
        while (start > 0 && isInWord(text[start - 1]) && isInWord(text[start])) {
            start--
        }
        while (end < text.length && isInWord(text[end - 1]) && isInWord(text[end])) {
            end++
        }
        return start..<end
    }

    /** A character outside the basic plane is two positions. Both count, so the two are never separated. */
    private fun isInWord(character: Char): Boolean {
        return character.isLetterOrDigit() || character.isSurrogate()
    }

    private companion object {
        /** The score of a data type the application states. Nothing a pipeline finds is surer. */
        const val STATED_SCORE = 1.0
    }
}
