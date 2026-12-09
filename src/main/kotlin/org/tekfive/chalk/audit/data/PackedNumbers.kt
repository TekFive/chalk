package org.tekfive.chalk.audit.data

import java.io.ByteArrayOutputStream

/**
 * Stores the subject number of every row of a record in a few bytes each. A row with no subject is stored as
 * zero, which no subject has as its number.
 */
internal object PackedNumbers {
    private const val LOW_BITS = 0x7F
    private const val MORE = 0x80
    private const val BITS = 7

    fun pack(numbers: List<Long?>): ByteArray {
        val bytes = ByteArrayOutputStream()
        for (number in numbers) {
            var rest = number ?: 0L
            while (rest >= MORE) {
                bytes.write((rest and LOW_BITS.toLong()).toInt() or MORE)
                rest = rest ushr BITS
            }
            bytes.write(rest.toInt())
        }
        return bytes.toByteArray()
    }

    fun unpack(packed: ByteArray): List<Long?> {
        val numbers = mutableListOf<Long?>()
        var value = 0L
        var shift = 0
        for (byte in packed) {
            val bits = byte.toInt() and LOW_BITS
            value = value or (bits.toLong() shl shift)
            if (byte.toInt() and MORE != 0) {
                shift += BITS
                continue
            }
            if (value == 0L) {
                numbers.add(null)
            } else {
                numbers.add(value)
            }
            value = 0L
            shift = 0
        }
        return numbers
    }
}
