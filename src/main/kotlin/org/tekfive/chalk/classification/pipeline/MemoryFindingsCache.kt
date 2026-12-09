package org.tekfive.chalk.classification.pipeline

import org.tekfive.ack.Ack
import java.security.SecureRandom

/**
 * A findings cache held in memory. It keeps the entries used most recently, up to [maxEntries], and is empty
 * again when the process restarts. Its secret is made when it is created and never leaves it.
 */
class MemoryFindingsCache(private val maxEntries: Int) : FindingsCache(newSecret()) {
    private val entries = RecentEntries(maxEntries)

    /** A cache of the configured size. */
    constructor() : this(configuredEntries())

    init {
        require(maxEntries >= 1) { "A findings cache holds at least one entry." }
    }

    @Synchronized
    override fun read(key: String): String? {
        return entries[key]
    }

    @Synchronized
    override fun write(key: String, pipelineDigest: String, entry: String) {
        entries[key] = entry
    }

    /** Entries in the order they were last used, dropping the one used longest ago when there are too many. */
    private class RecentEntries(private val maxEntries: Int) : LinkedHashMap<String, String>(16, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > maxEntries
        }
    }

    private companion object {
        const val LOAD_FACTOR = 0.75f
        const val SECRET_BYTES = 32

        val configuredEntries = Ack.int(
            "CLASSIFICATION_FINDINGS_CACHE_ENTRIES",
            10_000,
            min = 1,
            description = "Most parts whose findings the in-memory classification cache keeps.",
        )

        fun newSecret(): ByteArray {
            val secret = ByteArray(SECRET_BYTES)
            SecureRandom().nextBytes(secret)
            return secret
        }
    }
}
