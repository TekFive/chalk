package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.LabelClassification
import java.time.Instant
import java.util.UUID

/**
 * One examination of content that arrives a few parts at a time, such as a long document read page by page. It
 * keeps what was found and none of the text, so the application never has to hold the whole content at once.
 *
 * ```kotlin
 * val examination = classifier.begin()
 * for (page in pages) {
 *     examination.add(partsOf(page))
 * }
 * val inspection = examination.finish()
 * ```
 *
 * An examination begun with a [FoundValueReceiver] hands it the text of each value a pattern finds, as it is found.
 *
 * An examination is used by one thread at a time.
 */
class Examination internal constructor(
    private val classifier: PipelineClassifier,
    private val digest: String,
    private val at: Instant,
    private val maxSpans: Int,
    private val maxGaps: Int,
    private val receiver: FoundValueReceiver? = null,
) {
    private val collected = LinkedHashMap<Pair<String, UUID>, Collected>()
    private val labels = LinkedHashMap<UUID, CollectedLabel>()
    private val gaps = mutableListOf<CoverageGap>()
    private var parts = 0
    private var characters = 0L
    private var incompleteParts = 0
    private var leftOutParts = 0

    /** Examines [parts] and keeps what is found in them. Blank parts are passed over. */
    fun add(parts: List<ContentPart>) {
        val present = parts.filter { it.text.isNotBlank() }
        val examined = classifier.examine(present)
        keep(examined)
        handOver(examined)
    }

    /** Gives the receiver the text of each place a pattern matched, while the part's text is still at hand. */
    private fun handOver(examined: List<ExaminedPart>) {
        val to = receiver
            ?: return
        for (one in examined) {
            for (place in one.findings.places) {
                val start = place.valueStart
                val end = place.valueEnd
                if (start != null && end != null) {
                    to.found(one.part.path, place.dataTypeId, one.part.text.substring(start, end))
                }
            }
        }
    }

    /** Keeps what the stages found in parts that were examined outside this examination. */
    internal fun keep(examined: List<ExaminedPart>) {
        for (one in examined) {
            keep(one.part, one.findings)
        }
    }

    /**
     * Records that [parts] parts of the content were not handed over. The classification is then incomplete, so
     * its data is handled at the strictest level.
     *
     * An application that needs only the level can stop once [classified] is at the strictest level and leave
     * the rest out, because more content can only raise a level. One that needs every place the data is, for
     * example to redact it, has to hand over everything.
     */
    fun leaveOut(parts: Int) {
        require(parts >= 0) { "The number of parts left out cannot be negative." }
        leftOutParts += parts
    }

    private fun keep(part: ContentPart, findings: PartFindings) {
        parts++
        characters += part.text.length
        if (findings.gaps.isNotEmpty()) {
            incompleteParts++
        }
        for (reason in findings.gaps) {
            if (gaps.size < maxGaps) {
                gaps += CoverageGap(part.path, part.page, reason)
            }
        }
        for (name in findings.names) {
            val collected = collectedAt(part.path, name.dataTypeId)
            collected.isWholeValue = true
            collected.addBest(name.detector, name.score)
        }
        for (place in findings.places) {
            collectedAt(part.path, place.dataTypeId).add(place, part.page)
        }
        for (marking in findings.markings) {
            labels.getOrPut(marking.labelId) { CollectedLabel(maxSpans) }.add(marking, part)
        }
    }

    private fun collectedAt(path: String, dataTypeId: UUID): Collected {
        return collected.getOrPut(Pair(path, dataTypeId)) { Collected(maxSpans) }
    }

    /**
     * The classification of the parts added so far: one statement for each path and data type, and one for each
     * label a marking states, each with its highest-scoring match as its source.
     */
    fun classified(): ClassifiedData {
        val fields = mutableListOf<FieldClassification>()
        for ((key, found) in collected) {
            val source = ClassificationSource.Detected(digest, found.bestDetector, found.bestScore, at)
            fields += FieldClassification(key.first, key.second, source)
        }
        val stated = mutableListOf<LabelClassification>()
        for ((labelId, found) in labels) {
            if (found.isStated) {
                val source = ClassificationSource.Detected(digest, found.bestDetector, scoreOf(found), at)
                stated += LabelClassification(labelId, source)
            }
        }
        return ClassifiedData(fields, stated, isComplete = coverage().isComplete)
    }

    private fun scoreOf(label: CollectedLabel): Double {
        if (!label.isStated) {
            return label.bestMentionScore
        }
        if (label.isCorroborated) {
            return classifier.corroborated(label.bestScore)
        }
        return label.bestScore
    }

    private fun labelFindings(): List<LabelFinding> {
        val findings = mutableListOf<LabelFinding>()
        for ((labelId, found) in labels) {
            findings += LabelFinding(
                labelId = labelId,
                isStated = found.isStated,
                score = scoreOf(found),
                count = found.count,
                mentions = found.mentions,
                pages = found.pages.size,
                places = found.places.toList(),
                categories = found.categories.toSet(),
                controls = found.controls.toSet(),
            )
        }
        return findings
    }

    private fun coverage(): Coverage {
        return Coverage(parts, characters, incompleteParts, leftOutParts, gaps.toList())
    }

    /** The classification of everything added, with where each data type was found and how many times. */
    fun finish(): Inspection {
        val findings = mutableListOf<FieldFinding>()
        for ((key, found) in collected) {
            findings += FieldFinding(key.first, key.second, found.count, found.foundSpans(), found.isWholeValue)
        }
        return Inspection(classified(), findings, labelFindings(), coverage())
    }

    /** What has been found of one label's markings. */
    private class CollectedLabel(private val maxPlaces: Int) {
        var bestDetector = ""
        var bestScore = -1.0
        var bestMentionScore = 0.0
        var count = 0
        var mentions = 0
        val pages = HashSet<Int>()
        val places = ArrayList<MarkingPlace>()
        val categories = LinkedHashSet<String>()
        val controls = LinkedHashSet<String>()
        private val recognizers = HashSet<String>()
        private val countByDetector = HashMap<String, Int>()

        val isStated: Boolean
            get() = count > 0

        /** True when the marking is on more than one page, or two kinds of marking agree. */
        val isCorroborated: Boolean
            get() = pages.size > 1 || recognizers.size > 1

        fun add(marking: FoundMarking, part: ContentPart) {
            if (!marking.isStated) {
                mentions++
                bestMentionScore = maxOf(bestMentionScore, marking.score)
                return
            }
            val detector = "${marking.recognizer}/${marking.pattern}"
            if (marking.score > bestScore) {
                bestDetector = detector
                bestScore = marking.score
            }
            val foundByDetector = (countByDetector[detector] ?: 0) + 1
            countByDetector[detector] = foundByDetector
            count = maxOf(count, foundByDetector)
            recognizers += marking.recognizer
            part.page?.let { pages += it }
            categories += marking.categories
            controls += marking.controls
            if (places.size < maxPlaces) {
                places += MarkingPlace(part.path, part.page, marking.start, marking.end, marking.score, detector)
            }
        }
    }

    /** What has been found of one data type at one path. */
    private class Collected(private val maxSpans: Int) {
        var bestDetector = ""
        var bestScore = -1.0
        var isWholeValue = false
        var count = 0
        private val countByDetector = HashMap<String, Int>()
        private val spans = ArrayList<FoundSpan>()

        fun addBest(detector: String, score: Double) {
            if (score > bestScore) {
                bestDetector = detector
                bestScore = score
            }
        }

        fun add(place: FoundPlace, page: Int?) {
            addBest(place.detector, place.score)
            val foundByDetector = (countByDetector[place.detector] ?: 0) + 1
            countByDetector[place.detector] = foundByDetector
            count = maxOf(count, foundByDetector)

            // Two detectors that find the same place give one span, the surer of the two.
            val span = FoundSpan(place.start, place.end, place.score, place.detector, page)
            val overlapping = spans.indexOfFirst { it.page == page && it.start < place.end && place.start < it.end }
            if (overlapping >= 0) {
                if (place.score > spans[overlapping].score) {
                    spans[overlapping] = span
                }
                return
            }
            if (spans.size < maxSpans) {
                spans.add(span)
            }
        }

        fun foundSpans(): List<FoundSpan> {
            return spans.sortedWith(compareBy({ it.page ?: 0 }, { it.start }))
        }
    }
}
