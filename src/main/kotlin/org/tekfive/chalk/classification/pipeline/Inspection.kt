package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassifiedData
import java.util.UUID

/**
 * One place in a part where a data type was found. [start] and [end] are positions in the part's text as the JVM
 * counts them, end not included. It holds no part of the text.
 */
class FoundSpan(
    val start: Int,
    val end: Int,
    /** How sure the match is, from 0 to 1. */
    val score: Double,
    /** What found it: a recognizer and its pattern, or a model and its label. */
    val detector: String,
    /** The page of the part it was found in, when the part named one. */
    val page: Int? = null,
)

/** Everything a pipeline found of one data type at one path. */
class FieldFinding(
    val path: String,
    val dataTypeId: UUID,
    /**
     * How many separate places in the value hold the data type. When several detectors look for the same data
     * type, this is the most any one of them found, so a place two detectors both found is counted once. Zero
     * when only the field's name said what the value is.
     */
    val count: Int,
    /**
     * The places found, in order of position. At most `CLASSIFICATION_MAX_SPANS_PER_FINDING` are kept, so a value
     * that holds the data type many times has a [count] above the number of spans.
     */
    val spans: List<FoundSpan>,
    /** True when the field's name says the whole value is this data type, whatever it contains. */
    val isWholeValue: Boolean,
)

/** One place a label's marking was found. [start] and [end] count from the start of the part at [path]. */
class MarkingPlace(
    val path: String,
    val page: Int?,
    val start: Int,
    val end: Int,
    val score: Double,
    /** The recognizer and pattern that found it. */
    val detector: String,
)

/** Everything a pipeline found of one label's markings. */
class LabelFinding(
    val labelId: UUID,
    /**
     * True when a marking was found where one counts, such as a page header, so the classification states the
     * label. False when the marking was only seen where it is content, such as a banner line quoted in body
     * text. The label is then not stated, and the finding is for a person to look at.
     */
    val isStated: Boolean,
    /**
     * How sure the finding is, from 0 to 1. A stated label scores higher when the marking is on more than one
     * page, or when two kinds of marking agree, such as a banner and a designation block.
     */
    val score: Double,
    /** How many places state the label. */
    val count: Int,
    /** How many places only mention the marking. */
    val mentions: Int,
    /** How many different pages have a place that states the label. */
    val pages: Int,
    /** The places that state the label, up to `CLASSIFICATION_MAX_SPANS_PER_FINDING` of them. */
    val places: List<MarkingPlace>,
    /** The CUI categories the markings name, as the CUI Registry writes them. Empty for most labels. */
    val categories: Set<String>,
    /** The limited dissemination controls the markings name, such as NOFORN. */
    val controls: Set<String>,
)

/** Why part of the content was not examined. */
enum class GapReason {
    /** A pattern read too much or ran too long and was stopped. */
    PATTERN_STOPPED,

    /** A model stage could not run at all. */
    MODEL_UNAVAILABLE,

    /** A model stage ran and failed on this part. */
    MODEL_FAILED,

    /** The application chose not to hand the content over, for example because it stopped early. */
    LEFT_OUT,
}

/** One part that was not fully examined, and why. It names the part and holds none of its text. */
class CoverageGap(
    val path: String,
    val page: Int?,
    val reason: GapReason,
)

/**
 * How much of the content was examined. Data types may be missing from content that was not, so a classification
 * with any gap is marked incomplete and its data is handled at the strictest level.
 */
class Coverage(
    /** The parts that were handed over and were not blank. */
    val parts: Int,
    /** The characters of those parts. */
    val characters: Long,
    /** How many of those parts at least one stage could not fully examine. */
    val incompleteParts: Int,
    /** The parts the application said it did not hand over. */
    val leftOutParts: Int,
    /**
     * The parts that were not fully examined. At most `CLASSIFICATION_MAX_GAPS_REPORTED` are listed, so
     * [incompleteParts] can be higher than the parts named here.
     */
    val gaps: List<CoverageGap>,
) {
    val isComplete: Boolean
        get() = incompleteParts == 0 && leftOutParts == 0
}

/**
 * The result of examining content: what it is, where in it each data type and marking was found, and how much of
 * it was examined. [findings] has one entry for each data type statement of [classified] that a pipeline made.
 * [labelFindings] has one entry for each label whose marking was seen, stated or not.
 */
class Inspection(
    val classified: ClassifiedData,
    val findings: List<FieldFinding>,
    val labelFindings: List<LabelFinding>,
    val coverage: Coverage,
)
