package org.tekfive.chalk.audit

import org.tekfive.jfk.JsonArray
import org.tekfive.jfk.JsonBool
import org.tekfive.jfk.JsonNull
import org.tekfive.jfk.JsonNumber
import org.tekfive.jfk.JsonObject
import org.tekfive.jfk.JsonString
import org.tekfive.jfk.JsonValue

/**
 * Writes JSON so that equal values always produce the same bytes, following the JSON Canonicalization Scheme
 * (JCS, RFC 8785). Audit hashes are computed over this form, so any change to its output makes every stored hash
 * fail to verify.
 */
object CanonicalJson {
    // JCS stores numbers as IEEE 754 doubles, which hold whole numbers exactly only up to 2^53.
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_992L
    private const val FIRST_PRINTABLE = 0x20
    private const val HEX_DIGITS = "0123456789abcdef"

    /**
     * @throws IllegalArgumentException for a number that is not a whole number within 2^53. Write such a value as
     * a string instead.
     */
    fun encode(value: JsonValue): ByteArray {
        val out = StringBuilder()
        write(value, out)
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun write(value: JsonValue, out: StringBuilder) {
        when (value) {
            is JsonObject -> writeObject(value, out)
            is JsonArray -> writeArray(value, out)
            is JsonString -> writeString(value.value, out)
            is JsonNumber -> writeNumber(value.value, out)
            is JsonBool -> out.append(value.value)
            is JsonNull -> out.append("null")
        }
    }

    private fun writeObject(value: JsonObject, out: StringBuilder) {
        // Kotlin compares strings by UTF-16 code unit, which is the key order JCS requires.
        val keys = value.keys.sorted()
        out.append('{')
        for ((index, key) in keys.withIndex()) {
            if (index > 0) {
                out.append(',')
            }
            writeString(key, out)
            out.append(':')
            write(value[key], out)
        }
        out.append('}')
    }

    private fun writeArray(value: JsonArray, out: StringBuilder) {
        out.append('[')
        for ((index, item) in value.items.withIndex()) {
            if (index > 0) {
                out.append(',')
            }
            write(item, out)
        }
        out.append(']')
    }

    private fun writeNumber(value: Number, out: StringBuilder) {
        val isWhole = value is Long || value is Int || value is Short || value is Byte
        require(isWhole) { "Canonical JSON accepts whole numbers only." }

        val whole = value.toLong()
        require(whole in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) { "Canonical JSON accepts numbers within 2^53 only." }
        out.append(whole)
    }

    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (char in value) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> writeChar(char, out)
            }
        }
        out.append('"')
    }

    private fun writeChar(char: Char, out: StringBuilder) {
        if (char.code >= FIRST_PRINTABLE) {
            out.append(char)
            return
        }
        out.append("\\u00")
        out.append(HEX_DIGITS[char.code shr 4])
        out.append(HEX_DIGITS[char.code and 0xF])
    }
}
