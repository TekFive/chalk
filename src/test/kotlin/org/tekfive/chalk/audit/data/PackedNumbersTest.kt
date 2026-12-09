package org.tekfive.chalk.audit.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PackedNumbersTest {
    @Test
    fun `numbers come back in order, with the rows that had none`() {
        val numbers = listOf(1L, null, 127L, 128L, 300L, null, 2_000_000L, Long.MAX_VALUE)

        val packed = PackedNumbers.pack(numbers)

        assertEquals(numbers, PackedNumbers.unpack(packed))
        assertEquals(emptyList<Long?>(), PackedNumbers.unpack(PackedNumbers.pack(emptyList())))
    }

    @Test
    fun `a small number takes one byte and a row with no subject takes one`() {
        assertEquals(3, PackedNumbers.pack(listOf(5L, null, 127L)).size)
        assertEquals(2, PackedNumbers.pack(listOf(128L)).size)
        assertEquals(3, PackedNumbers.pack(listOf(2_000_000L)).size)
        assertEquals(4, PackedNumbers.pack(listOf(3_000_000L)).size)
    }
}
