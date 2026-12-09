package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.CoverageGap
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.keep.db.db
import java.util.UUID

/**
 * Thrown when content could not be fully examined and the profile's gap action is [GapAction.FAIL]. Nothing was
 * anonymized. [gaps] names the parts and holds none of their text.
 */
class IncompleteExamination(val gaps: List<CoverageGap>) : RuntimeException(
    "Nothing was anonymized, because ${partsOf(gaps)} of the parts could not be fully examined.",
) {
    private companion object {
        /** A part that two stages failed on has two gaps and is counted once. */
        fun partsOf(gaps: List<CoverageGap>): Int {
            return gaps.map { it.path to it.page }.distinct().size
        }
    }
}

/**
 * Hides sensitive data in content. It examines the content with a pipeline and replaces what the pipeline finds,
 * each data type by the method the [profile] names for it.
 *
 * Content is given as values by path or as parts, the same as to [PipelineClassifier]. Each call stands alone, so
 * a long document can be handed over a few parts at a time.
 *
 * Only what the pipeline finds is hidden. A value no stage recognizes passes through unchanged, so the pipeline
 * decides how much the result can be trusted.
 *
 * An instance can be shared between threads.
 *
 * @throws IllegalArgumentException if the profile names a data type that is not among [dataTypes].
 */
class Anonymizer(
    private val classifier: PipelineClassifier,
    private val profile: AnonymizationProfile,
    /** The data types as they are now defined. A profile's categories and a redaction's placeholder come from them. */
    dataTypes: List<DataType>,
) {
    private val rewriter = PartRewriter(profile, dataTypes.associateBy { it.id })

    init {
        val known = dataTypes.map { it.id }.toSet()
        require(known.containsAll(profile.byDataType.keys)) {
            "The profile names a data type that is not defined."
        }
    }

    /** Anonymizes [values], each as a field of a record. See the other [anonymize] for [declared]. */
    fun anonymize(values: Map<String, String>, declared: ClassifiedData? = null): Anonymized {
        return anonymize(values.map { ContentPart(it.key, it.value) }, declared)
    }

    /**
     * Anonymizes [parts], each as the kind of content it says it is. A blank part is returned as it is.
     *
     * [declared] states data types the application already knows by path, such as a column a person marked. A
     * data type stated for a path is treated as the whole value of every part at that path, whatever the
     * pipeline finds there.
     *
     * @throws IncompleteExamination if a part could not be fully examined and the profile says to fail.
     */
    fun anonymize(parts: List<ContentPart>, declared: ClassifiedData? = null): Anonymized {
        val present = parts.filter { it.text.isNotBlank() }
        val examined = classifier.examine(present)

        val gaps = mutableListOf<CoverageGap>()
        for (one in examined) {
            for (reason in one.findings.gaps) {
                gaps += CoverageGap(one.part.path, one.part.page, reason)
            }
        }
        if (gaps.isNotEmpty() && profile.onGap == GapAction.FAIL) {
            throw IncompleteExamination(gaps)
        }

        val anonymized = mutableListOf<AnonymizedPart>()
        var next = 0
        for (part in parts) {
            if (part.text.isBlank()) {
                anonymized += AnonymizedPart(part.path, part.kind, part.page, part.text, emptyList())
                continue
            }
            val findings = examined[next].findings
            next++
            if (findings.gaps.isNotEmpty()) {
                anonymized += unexamined(part)
                continue
            }
            val stated = declared?.dataTypeIdsAt(part.path) ?: emptySet()
            anonymized += rewriter.rewrite(part, findings, stated)
        }
        return Anonymized(anonymized, gaps)
    }

    /** Sensitive data may have been missed anywhere in the part, so none of it is passed on. */
    private fun unexamined(part: ContentPart): AnonymizedPart {
        val method = AnonymizationMethod.Redact(UNEXAMINED_PLACEHOLDER)
        val replacement = Replacement(
            dataTypeId = null,
            dataTypeIds = emptySet<UUID>(),
            method = method,
            start = 0,
            end = part.text.length,
            newStart = 0,
            newEnd = UNEXAMINED_PLACEHOLDER.length,
            isWholeValue = true,
        )
        return AnonymizedPart(part.path, part.kind, part.page, UNEXAMINED_PLACEHOLDER, listOf(replacement))
    }

    companion object {
        private const val UNEXAMINED_PLACEHOLDER = "[NOT EXAMINED]"

        /** An anonymizer that knows every data type now defined. It reads them once and does not see later changes. */
        fun load(classifier: PipelineClassifier, profile: AnonymizationProfile): Anonymizer {
            val dataTypes = db { DataType.findAll() }
            return Anonymizer(classifier, profile, dataTypes)
        }
    }
}
