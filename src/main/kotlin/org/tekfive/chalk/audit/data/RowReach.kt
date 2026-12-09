package org.tekfive.chalk.audit.data

import java.util.UUID

/** How the rows an operation covered meet the rows a trace reached. */
enum class RowMatch {
    /** The operation covered a row the trace certainly reached. */
    CERTAIN,

    /** The operation covered only rows the trace possibly reached. */
    POSSIBLE,

    /** The operation covered no row the trace reached. */
    NONE,
}

/**
 * The rows of one record that a trace led to. A trace starts from some rows, such as the rows that held a value,
 * and follows the links to the records made from them.
 */
class RowReach(
    /** Rows that are, or were made from, the rows the trace started from. */
    val certain: RowSet,
    /**
     * Rows that may have been made from them, because a link on the way did not say which rows came from which.
     * It holds no row of [certain].
     */
    val possible: RowSet,
) {
    /** How an operation that covered [rows] of the record, or every row when null, meets the reached rows. */
    fun match(rows: RowSet?): RowMatch {
        val meetsCertain = if (rows == null) {
            !certain.isEmpty
        } else {
            rows.intersects(certain)
        }
        if (meetsCertain) {
            return RowMatch.CERTAIN
        }

        val meetsPossible = if (rows == null) {
            !possible.isEmpty
        } else {
            rows.intersects(possible)
        }
        if (meetsPossible) {
            return RowMatch.POSSIBLE
        }
        return RowMatch.NONE
    }
}

/** The records a trace reached, the rows of each it reached, and the links it followed to get there. */
class ReachedRecords(
    /** Every record reached, the starting ones included. A record whose rows a filter all dropped is not here. */
    val rows: Map<UUID, RowReach>,
    /** The links that carried a row. A link whose map shows the rows never went through is left out. */
    val links: List<RecordLink>,
    /** True when more records are connected than the walk was allowed to collect. Those records are left out. */
    val isLimitReached: Boolean,
)
