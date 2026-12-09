package org.tekfive.chalk.classification.recognizer

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Presidio `CryptoRecognizer.validate_result`: a `1` or `3` address must carry a valid
 * Base58Check double-SHA-256 checksum, a `bc1` address a valid Bech32 or Bech32m checksum.
 * Anything else, including an upper-case `BC1` prefix, is INVALID as in the source.
 */
internal object Base58Check {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private const val CHECKSUM_LENGTH = 4
    private val BASE = BigInteger.valueOf(ALPHABET.length.toLong())

    fun validate(matched: String): ValidationOutcome {
        if (matched.startsWith("1") || matched.startsWith("3")) {
            return if (hasValidChecksum(matched)) {
                ValidationOutcome.VALID
            } else {
                ValidationOutcome.INVALID
            }
        }

        if (matched.startsWith("bc1")) {
            return if (Bech32.isValid(matched)) {
                ValidationOutcome.VALID
            } else {
                ValidationOutcome.INVALID
            }
        }

        return ValidationOutcome.INVALID
    }

    private fun hasValidChecksum(address: String): Boolean {
        val payload = decode(address)
            ?: return false
        if (payload.size < CHECKSUM_LENGTH) {
            return false
        }

        val bodyLength = payload.size - CHECKSUM_LENGTH
        val sha256 = MessageDigest.getInstance("SHA-256")
        val hash = sha256.digest(sha256.digest(payload.copyOfRange(0, bodyLength)))

        return hash.copyOfRange(0, CHECKSUM_LENGTH).contentEquals(payload.copyOfRange(bodyLength, payload.size))
    }

    /** Big-endian bytes; each leading `1` is one leading zero byte. Null on a foreign character. */
    private fun decode(address: String): ByteArray? {
        val significant = address.trimStart(ALPHABET[0])
        var number = BigInteger.ZERO
        for (ch in significant) {
            val value = ALPHABET.indexOf(ch)
            if (value < 0) {
                return null
            }

            number = number.multiply(BASE).add(BigInteger.valueOf(value.toLong()))
        }

        val leadingZeros = ByteArray(address.length - significant.length)
        if (number.signum() == 0) {
            return leadingZeros
        }

        // toByteArray is two's complement: drop the sign byte a high magnitude bit forces in.
        val magnitude = number.toByteArray()
        val start = if (magnitude[0] == 0.toByte()) {
            1
        } else {
            0
        }
        return leadingZeros + magnitude.copyOfRange(start, magnitude.size)
    }

    /** Bech32 (BIP 173) and Bech32m (BIP 350) checksum verification; the prefix is not checked, as in the source. */
    private object Bech32 {
        private const val SYMBOL_BITS = 5
        private const val SYMBOL_MASK = 31
        private const val CHECKSUM_SHIFT = 25
        private const val CHECKSUM_MASK = 0x1FFFFFF
        private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
        private const val BECH32_CONST = 1
        private const val BECH32M_CONST = 0x2BC830A3
        private const val MAX_LENGTH = 90
        private const val CHECKSUM_LENGTH = 6
        private const val MIN_PRINTABLE = 33
        private const val MAX_PRINTABLE = 126
        private val GENERATOR = intArrayOf(0x3B6A57B2, 0x26508E6D, 0x1EA119FA, 0x3D4233DD, 0x2A1462B3)

        fun isValid(address: String): Boolean {
            for (ch in address) {
                if (ch.code < MIN_PRINTABLE || ch.code > MAX_PRINTABLE) {
                    return false
                }
            }

            if (address.lowercase() != address && address.uppercase() != address) {
                return false
            }

            val bech = address.lowercase()
            val separator = bech.lastIndexOf('1')
            if (separator < 1 || separator + CHECKSUM_LENGTH + 1 > bech.length || bech.length > MAX_LENGTH) {
                return false
            }

            val data = IntArray(bech.length - separator - 1)
            for (i in data.indices) {
                val value = CHARSET.indexOf(bech[separator + 1 + i])
                if (value < 0) {
                    return false
                }

                data[i] = value
            }

            val checksum = polymod(expandPrefix(bech.substring(0, separator)) + data)
            return checksum == BECH32_CONST || checksum == BECH32M_CONST
        }

        private fun expandPrefix(prefix: String): IntArray {
            val expanded = IntArray(prefix.length * 2 + 1)
            for (i in prefix.indices) {
                expanded[i] = prefix[i].code ushr SYMBOL_BITS
                expanded[prefix.length + 1 + i] = prefix[i].code and SYMBOL_MASK
            }

            return expanded
        }

        private fun polymod(values: IntArray): Int {
            var checksum = 1
            for (value in values) {
                val top = checksum ushr CHECKSUM_SHIFT
                checksum = ((checksum and CHECKSUM_MASK) shl SYMBOL_BITS) xor value
                for (i in GENERATOR.indices) {
                    if ((top ushr i) and 1 == 1) {
                        checksum = checksum xor GENERATOR[i]
                    }
                }
            }

            return checksum
        }
    }
}
