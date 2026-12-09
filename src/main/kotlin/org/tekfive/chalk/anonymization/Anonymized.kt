package org.tekfive.chalk.anonymization

import org.tekfive.chalk.classification.pipeline.CoverageGap
import org.tekfive.chalk.classification.pipeline.TableContent
import org.tekfive.chalk.classification.recognizer.ContentKind
import java.util.UUID

/**
 * One stretch of a part that was replaced. It holds positions and no text, so it can be logged, stored, or used
 * to mark the same place in the file the text came from.
 */
class Replacement(
    /** The data type whose treatment was applied. Null when the part was replaced because it had a gap. */
    val dataTypeId: UUID?,
    /** Every data type found in the stretch. More than one when findings overlapped. */
    val dataTypeIds: Set<UUID>,
    val method: AnonymizationMethod,
    /** Where the stretch was in the original text of the part, end not included. */
    val start: Int,
    val end: Int,
    /** Where its replacement is in the new text. Both are 0 when the part was removed. */
    val newStart: Int,
    val newEnd: Int,
    /** True when the whole value was replaced, false for a stretch inside it. */
    val isWholeValue: Boolean,
)

/** One part after anonymization. [path], [kind] and [page] are those of the part handed in. */
class AnonymizedPart(
    val path: String,
    val kind: ContentKind,
    val page: Int?,
    /** The text to use in place of the original. Null when the part was removed. */
    val text: String?,
    /** What was replaced, in order of position. Empty when the part is unchanged. */
    val replacements: List<Replacement>,
) {
    val isRemoved: Boolean
        get() = text == null
}

/** The result of anonymizing content: every part handed in, in the same order. */
class Anonymized(
    val parts: List<AnonymizedPart>,
    /**
     * The parts that could not be fully examined and were replaced whole. Empty unless the profile's gap action
     * is [GapAction.REDACT_PART].
     */
    val gaps: List<CoverageGap>,
) {
    /**
     * The text of each part by its path, without the parts that were removed. It suits a record, where each path
     * names one field. Of parts that share a path, such as the header of each page, only the last is kept.
     */
    fun values(): Map<String, String> {
        val values = LinkedHashMap<String, String>()
        for (part in parts) {
            val text = part.text
            if (text != null) {
                values[part.path] = text
            }
        }
        return values
    }
}

/** The result of anonymizing the rows of a table by a plan. */
class AnonymizedTable(
    /**
     * The table with its cells replaced. A cell is in the row it came from. A column the plan removes is absent,
     * and a cell that was removed is null.
     */
    val table: TableContent,
    /** The names of the columns that were left out. */
    val removedColumns: List<String>,
    /** How many cells were changed. */
    val replacedCells: Int,
    /** The cells that could not be fully examined and were replaced whole, each named by its column's path. */
    val gaps: List<CoverageGap>,
)
