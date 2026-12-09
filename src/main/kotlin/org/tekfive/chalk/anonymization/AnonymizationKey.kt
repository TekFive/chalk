package org.tekfive.chalk.anonymization

import com.google.crypto.tink.prf.PrfSet
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger

/**
 * The key behind every replacement that has to come out the same each time: a pseudonym, the number of days a
 * date is moved, and the seed of a synthetic value. The same value under the same key gives the same replacement
 * in every call, every document, and every table, with nothing stored.
 *
 * The key protects the originals as an encryption key would. A Social Security number has under a billion
 * possible values, so anyone holding the key can compute the pseudonym of all of them and reverse one. Use a
 * keyset of its own, apart from encryption keys and from the keys an audit history fingerprints values with.
 *
 * Only the primary key of the keyset is used. Replacements made under an earlier primary key no longer match
 * new ones.
 */
class AnonymizationKey(private val keys: PrfSet) {
    /** Hexadecimal characters derived from [parts], in uppercase. */
    internal fun hex(purpose: String, parts: List<String>, characters: Int): String {
        val bytes = derive(purpose, parts)
        return bytes.toHexString().uppercase().substring(0, characters)
    }

    /** Decimal digits derived from [parts]. The first is never zero, so the result reads as a number. */
    internal fun digits(purpose: String, parts: List<String>, count: Int): String {
        val number = BigInteger(1, derive(purpose, parts)).toString()
        val digits = number.padEnd(count, '7').substring(0, count)
        if (digits.startsWith('0')) {
            return "1${digits.substring(1)}"
        }
        return digits
    }

    /** A number derived from [parts], zero or more. */
    internal fun number(purpose: String, parts: List<String>): Long {
        val bytes = derive(purpose, parts)
        var number = 0L
        for (index in 0..<Long.SIZE_BYTES) {
            number = (number shl Byte.SIZE_BITS) or (bytes[index].toLong() and BYTE_MASK)
        }
        return number and Long.MAX_VALUE
    }

    // Each part is written with its length, so no two different sets of parts give the same bytes.
    private fun derive(purpose: String, parts: List<String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        for (part in listOf(FORMAT, purpose) + parts) {
            val encoded = part.toByteArray(Charsets.UTF_8)
            out.writeInt(encoded.size)
            out.write(encoded)
        }
        return keys.computePrimary(bytes.toByteArray(), DERIVED_BYTES)
    }

    internal companion object {
        /** The most hexadecimal characters or digits one derivation gives. */
        const val MAX_CHARACTERS = 32

        private const val DERIVED_BYTES = 32
        private const val BYTE_MASK = 0xFFL
        private const val FORMAT = "anonymization-v1"
    }
}
