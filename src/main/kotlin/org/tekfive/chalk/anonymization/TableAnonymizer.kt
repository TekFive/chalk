package org.tekfive.chalk.anonymization

import org.tekfive.ack.Ack
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.pipeline.ColumnInspection
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.CoverageGap
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.chalk.classification.pipeline.TableColumn
import org.tekfive.chalk.classification.pipeline.TableContent
import org.tekfive.chalk.classification.recognizer.ContentKind
import java.util.UUID

/**
 * Anonymizes a table column by column. The decision for a column is made once, from the column's name and a look
 * at its cells, and then holds for every row.
 *
 * A column decided from a sample is only ever replaced whole or examined cell by cell. It is never passed through
 * on the strength of the sample, because a value in a cell the sample skipped would then go out unchanged.
 */
internal class TableAnonymizer(
    private val anonymizer: Anonymizer,
    private val classifier: PipelineClassifier,
    private val profile: AnonymizationProfile,
    private val replacer: Replacer,
) {
    fun plan(
        table: TableContent,
        declared: ClassifiedData?,
        types: Map<String, ValueType>,
        trusted: Set<String>,
        scopeColumn: String?,
    ): TablePlan {
        require(scopeColumn == null || table.columns.any { it.name == scopeColumn }) {
            "The table has no column named '$scopeColumn' to take each row's scope from."
        }
        val inspection = classifier.inspectTable(table)
        val cellsByName = table.columns.associate { it.name to it.cells }
        val columns = mutableListOf<ColumnPlan>()
        for (column in inspection.columns) {
            val type = types[column.name] ?: ValueType.TEXT
            columns += if (column.name in trusted) {
                ColumnPlan(column.name, column.path, ColumnAction.PASS_THROUGH, type, emptySet(), null, null, false)
            } else {
                // Every cell is read for this, not a sample. It is one short pattern for each cell.
                val isDayFirst = DateText.isDayFirst(cellsByName[column.name] ?: emptyList())
                plan(column, declared, type, isDayFirst)
            }
        }
        return TablePlan(table.path, columns, scopeColumn)
    }

    private fun plan(
        column: ColumnInspection,
        declared: ClassifiedData?,
        type: ValueType,
        isDayFirst: Boolean?,
    ): ColumnPlan {
        val dataTypeIds = LinkedHashSet<UUID>()
        if (declared != null) {
            dataTypeIds += declared.dataTypeIdsAt(column.path)
        }
        val wholeShare = wholePercent()
        for (finding in column.findings) {
            if (finding.wholeCells * PERCENT >= wholeShare * column.cellsExamined) {
                dataTypeIds += finding.dataTypeId
            }
        }

        val candidates = mutableListOf<Found>()
        for (dataTypeId in dataTypeIds) {
            val method = profile.treatmentOf(dataTypeId, replacer.dataTypeOf(dataTypeId)).wholeValue
            candidates += Found(dataTypeId, COLUMN_SCORE, 0, 0, method)
        }
        val chosen = Found.strictest(candidates)
        // A method that leaves part of a cell readable is applied cell by cell, so a cell that also holds
        // something stricter is caught.
        if (chosen == null || !chosen.method.hidesEverything) {
            return ColumnPlan(
                name = column.name,
                path = column.path,
                action = ColumnAction.EXAMINE_EVERY_CELL,
                type = type,
                dataTypeIds = dataTypeIds,
                method = null,
                dataTypeId = null,
                isSampled = column.isSampled,
                isDayFirst = isDayFirst,
            )
        }

        require(chosen.method.leaves(type)) {
            "Column '${column.name}' must stay $type, which the method chosen for it would not leave. Name a " +
                "method that does, or remove the column."
        }
        return ColumnPlan(
            name = column.name,
            path = column.path,
            action = ColumnAction.REPLACE_EVERY_CELL,
            type = type,
            dataTypeIds = dataTypeIds,
            method = chosen.method,
            dataTypeId = chosen.dataTypeId,
            isSampled = column.isSampled,
            isDayFirst = isDayFirst,
        )
    }

    fun anonymize(plan: TablePlan, table: TableContent, call: Call): AnonymizedTable {
        val scopes = scopesOf(plan, table)
        val plannedByName = plan.columns.associateBy { it.name }
        val kept = mutableListOf<TableColumn>()
        val removed = mutableListOf<String>()
        val examined = mutableListOf<ExaminedColumn>()
        var replacedCells = 0

        for (column in table.columns) {
            val planned = requireNotNull(plannedByName[column.name]) {
                "The plan has no column named '${column.name}'. Make a new plan for this table."
            }
            if (planned.isRemoved) {
                removed += column.name
                continue
            }
            when (planned.action) {
                ColumnAction.PASS_THROUGH -> kept += column
                ColumnAction.REPLACE_EVERY_CELL -> {
                    val replaced = replaceEveryCell(column, planned, call, scopes)
                    replacedCells += replaced.count { it != null && it.isNotBlank() }
                    kept += TableColumn(column.name, replaced)
                }
                ColumnAction.EXAMINE_EVERY_CELL -> {
                    val cells = column.cells.toMutableList()
                    examined += ExaminedColumn(planned, cells)
                    kept += TableColumn(column.name, cells)
                }
            }
        }

        val result = examine(examined, call, scopes)
        replacedCells += result.replacedCells
        return AnonymizedTable(TableContent(table.path, kept), removed, replacedCells, result.gaps)
    }

    /** The scope of each row: its cell in the plan's scope column, or none when the plan names no such column. */
    private fun scopesOf(plan: TablePlan, table: TableContent): List<String?>? {
        val name = plan.scopeColumn
            ?: return null
        val column = table.columns.firstOrNull { it.name == name }
        requireNotNull(column) { "The table has no column named '$name', which the plan takes each row's scope from." }
        return column.cells
    }

    private fun replaceEveryCell(
        column: TableColumn,
        planned: ColumnPlan,
        call: Call,
        scopes: List<String?>?,
    ): List<String?> {
        val method = checkNotNull(planned.method) { "Column '${planned.name}' is replaced and names no method." }
        val replaced = mutableListOf<String?>()
        for ((row, cell) in column.cells.withIndex()) {
            if (cell == null || cell.isBlank()) {
                replaced += cell
            } else {
                val scope = scopes?.getOrNull(row)
                val isDayFirst = planned.isDayFirst
                replaced += replacer.replace(method, planned.dataTypeId, cell, planned.type, call, scope, isDayFirst)
            }
        }
        return replaced
    }

    /** Examines the filled cells of [columns] and writes what each becomes back into the column's list. */
    private fun examine(columns: List<ExaminedColumn>, call: Call, scopes: List<String?>?): ExaminedCells {
        val parts = mutableListOf<ContentPart>()
        val places = mutableListOf<CellPlace>()
        val statedByPath = HashMap<String, Set<UUID>>()
        val typesByPath = HashMap<String, ValueType>()
        val dayFirstByPath = HashMap<String, Boolean>()
        for (column in columns) {
            statedByPath[column.plan.path] = column.plan.dataTypeIds
            typesByPath[column.plan.path] = column.plan.type
            val isDayFirst = column.plan.isDayFirst
            if (isDayFirst != null) {
                dayFirstByPath[column.plan.path] = isDayFirst
            }
            for ((row, cell) in column.cells.withIndex()) {
                if (cell != null && cell.isNotBlank()) {
                    parts += ContentPart(column.plan.path, cell, ContentKind.TABLE_CELL)
                    places += CellPlace(column, row)
                }
            }
        }

        val partScopes = places.map { scopes?.getOrNull(it.row) }
        val anonymized = anonymizer.rewrite(parts, statedByPath, typesByPath, call, partScopes, dayFirstByPath)
        var replacedCells = 0
        for ((index, part) in anonymized.parts.withIndex()) {
            val place = places[index]
            place.column.cells[place.row] = part.text
            if (part.replacements.isNotEmpty()) {
                replacedCells++
            }
        }
        return ExaminedCells(replacedCells, anonymized.gaps)
    }

    /** A column whose cells are examined, with the list its results are written into. */
    private class ExaminedColumn(val plan: ColumnPlan, val cells: MutableList<String?>)

    private class CellPlace(val column: ExaminedColumn, val row: Int)

    private class ExaminedCells(val replacedCells: Int, val gaps: List<CoverageGap>)

    private companion object {
        const val PERCENT = 100

        /** A column's own data types are not ranked by score. The method alone decides between them. */
        const val COLUMN_SCORE = 1.0

        val wholePercent = Ack.int(
            "ANONYMIZATION_COLUMN_WHOLE_PERCENT",
            50,
            min = 1,
            max = 100,
            description = "Percent of a table column's examined cells that a data type must be the whole value " +
                "of for the column to be treated as that data type in every row.",
        )
    }
}
