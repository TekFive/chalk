package org.tekfive.chalk.classification.pipeline

import org.slf4j.LoggerFactory
import org.tekfive.jfk.Json
import org.tekfive.jfk.JsonMappingException
import java.security.MessageDigest
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Keeps what the stages found in a part, so the same content under the same pipeline version is not examined
 * again. It keeps positions and data type IDs, never text.
 *
 * An entry is kept under a keyed digest of the content, so the cache cannot be searched for a known value without
 * the secret. Each entry is also sealed with the secret: one that was changed where it is stored reads as absent
 * and the content is examined again. Without that, someone able to write to the store could make the classifier
 * report that sensitive content holds nothing.
 *
 * A subclass decides where entries are kept. An instance can be shared between threads if its subclass can.
 *
 * @throws IllegalArgumentException if [secret] is shorter than 32 bytes.
 */
abstract class FindingsCache(secret: ByteArray) {
    private val secret = secret.copyOf()

    init {
        require(secret.size >= MIN_SECRET_BYTES) { "The secret of a findings cache must be at least 32 bytes." }
    }

    /** The text last given to [write] under [key], or null when there is none. */
    protected abstract fun read(key: String): String?

    /**
     * Keeps [entry] under [key]. [pipelineDigest] names the pipeline version the entry belongs to, so a store can
     * remove the entries of a version that is no longer run.
     */
    protected abstract fun write(key: String, pipelineDigest: String, entry: String)

    internal fun find(pipelineDigest: String, part: ContentPart): StoredFindings? {
        val key = keyOf(pipelineDigest, part)
        val entry = read(key)
            ?: return null
        val seal = entry.substringBefore(SEAL_END, "")
        val text = entry.substringAfter(SEAL_END, "")
        if (!MessageDigest.isEqual(seal.toByteArray(), sealOf(key, text).toByteArray())) {
            log.warn("A findings cache entry does not match its seal and is not used.")
            return null
        }
        return try {
            StoredFindings.fromJson(Json.parse(text).reqObj)
        } catch (_: JsonMappingException) {
            // An entry written by a release with another format. The content is examined again.
            null
        }
    }

    internal fun keep(pipelineDigest: String, part: ContentPart, findings: StoredFindings) {
        val key = keyOf(pipelineDigest, part)
        val text = findings.toJsonString()
        write(key, pipelineDigest, "${sealOf(key, text)}$SEAL_END$text")
    }

    /**
     * Names everything a part's findings depend on: the pipeline version, the kind of content, the text, and for
     * a kind with a field name the path. The path of a document block is only a position, so the same block on
     * another page has the same key.
     */
    private fun keyOf(pipelineDigest: String, part: ContentPart): String {
        val path = if (part.kind.hasFieldName) {
            part.path
        } else {
            ""
        }
        return hmac("key", pipelineDigest, part.kind.id.toString(), path, part.text)
    }

    private fun sealOf(key: String, text: String): String {
        return hmac("seal", key, text)
    }

    private fun hmac(vararg fields: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(secret, ALGORITHM))
        for (field in fields) {
            val bytes = field.toByteArray(Charsets.UTF_8)
            // Each field is preceded by its length, so two different lists of fields never give the same bytes.
            mac.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
            mac.update(FIELD_END)
            mac.update(bytes)
        }
        return HexFormat.of().formatHex(mac.doFinal())
    }

    private companion object {
        val log = LoggerFactory.getLogger(FindingsCache::class.java)

        const val ALGORITHM = "HmacSHA256"
        const val MIN_SECRET_BYTES = 32
        const val SEAL_END = ":"
        const val FIELD_END: Byte = 0
    }
}
