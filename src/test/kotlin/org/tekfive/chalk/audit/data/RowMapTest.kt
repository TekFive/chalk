package org.tekfive.chalk.audit.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RowMapTest {
    private fun stored(map: RowMap, inputRows: Int): RowMap {
        return RowMap.read(map.kind, map.pack(), inputRows)
    }

    @Test
    fun `a filter leads from each kept row to its place in the output, and from a dropped row to nothing`() {
        val filter = stored(RowMap.Filter(listOf(true, false, true, true, false, false, false, false, true)), 9)

        assertEquals(listOf(0, 2, 3, 8), (0..3).map { filter.inputRowOf(it) })
        assertEquals(listOf(listOf(0), emptyList(), listOf(1), listOf(2)), (0..3).map { filter.outputRowsOf(it) })
        assertEquals(listOf(3), filter.outputRowsOf(8))
    }

    @Test
    fun `row parents lead from a row to every row made from it, and an output row can have no parent`() {
        val parents = stored(RowMap.Parents(listOf(0, 0, null, 2, 300)), 301)

        assertEquals(listOf(0, 0, null, 2, 300), (0..4).map { parents.inputRowOf(it) })
        assertEquals(listOf(0, 1), parents.outputRowsOf(0))
        assertEquals(emptyList<Int>(), parents.outputRowsOf(1))
        assertEquals(listOf(4), parents.outputRowsOf(300))
    }

    @Test
    fun `rows that line up are certain, and combined rows say nothing about a single row`() {
        val same = stored(RowMap.SameRows, 4)
        val combined = stored(RowMap.Combined, 4)

        assertEquals(3, same.inputRowOf(3))
        assertEquals(listOf(2), same.outputRowsOf(2))
        assertEquals(true, same.isCertain)
        assertFalse(combined.isCertain)
        assertThrows(IllegalStateException::class.java) { combined.inputRowOf(0) }
        assertThrows(IllegalStateException::class.java) { combined.outputRowsOf(0) }
    }

    @Test
    fun `a map that does not fit the rows of its two records is refused`() {
        RowMap.Filter(listOf(true, false, true)).check(inputRows = 3, outputRows = 2)
        RowMap.Parents(listOf(1, null)).check(inputRows = 2, outputRows = 2)

        val unfit = listOf(
            { RowMap.SameRows.check(inputRows = 3, outputRows = 2) },
            { RowMap.Filter(listOf(true, false)).check(inputRows = 3, outputRows = 1) },
            { RowMap.Filter(listOf(true, false, true)).check(inputRows = 3, outputRows = 3) },
            { RowMap.Parents(listOf(0)).check(inputRows = 2, outputRows = 2) },
            { RowMap.Parents(listOf(0, 2)).check(inputRows = 2, outputRows = 2) },
            { RowMap.Parents(listOf(0, -1)).check(inputRows = 2, outputRows = 2) },
        )
        for (check in unfit) {
            assertThrows(IllegalArgumentException::class.java) { check() }
        }
    }
}
