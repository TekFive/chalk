package org.tekfive.chalk.audit.event

import org.tekfive.jfk.JsonObject
import java.time.Instant

/** Writes and reads the payload of an event entry. */
object EventPayload {
    internal const val ATTRIBUTES = "attributes"
    internal const val FINGERPRINTS = "fingerprints"
    internal const val SUMMARY = "summary"

    /** The attributes the entry was recorded with. Empty when its payload was pruned. */
    fun attributes(payload: JsonObject?): Map<String, String> {
        val stored = payload?.obj(ATTRIBUTES) ?:
            return emptyMap()
        val attributes = LinkedHashMap<String, String>()
        for (name in stored.keys) {
            attributes[name] = stored.reqString(name)
        }
        return attributes
    }

    /** The summary of an entry that stands for several events, or null for an entry that stands for one. */
    fun summary(payload: JsonObject?): OccurrenceSummary? {
        val stored = payload?.obj(SUMMARY) ?:
            return null
        return OccurrenceSummary(
            count = stored["count"].reqInt,
            firstAt = Instant.ofEpochMilli(stored.reqLong("firstAt")),
            lastAt = Instant.ofEpochMilli(stored.reqLong("lastAt")),
        )
    }

    internal fun summary(summary: OccurrenceSummary): JsonObject {
        return JsonObject(
            mapOf(
                "count" to summary.count,
                "firstAt" to summary.firstAt.toEpochMilli(),
                "lastAt" to summary.lastAt.toEpochMilli(),
            ),
        )
    }

    internal fun fingerprint(fingerprint: AttributeFingerprint): JsonObject {
        return JsonObject(
            mapOf(
                "attribute" to fingerprint.attribute,
                "keyVersion" to fingerprint.keyVersion,
                "hash" to fingerprint.hash.toHexString(),
            ),
        )
    }

    internal fun fingerprints(payload: JsonObject?): List<AttributeFingerprint> {
        val stored = payload?.array(FINGERPRINTS) ?:
            return emptyList()
        val fingerprints = mutableListOf<AttributeFingerprint>()
        for (item in stored.items) {
            val fields = item.reqObj
            fingerprints.add(
                AttributeFingerprint(
                    fields.reqString("attribute"),
                    fields["keyVersion"].reqInt,
                    fields.reqString("hash").hexToByteArray(),
                ),
            )
        }
        return fingerprints
    }
}
