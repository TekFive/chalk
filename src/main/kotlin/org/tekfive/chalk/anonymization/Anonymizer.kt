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
 * Content is given as values by path, as parts, or as a table. Each call stands alone, so a long document can be
 * handed over a few parts at a time.
 *
 * Only what the pipeline finds is hidden. A value no stage recognizes passes through unchanged, so the pipeline
 * decides how much the result can be trusted.
 *
 * An instance can be shared between threads.
 *
 * @throws IllegalArgumentException if the profile names a data type that is not among [dataTypes], or a method
 * that needs a key when none is given.
 */
class Anonymizer(
    private val classifier: PipelineClassifier,
    private val profile: AnonymizationProfile,
    /** The data types as they are now defined. A profile's categories and a redaction's placeholder come from them. */
    dataTypes: List<DataType>,
    /**
     * Needed by the methods whose replacement must come out the same each time: a pseudonym, a synthetic value,
     * and a moved date.
     */
    key: AnonymizationKey? = null,
    /** Makes the values of the synthetic method for the data types it chooses to, such as names. */
    synthetics: SyntheticValueSource? = null,
    private val recorder: AnonymizationRecorder? = null,
) {
    private val dataTypesById = dataTypes.associateBy { it.id }
    private val replacer = Replacer(dataTypesById, key, synthetics)
    private val rewriter = PartRewriter(profile, dataTypesById, replacer)
    private val tables = TableAnonymizer(this, classifier, profile, replacer)

    init {
        val known = dataTypes.map { it.id }.toSet()
        require(known.containsAll(profile.byDataType.keys)) {
            "The profile names a data type that is not defined."
        }
        require(key != null || profile.methods.none { it.needsKey }) {
            "The profile names a method that needs an anonymization key, and none was given."
        }
    }

    /** Anonymizes [values], each as a field of a record. The other [anonymize] describes the rest. */
    fun anonymize(
        values: Map<String, String>,
        declared: ClassifiedData? = null,
        types: Map<String, ValueType> = emptyMap(),
        scope: String? = null,
        mapping: AnonymizationMapping? = null,
    ): Anonymized {
        return anonymize(values.map { ContentPart(it.key, it.value) }, declared, types, scope, mapping)
    }

    /**
     * Anonymizes [parts], each as the kind of content it says it is. A blank part is returned as it is.
     *
     * - [declared] states data types the application already knows by path, such as a column a person marked. A
     *   data type stated for a path is treated as the whole value of every part at that path, whatever the
     *   pipeline finds there.
     * - [types] says, by path, what a value must still be afterward. A path it does not name holds text. A value
     *   of another type is hidden whole, and removed when the method chosen would not leave a value of that type.
     * - [scope] names what the content belongs to, such as one person or one document. Dates that are moved
     *   move by the same number of days within a scope. It is used to derive that number and is not kept.
     * - [mapping] receives the original of each replacement that can be turned back.
     *
     * @throws IncompleteExamination if a part could not be fully examined and the profile says to fail.
     */
    fun anonymize(
        parts: List<ContentPart>,
        declared: ClassifiedData? = null,
        types: Map<String, ValueType> = emptyMap(),
        scope: String? = null,
        mapping: AnonymizationMapping? = null,
    ): Anonymized {
        val statedByPath = HashMap<String, MutableSet<UUID>>()
        if (declared != null) {
            for (field in declared.fields) {
                statedByPath.getOrPut(field.path) { LinkedHashSet() } += field.dataTypeId
            }
        }
        val call = Call(mapping)
        val anonymized = rewrite(parts, statedByPath, types, call, parts.map { scope })
        report(parts.size, call, anonymized.gaps.size)
        return anonymized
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
     * [types] says, by column name, what a column's cells must still be afterward. [scopeColumn] names the
     * column that says whose row it is, such as a patient id, so the dates of one person move together.
     *
     * @throws IllegalArgumentException if a column's method would not leave a value of the column's type, or
     * the table has no column named [scopeColumn].
     */
    fun plan(
        table: TableContent,
        declared: ClassifiedData? = null,
        types: Map<String, ValueType> = emptyMap(),
        trusted: Set<String> = emptySet(),
        scopeColumn: String? = null,
    ): TablePlan {
        return tables.plan(table, declared, types, trusted, scopeColumn)
    }

    /**
     * Applies [plan] to the rows of [table], which may be any stretch of the rows of the table the plan was made
     * for. Empty cells stay empty. [mapping] receives the original of each replacement that can be turned back.
     *
     * @throws IllegalArgumentException if [table] has a column the plan does not name, or lacks the plan's
     * scope column.
     * @throws IncompleteExamination if a cell could not be fully examined and the profile says to fail.
     */
    fun anonymize(plan: TablePlan, table: TableContent, mapping: AnonymizationMapping? = null): AnonymizedTable {
        val call = Call(mapping)
        val anonymized = tables.anonymize(plan, table, call)
        report(table.columns.sumOf { it.cells.size }, call, anonymized.gaps.size)
        return anonymized
    }

    private fun report(parts: Int, call: Call, gaps: Int) {
        recorder?.anonymized(AnonymizationSummary(parts, call.replacementsByDataType, gaps, call.mapping != null))
    }

    /**
     * [statedByPath] holds the data types stated for the whole value of every part at a path, and [scopes] the
     * scope of each part, in the order of [parts]. [dayFirstByPath] says how the dates at a path are written as
     * numbers, for the paths where that is known.
     */
    internal fun rewrite(
        parts: List<ContentPart>,
        statedByPath: Map<String, Set<UUID>>,
        types: Map<String, ValueType>,
        call: Call,
        scopes: List<String?>,
        dayFirstByPath: Map<String, Boolean> = emptyMap(),
    ): Anonymized {
        val anonymized = mutableListOf<AnonymizedPart>()
        val gaps = mutableListOf<CoverageGap>()
        val size = batchParts()
        var from = 0
        while (from < parts.size) {
            val to = minOf(from + size, parts.size)
            val batchScopes = scopes.subList(from, to)
            val batch = Batch(parts.subList(from, to), batchScopes, statedByPath, types, call, dayFirstByPath)
            rewrite(batch, anonymized, gaps)
            from = to
        }
        return Anonymized(anonymized, gaps)
    }

    private fun rewrite(batch: Batch, anonymized: MutableList<AnonymizedPart>, gaps: MutableList<CoverageGap>) {
        val present = batch.parts.filter { it.text.isNotBlank() }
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
        for ((index, part) in batch.parts.withIndex()) {
            if (part.text.isBlank()) {
                anonymized += AnonymizedPart(part.path, part.kind, part.page, part.text, emptyList())
                continue
            }
            val findings = examined[next].findings
            next++
            val type = batch.types[part.path] ?: ValueType.TEXT
            if (findings.gaps.isNotEmpty()) {
                anonymized += unexamined(part, type)
                continue
            }
            val stated = batch.statedByPath[part.path] ?: emptySet()
            val isDayFirst = batch.dayFirstByPath[part.path]
            anonymized += rewriter.rewrite(part, findings, stated, type, batch.call, batch.scopes[index], isDayFirst)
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
        val replaced = method.replace(part.text, MethodContext(null, null))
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

    /** The parts examined together, and what the call said about them. */
    private class Batch(
        val parts: List<ContentPart>,
        val scopes: List<String?>,
        val statedByPath: Map<String, Set<UUID>>,
        val types: Map<String, ValueType>,
        val call: Call,
        val dayFirstByPath: Map<String, Boolean>,
    )

    companion object {
        private const val UNEXAMINED_PLACEHOLDER = "[NOT EXAMINED]"

        private val batchParts = Ack.int(
            "ANONYMIZATION_BATCH_PARTS",
            500,
            min = 1,
            description = "Parts of content, or cells of a table, an anonymizer examines together.",
        )

        /** An anonymizer that knows every data type now defined. It reads them once and does not see later changes. */
        fun load(
            classifier: PipelineClassifier,
            profile: AnonymizationProfile,
            key: AnonymizationKey? = null,
            synthetics: SyntheticValueSource? = null,
            recorder: AnonymizationRecorder? = null,
        ): Anonymizer {
            val dataTypes = db { DataType.findAll() }
            return Anonymizer(classifier, profile, dataTypes, key, synthetics, recorder)
        }
    }
}
