package org.tekfive.chalk.audit.data

/**
 * Some rows of a record, counted from zero. An operation on a record of several rows passes one to say which rows
 * it covered, such as the rows a page showed or the one row that was corrected.
 *
 * It is kept as ranges, so a page of rows that follow each other costs the same as one row.
 */
class RowSet private constructor(internal val ranges: List<IntRange>) {
    /** How many rows it names. */
    val count: Int
        get() = ranges.sumOf { it.last - it.first + 1 }

    val isEmpty: Boolean
        get() = ranges.isEmpty()

    /** The highest row it names. Only for a set that names a row. */
    val last: Int
        get() = ranges.last().last

    operator fun contains(row: Int): Boolean {
        val at = ranges.binarySearch { range ->
            when {
                range.last < row -> -1
                range.first > row -> 1
                else -> 0
            }
        }
        return at >= 0
    }

    fun containsAll(other: RowSet): Boolean {
        return other.minus(this).isEmpty
    }

    /** True when this set and [other] name a row in common. */
    fun intersects(other: RowSet): Boolean {
        return minus(other).count < count
    }

    fun union(other: RowSet): RowSet {
        return RowSet(merged(ranges + other.ranges))
    }

    /** The rows of this set that [other] does not name. */
    fun minus(other: RowSet): RowSet {
        val kept = mutableListOf<IntRange>()
        var passed = 0
        for (range in ranges) {
            var start = range.first
            while (passed < other.ranges.size && other.ranges[passed].last < start) {
                passed++
            }

            var at = passed
            while (at < other.ranges.size && other.ranges[at].first <= range.last) {
                val taken = other.ranges[at]
                if (taken.first > start) {
                    kept.add(start..<taken.first)
                }
                start = maxOf(start, taken.last + 1)
                at++
            }
            if (start <= range.last) {
                kept.add(start..range.last)
            }
        }
        return RowSet(kept)
    }

    /** The rows as text, such as `0-4,9`. An entry holds a row set in this form. */
    fun toText(): String {
        val parts = mutableListOf<String>()
        for (range in ranges) {
            if (range.first == range.last) {
                parts.add(range.first.toString())
            } else {
                parts.add("${range.first}-${range.last}")
            }
        }
        return parts.joinToString(",")
    }

    override fun equals(other: Any?): Boolean {
        return other is RowSet && other.ranges == ranges
    }

    override fun hashCode(): Int {
        return ranges.hashCode()
    }

    override fun toString(): String {
        return toText()
    }

    companion object {
        /** @throws IllegalArgumentException when a row is below zero. */
        fun of(rows: Collection<Int>): RowSet {
            require(rows.all { it >= 0 }) { "Rows are counted from zero." }
            return RowSet(merged(rows.map { it..it }))
        }

        fun of(vararg rows: Int): RowSet {
            return of(rows.toList())
        }

        /** The rows from [first] through [last]. */
        fun range(first: Int, last: Int): RowSet {
            require(first in 0..last) { "A range of rows starts at zero or later and does not end before it starts." }
            return RowSet(listOf(first..last))
        }

        /** Every row of a record of [rowCount] rows. */
        fun all(rowCount: Int): RowSet {
            return range(0, rowCount - 1)
        }

        /** Reads the form [toText] writes. */
        fun parse(text: String): RowSet {
            if (text.isEmpty()) {
                return RowSet(emptyList())
            }
            val ranges = mutableListOf<IntRange>()
            for (part in text.split(",")) {
                val first = part.substringBefore("-").toInt()
                val last = part.substringAfter("-").toInt()
                require(first in 0..last) { "A stored row set is not readable." }
                ranges.add(first..last)
            }
            return RowSet(merged(ranges))
        }

        // In order, with ranges that overlap or touch joined into one.
        private fun merged(ranges: List<IntRange>): List<IntRange> {
            val joined = mutableListOf<IntRange>()
            for (range in ranges.sortedBy { it.first }) {
                val previous = joined.lastOrNull()
                if (previous != null && range.first <= previous.last + 1) {
                    joined[joined.lastIndex] = previous.first..maxOf(previous.last, range.last)
                } else {
                    joined.add(range)
                }
            }
            return joined
        }
    }
}
