package org.tekfive.chalk.audit.data

import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.pipeline.FoundValueReceiver
import java.util.UUID

/**
 * Collects the fingerprints of the values a classifier finds inside longer text, such as a Social Security
 * number in a note, so the record that holds the text can be searched by them. It keeps fingerprints and no
 * text.
 *
 * Get one from [DataAudit.foundValues], give it to the classifier while the content is examined, and then give it
 * to the operation that records the content. Use one for one record, from one thread.
 *
 * ```kotlin
 * val found = audit.foundValues()
 * val inspection = classifier.inspect(values, found)
 * audit.bringIn(actor, source, inspection.classified, values, found = found)
 * ```
 *
 * A found value leads to the record and the path of its text. It is not kept with the row's subject, because a
 * number in a note can belong to someone else.
 */
class FoundValues internal constructor(
    private val fingerprinter: Fingerprinter,
    private val searchable: Map<UUID, DataType>,
    private val limit: Int,
) : FoundValueReceiver() {
    private val kept = LinkedHashMap<Pair<String, UUID>, LinkedHashMap<String, Fingerprint>>()

    /** How many different values are kept. */
    var count = 0
        private set

    /**
     * How many values were not kept because `DATA_AUDIT_FOUND_VALUES_MAX` was reached. The record cannot be
     * searched by them.
     */
    var passedOver = 0
        private set

    /** Keeps the fingerprint of [text] when [dataTypeId] is searchable and the text has a standard form. */
    override fun found(path: String, dataTypeId: UUID, text: String) {
        val dataType = searchable[dataTypeId] ?:
            return

        val fingerprint = fingerprinter.fingerprint(dataType, text) ?:
            return

        val atPath = kept.getOrPut(Pair(path, dataTypeId)) { LinkedHashMap() }
        if (fingerprint.key in atPath) {
            return
        }
        if (count >= limit) {
            passedOver++
            return
        }
        atPath[fingerprint.key] = fingerprint
        count++
    }

    /**
     * The fingerprints found at [path] of [dataType], to store for [row]. [whole] is the whole value at the path.
     * A found value equal to it is left out, because the whole value is fingerprinted where it is stored.
     */
    internal fun placed(path: String, row: Int, dataType: DataType, whole: String?): List<PlacedFingerprint> {
        val atPath = kept[Pair(path, dataType.id)]
        if (atPath == null || !dataType.searchable) {
            return emptyList()
        }
        val wholeKey = whole?.let { fingerprinter.fingerprint(dataType, it)?.key }
        val placed = mutableListOf<PlacedFingerprint>()
        for ((key, fingerprint) in atPath) {
            if (key != wholeKey) {
                placed.add(PlacedFingerprint(path, row, dataType.id, fingerprint))
            }
        }
        return placed
    }
}
