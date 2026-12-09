package org.tekfive.chalk.audit.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RowSetTest {
    @Test
    fun `rows that follow each other are written as a range, and the text reads back as the same rows`() {
        val rows = RowSet.of(9, 3, 4, 0, 2, 1, 3)

        assertEquals("0-4,9", rows.toText())
        assertEquals(6, rows.count)
        assertEquals(9, rows.last)
        assertEquals(rows, RowSet.parse("0-4,9"))
        assertEquals(RowSet.range(0, 4), RowSet.all(5))
        assertEquals(listOf(true, false, true, false), listOf(4, 5, 9, 10).map { it in rows })
    }

    @Test
    fun `rows are added and taken away across ranges`() {
        val rows = RowSet.parse("0-9,20-29,40")

        assertEquals("0-9,15-35,40", rows.union(RowSet.range(15, 35)).toText())
        assertEquals("0-10,20-29,40", rows.union(RowSet.of(10)).toText())
        assertEquals("0-4,26-29", rows.minus(RowSet.parse("5-25,40-50")).toText())
        assertEquals("0-9,20-29,40", rows.minus(RowSet.parse("10-19,30-39")).toText())
        assertEquals(true, rows.minus(RowSet.range(0, 40)).isEmpty)
        assertEquals(listOf(true, false), listOf("5-9,40", "9-10").map { rows.containsAll(RowSet.parse(it)) })
        assertEquals(listOf(true, false), listOf("9-10", "10-19").map { rows.intersects(RowSet.parse(it)) })
    }

    @Test
    fun `a row below zero and a range that ends before it starts are refused`() {
        assertThrows(IllegalArgumentException::class.java) { RowSet.of(-1) }
        assertThrows(IllegalArgumentException::class.java) { RowSet.range(4, 3) }
        assertThrows(IllegalArgumentException::class.java) { RowSet.parse("4-3") }
    }
}
