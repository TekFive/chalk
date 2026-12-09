package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassifiedData
import java.util.UUID

/** One column of a table: its name and the text of its cells from the first row to the last. */
class TableColumn(
    val name: String,
    /** A null or blank cell is empty and is passed over. */
    val cells: List<String?>,
)

/** A table to examine column by column. [path] names the table, and a column's path is `path.column`. */
class TableContent(
    val path: String,
    val columns: List<TableColumn>,
)

/** One data type found in a column, and in how many of the examined cells. */
class ColumnFinding(
    val dataTypeId: UUID,
    val cells: Int,
    /**
     * In how many of those cells the data type is the whole value and not a stretch inside it. A column where
     * this is most cells is a column of the data type. One where it is few holds text that mentions it.
     */
    val wholeCells: Int = 0,
)

/** What was found in one column, and how much of the column was looked at. */
class ColumnInspection(
    val name: String,
    /** The path the classification states the column's data types under. */
    val path: String,
    /** The cells of the column that are not empty. */
    val cells: Int,
    /** How many of those were examined. Fewer than [cells] when the column was sampled. */
    val cellsExamined: Int,
    val findings: List<ColumnFinding>,
) {
    /**
     * True when only some cells were examined. A data type that appears in few cells of a sampled column can be
     * missed, and a count in [findings] is of the sample and not of the column.
     */
    val isSampled: Boolean
        get() = cellsExamined < cells
}

/**
 * The result of examining a table: the data types of each column, and how much of each column was examined.
 * [classified] states a column's data types under the column's path.
 */
class TableInspection(
    val classified: ClassifiedData,
    val columns: List<ColumnInspection>,
    val coverage: Coverage,
)
