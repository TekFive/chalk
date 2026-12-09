package org.tekfive.chalk.anonymization

import com.google.crypto.tink.Aead
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.jfk.FromJsonObject
import org.tekfive.jfk.Json
import org.tekfive.jfk.ToJsonObject
import java.util.UUID

/** One replacement and the original it stands for. */
internal class MappedValue(
    val replacement: String,
    val original: String,
    /** The original as its data type's normalization rule writes it, which tells two originals apart. */
    val standardForm: String,
    val dataTypeId: UUID?,
    /** True when the replacement was made for two different originals, so it cannot be turned back. */
    var isShared: Boolean = false,
) : ToJsonObject {
    companion object : FromJsonObject<MappedValue>
}

/** A mapping as it is written before it is encrypted. */
internal class StoredMapping(val values: List<MappedValue>) : ToJsonObject {
    companion object : FromJsonObject<StoredMapping>
}

/**
 * The originals behind the replacements an anonymizer made, kept in memory so they can be put back. An
 * application hands one to each call whose result it will want to restore, and decides how long to keep it:
 * for one request, for a conversation, or stored for later with [seal].
 *
 * ```kotlin
 * val mapping = AnonymizationMapping()
 * val sent = anonymizer.anonymize(message, mapping = mapping)
 * val reply = model.ask(sent.values())
 * val restored = mapping.restore(reply)
 * ```
 *
 * - Only a replacement that stands for one original is kept: a pseudonym or a synthetic value. A placeholder or a
 *   mask stands for many originals and cannot be turned back.
 * - A restore finds each replacement wherever it appears, whatever its letter case, so it works on text that is
 *   not the text that was anonymized, such as a model's answer. A replacement that was reworded is not found.
 * - The mapping is as sensitive as the content was. It is never logged, and [toString] shows a count only.
 *
 * An instance can be shared between threads.
 */
class AnonymizationMapping(private val recorder: AnonymizationRecorder? = null) {
    private val values = LinkedHashMap<String, MappedValue>()
    private var pattern: Regex? = null

    /** How many replacements can be turned back. */
    val size: Int
        @Synchronized get() = values.values.count { !it.isShared }

    /**
     * How many replacements were made for more than one original and so are left as they are by a restore. It
     * is above zero only when two values happen to share a pseudonym.
     */
    val shared: Int
        @Synchronized get() = values.values.count { it.isShared }

    @Synchronized
    internal fun add(replacement: String, original: String, standardForm: String, dataTypeId: UUID?) {
        val key = replacement.lowercase()
        val known = values[key]
        if (known == null) {
            values[key] = MappedValue(replacement, original, standardForm, dataTypeId)
            pattern = null
        } else if (known.standardForm != standardForm || known.dataTypeId != dataTypeId) {
            known.isShared = true
            pattern = null
        }
    }

    /** True when [replacement] is already kept for an original other than the one with [standardForm]. */
    @Synchronized
    internal fun standsForAnother(replacement: String, standardForm: String, dataTypeId: UUID?): Boolean {
        val known = values[replacement.lowercase()]
            ?: return false
        return known.standardForm != standardForm || known.dataTypeId != dataTypeId
    }

    /** Puts the original back wherever one of the replacements appears in [text]. */
    fun restore(text: String): String {
        val restored = LinkedHashMap<UUID, Int>()
        val result = restore(text, restored)
        report(restored)
        return result
    }

    /** Restores each value of a record. The paths are unchanged. */
    fun restore(values: Map<String, String>): Map<String, String> {
        val restored = LinkedHashMap<UUID, Int>()
        val result = LinkedHashMap<String, String>()
        for ((path, text) in values) {
            result[path] = restore(text, restored)
        }
        report(restored)
        return result
    }

    /** Restores the text of each part. Everything else about a part is unchanged. */
    fun restore(parts: List<ContentPart>): List<ContentPart> {
        val restored = LinkedHashMap<UUID, Int>()
        val result = mutableListOf<ContentPart>()
        for (part in parts) {
            result += ContentPart(part.path, restore(part.text, restored), part.kind, part.page)
        }
        report(restored)
        return result
    }

    @Synchronized
    private fun restore(text: String, restored: MutableMap<UUID, Int>): String {
        val replacements = replacementPattern()
            ?: return text
        val result = StringBuilder(text.length)
        var cursor = 0
        for (match in replacements.findAll(text)) {
            val value = values[match.value.lowercase()]
                ?: continue
            result.append(text, cursor, match.range.first)
            result.append(value.original)
            cursor = match.range.last + 1
            val dataTypeId = value.dataTypeId
            if (dataTypeId != null) {
                restored[dataTypeId] = (restored[dataTypeId] ?: 0) + 1
            }
        }
        result.append(text, cursor, text.length)
        return result.toString()
    }

    /**
     * Matches any replacement that can be turned back, the longest first, where it is not part of a longer word
     * or number. Null when there is none.
     */
    private fun replacementPattern(): Regex? {
        val known = pattern
        if (known != null) {
            return known
        }
        val restorable = values.values.filter { !it.isShared }.map { it.replacement }
        if (restorable.isEmpty()) {
            return null
        }
        val alternatives = restorable.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val built = Regex("(?<![\\p{L}\\p{N}])(?:$alternatives)(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        pattern = built
        return built
    }

    private fun report(restored: Map<UUID, Int>) {
        if (recorder != null && restored.isNotEmpty()) {
            recorder.restored(RestoreSummary(restored))
        }
    }

    /**
     * Encrypts the mapping so the application can store it and restore later, or in another process. [context]
     * ties the result to what the mapping belongs to, such as a conversation's id, and the same bytes must be
     * given to [open].
     */
    @Synchronized
    fun seal(aead: Aead, context: ByteArray): ByteArray {
        val stored = StoredMapping(values.values.toList())
        return aead.encrypt(stored.toJsonString().toByteArray(Charsets.UTF_8), context)
    }

    override fun toString(): String {
        return "AnonymizationMapping($size replacements)"
    }

    companion object {
        /**
         * Reads a mapping that [seal] wrote.
         *
         * @throws java.security.GeneralSecurityException if the key or [context] is not the one it was sealed
         * with, or the bytes were changed.
         */
        fun open(
            sealed: ByteArray,
            aead: Aead,
            context: ByteArray,
            recorder: AnonymizationRecorder? = null,
        ): AnonymizationMapping {
            val text = String(aead.decrypt(sealed, context), Charsets.UTF_8)
            val stored = StoredMapping.fromJson(Json.parse(text).reqObj)
            val mapping = AnonymizationMapping(recorder)
            for (value in stored.values) {
                mapping.values[value.replacement.lowercase()] = value
            }
            return mapping
        }
    }
}
