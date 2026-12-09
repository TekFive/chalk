package org.tekfive.chalk.anonymization

import org.tekfive.ack.Ack
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.CoverageGap
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.chalk.classification.pipeline.TableContent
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
    private val dataTypesById = dataTypes.associateBy { it.id }
    private val rewriter = PartRewriter(profile, dataTypesById)
    private val tables = TableAnonymizer(this, classifier, profile, dataTypesById)

    init {
        val known = dataTypes.map { it.id }.toSet()
        require(known.containsAll(profile.byDataType.keys)) {
            "The profile names a data type that is not defined."
        }
    }

    /** Anonymizes [values], each as a field of a record. See the other [anonymize] for [declared] and [types]. */
    fun anonymize(
        values: Map<String, String>,
        declared: ClassifiedData? = null,
        types: Map<String, ValueType> = emptyMap(),
    ): Anonymized {
        return anonymize(values.map { ContentPart(it.key, it.value) }, declared, types)
    }

    /**
     * Anonymizes [parts], each as the kind of content it says it is. A blank part is returned as it is.
     *
     * [declared] states data types the application already knows by path, such as a column a person marked. A
     * data type stated for a path is treated as the whole value of every part at that path, whatever the
     * pipeline finds there.
     *
     * [types] says, by path, what a value must still be afterward. A path it does not name holds text. A value
     * of another type is hidden whole, and removed when the method chosen would not leave a value of that type.
     *
     * @throws IncompleteExamination if a part could not be fully examined and the profile says to fail.
     */
    fun anonymize(
        parts: List<ContentPart>,
        declared: ClassifiedData? = null,
        types: Map<String, ValueType> = emptyMap(),
    ): Anonymized {
        val statedByPath = HashMap<String, MutableSet<UUID>>()
        if (declared != null) {
            for (field in declared.fields) {
                statedByPath.getOrPut(field.path) { LinkedHashSet() } += field.dataTypeId
            }
        }
        return rewrite(parts, statedByPath, types)
    }

    /**
     * Decides, for each column of [table], what happens to its cells. The decision comes from the column's name
     * and a look at its cells, and [table] may hold only the first rows of a longer table.
     *
     * - A column that is one data type throughout, because [declared] says so or most of its cells are, is
     *   replaced in every row.
     * - Any other column is examined cell by cell, so a value in one row of a notes column is still found.
     * - A column named in [trusted] is passed through unexamined. Name only columns known to hold nothing
     *   sensitive.
     *
     * [types] says, by column name, what a column's cells must still be afterward.
     *
     * @throws IllegalArgumentException if a column's method would not leave a value of the column's type.
     */
    fun plan(
        table: TableContent,
        declared: ClassifiedData? = null,
        types: Map<String, ValueType> = emptyMap(),
        trusted: Set<String> = emptySet(),
    ): TablePlan {
        return tables.plan(table, declared, types, trusted)
    }

    /**
     * Applies [plan] to the rows of [table], which may be any stretch of the rows of the table the plan was made
     * for. Empty cells stay empty.
     *
     * @throws IllegalArgumentException if [table] has a column the plan does not name.
     * @throws IncompleteExamination if a cell could not be fully examined and the profile says to fail.
     */
    fun anonymize(plan: TablePlan, table: TableContent): AnonymizedTable {
        return tables.anonymize(plan, table)
    }

    /** [statedByPath] holds the data types stated for the whole value of every part at a path. */
    internal fun rewrite(
        parts: List<ContentPart>,
        statedByPath: Map<String, Set<UUID>>,
        types: Map<String, ValueType>,
    ): Anonymized {
        val anonymized = mutableListOf<AnonymizedPart>()
        val gaps = mutableListOf<CoverageGap>()
        for (batch in parts.chunked(batchParts())) {
            rewrite(batch, statedByPath, types, anonymized, gaps)
        }
        return Anonymized(anonymized, gaps)
    }

    private fun rewrite(
        parts: List<ContentPart>,
        statedByPath: Map<String, Set<UUID>>,
        types: Map<String, ValueType>,
        anonymized: MutableList<AnonymizedPart>,
        gaps: MutableList<CoverageGap>,
    ) {
        val present = parts.filter { it.text.isNotBlank() }
        val examined = classifier.examine(present)

        val found = mutableListOf<CoverageGap>()
        for (one in examined) {
            for (reason in one.findings.gaps) {
                found += CoverageGap(one.part.path, one.part.page, reason)
            }
        }
        if (found.isNotEmpty() && profile.onGap == GapAction.FAIL) {
            throw IncompleteExamination(found)
        }
        gaps += found

        var next = 0
        for (part in parts) {
            if (part.text.isBlank()) {
                anonymized += AnonymizedPart(part.path, part.kind, part.page, part.text, emptyList())
                continue
            }
            val findings = examined[next].findings
            next++
            val type = types[part.path] ?: ValueType.TEXT
            if (findings.gaps.isNotEmpty()) {
                anonymized += unexamined(part, type)
                continue
            }
            val stated = statedByPath[part.path] ?: emptySet()
            anonymized += rewriter.rewrite(part, findings, stated, type)
        }
    }

    /**
     * Sensitive data may have been missed anywhere in the part, so none of it is passed on. A value that is not
     * text cannot hold the placeholder and is removed.
     */
    private fun unexamined(part: ContentPart, type: ValueType): AnonymizedPart {
        val method = if (type == ValueType.TEXT) {
            AnonymizationMethod.Redact(UNEXAMINED_PLACEHOLDER)
        } else {
            AnonymizationMethod.Remove
        }
        val replaced = method.replace(part.text, MethodContext(null))
        val replacement = Replacement(
            dataTypeId = null,
            dataTypeIds = emptySet<UUID>(),
            method = method,
            start = 0,
            end = part.text.length,
            newStart = 0,
            newEnd = replaced?.length ?: 0,
            isWholeValue = true,
        )
        return AnonymizedPart(part.path, part.kind, part.page, replaced, listOf(replacement))
    }

    companion object {
        private const val UNEXAMINED_PLACEHOLDER = "[NOT EXAMINED]"

        private val batchParts = Ack.int(
            "ANONYMIZATION_BATCH_PARTS",
            500,
            min = 1,
            description = "Parts of content, or cells of a table, an anonymizer examines together.",
        )

        /** An anonymizer that knows every data type now defined. It reads them once and does not see later changes. */
        fun load(classifier: PipelineClassifier, profile: AnonymizationProfile): Anonymizer {
            val dataTypes = db { DataType.findAll() }
            return Anonymizer(classifier, profile, dataTypes)
        }
    }
}
