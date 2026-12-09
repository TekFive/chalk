package org.tekfive.chalk.audit.data

import java.util.UUID

/**
 * The subjects some rows are about, found by following the rows back to the data they were made from. A subject
 * is named by its number only. No reference is read to build this.
 */
class CoveredSubjects(
    /** The subjects of rows that were certainly covered, by subject kind. */
    val certain: Map<UUID, Set<Long>>,
    /**
     * The subjects of rows that were possibly covered, by subject kind: a link on the way back did not say which
     * rows came from which. None of them is in [certain].
     */
    val possible: Map<UUID, Set<Long>>,
    /**
     * Rows that were certainly covered and are about no known subject. Their data was brought in with no subject
     * definition, or the row had no reference.
     */
    val rowsWithoutSubject: Int,
    /** True when more records are connected than the walk was allowed to collect. Their subjects are missing. */
    val isLimitReached: Boolean,
) {
    val certainCount: Int
        get() = certain.values.sumOf { it.size }

    val possibleCount: Int
        get() = possible.values.sumOf { it.size }

    /** Whether the subject [number] is among the certain subjects, among the possible ones, or neither. */
    fun matchOf(number: Long): RowMatch {
        if (certain.values.any { number in it }) {
            return RowMatch.CERTAIN
        }
        if (possible.values.any { number in it }) {
            return RowMatch.POSSIBLE
        }
        return RowMatch.NONE
    }
}
