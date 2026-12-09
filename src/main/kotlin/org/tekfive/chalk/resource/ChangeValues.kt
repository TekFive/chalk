package org.tekfive.chalk.resource

import org.tekfive.jfk.JsonArray
import org.tekfive.jfk.JsonNumber
import org.tekfive.jfk.JsonObject
import org.tekfive.jfk.JsonString
import org.tekfive.jfk.JsonValue
import org.tekfive.keep.data.UuidData
import java.math.BigDecimal

/** Builds the before and after values a change entry carries. */
internal object ChangeValues {
    // Audit hashes use canonical JSON, which holds whole numbers exactly only up to 2^53.
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_992L

    /** The properties of [data], without those named in [secretNames]. */
    fun of(data: UuidData, secretNames: Set<String>): JsonObject {
        val source = data.toJsonObject()
        val values = LinkedHashMap<String, JsonValue>()
        for (name in source.keys) {
            if (name !in secretNames) {
                values[name] = exact(source[name])
            }
        }
        return JsonObject(values)
    }

    /** [values] with [related] added. A related value never replaces one of the row's own. */
    fun with(values: JsonObject, related: Map<String, Any?>): JsonObject {
        if (related.isEmpty()) {
            return values
        }
        val combined = LinkedHashMap<String, Any?>(related)
        for (name in values.keys) {
            combined[name] = values[name]
        }
        return JsonObject(combined)
    }

    /**
     * The payload for a change from [before] to [after], holding only the properties that differ. [redacted] names
     * properties that changed but whose values are not kept. Returns null when nothing changed.
     */
    fun changed(before: JsonObject, after: JsonObject, redacted: List<String>): JsonObject? {
        val beforeChanged = LinkedHashMap<String, JsonValue>()
        val afterChanged = LinkedHashMap<String, JsonValue>()
        for (name in before.keys + after.keys) {
            if (before[name] != after[name]) {
                beforeChanged[name] = before[name]
                afterChanged[name] = after[name]
            }
        }
        if (beforeChanged.isEmpty() && redacted.isEmpty()) {
            return null
        }
        return payload(JsonObject(beforeChanged), JsonObject(afterChanged), redacted)
    }

    fun payload(before: JsonObject?, after: JsonObject?, redacted: List<String>): JsonObject {
        val fields = LinkedHashMap<String, Any?>()
        if (before != null) {
            fields["before"] = before
        }
        if (after != null) {
            fields["after"] = after
        }
        if (redacted.isNotEmpty()) {
            fields["redacted"] = JsonArray(redacted.sorted())
        }
        return JsonObject(fields)
    }

    // A number canonical JSON cannot hold exactly is kept as text, so no digits are lost.
    private fun exact(value: JsonValue): JsonValue {
        return when (value) {
            is JsonObject -> exactObject(value)
            is JsonArray -> JsonArray(value.items.map { exact(it) })
            is JsonNumber -> exactNumber(value)
            else -> value
        }
    }

    private fun exactObject(value: JsonObject): JsonObject {
        val fields = LinkedHashMap<String, JsonValue>()
        for (name in value.keys) {
            fields[name] = exact(value[name])
        }
        return JsonObject(fields)
    }

    private fun exactNumber(value: JsonNumber): JsonValue {
        val number = value.value
        val isWhole = number is Long || number is Int || number is Short || number is Byte
        if (isWhole && number.toLong() in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER) {
            return value
        }
        if (number is BigDecimal) {
            return JsonString(number.toPlainString())
        }
        return JsonString(number.toString())
    }
}
