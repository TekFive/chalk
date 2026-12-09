package org.tekfive.chalk.anonymization

import java.util.UUID

/** What an anonymizer does with the cells of one column. */
enum class ColumnAction {
    /**
     * Every cell is replaced by the column's method without being examined. Chosen when the method leaves nothing
     * of a cell readable, so it does not matter what else a cell holds.
     */
    REPLACE_EVERY_CELL,

    /** Every cell is examined, and what is found in it is replaced. */
    EXAMINE_EVERY_CELL,

    /** Cells are returned as they are, because the application said the column holds nothing sensitive. */
    PASS_THROUGH,
}

/** The decision for one column. It holds no cell. */
class ColumnPlan(
    val name: String,
    /** The path the column's data types are stated under: the table's path, a period, and the column's name. */
    val path: String,
    val action: ColumnAction,
    val type: ValueType,
    /**
     * The data types the column as a whole is taken to be: those the application declared, and those that are
     * the whole value of enough of the examined cells. Each cell is treated as a whole value of them.
     */
    val dataTypeIds: Set<UUID>,
    /** The method every cell is replaced by. Null unless the action is [ColumnAction.REPLACE_EVERY_CELL]. */
    val method: AnonymizationMethod?,
    /** The data type whose treatment named [method]. */
    val dataTypeId: UUID?,
    /** True when the decision was made from some of the column's cells and not all of them. */
    val isSampled: Boolean,
    /**
     * Which way the column's dates are written as numbers: true when a cell such as `13/01/2027` can only be day
     * first and none can only be month first, false for the reverse. Null when no cell says or two disagree,
     * and then each date is read by itself. A method that states the order is followed in place of this.
     */
    val isDayFirst: Boolean? = null,
) {
    /** True when the column is left out of the result. */
    val isRemoved: Boolean
        get() = method is AnonymizationMethod.Remove
}

/**
 * One decision per column of a table, made once and then applied to every row. An application can show it to a
 * person before any row is changed. It holds column names and data type ids, and no cell.
 */
class TablePlan(
    /** The path of the table the plan was made for. */
    val path: String,
    val columns: List<ColumnPlan>,
    /**
     * The column that says whose row it is, such as a patient id. Dates that are moved move by the same number
     * of days in every row with the same value here. Null when the whole table is one scope.
     */
    val scopeColumn: String? = null,
)
