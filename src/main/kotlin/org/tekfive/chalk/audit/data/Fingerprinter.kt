package org.tekfive.chalk.audit.data

import com.google.crypto.tink.prf.PrfSet
import org.tekfive.chalk.classification.DataType
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** A keyed hash of one value, and the version of the key that made it. */
class Fingerprint(
    val keyVersion: Int,
    val hash: ByteArray,
) {
    /** Equal for two fingerprints with the same key version and hash, so one can be found in a map or a set. */
    internal val key: String
        get() = "$keyVersion:${hash.toHexString()}"
}

/**
 * Turns a value into a fingerprint, so the audit history can be searched by a value it never stores.
 *
 * The key protects the values as an encryption key would: a Social Security number has under a billion possible
 * values, so anyone holding the key can fingerprint all of them and reverse the stored fingerprints. Use a keyset
 * kept apart from the encryption keys.
 *
 * Each key in the keyset is one version. New fingerprints use the primary key. Older keys stay usable for search
 * for as long as they remain in the keyset, and removing one makes its fingerprints permanently unsearchable.
 */
class Fingerprinter(private val keys: PrfSet) {
    /** The key version new fingerprints are made under. */
    internal val primaryVersion: Int
        get() = keys.primaryId

    /** Returns null when [value] has no standard form under the data type's normalization rule. */
    fun fingerprint(dataType: DataType, value: String): Fingerprint? {
        val input = input(dataType, value) ?:
            return null
        return Fingerprint(keys.primaryId, keys.computePrimary(input, HASH_BYTES))
    }

    /** The fingerprint of [value] under every key version still in the keyset, for searching. */
    fun candidates(dataType: DataType, value: String): List<Fingerprint> {
        val input = input(dataType, value) ?:
            return emptyList()

        val candidates = mutableListOf<Fingerprint>()
        for ((version, key) in keys.prfs) {
            candidates.add(Fingerprint(version, key.compute(input, HASH_BYTES)))
        }
        return candidates
    }

    // The data type and rule are part of the input, so equal text of two data types gives two fingerprints. Each
    // part is written with its length, so no two different sets of parts give the same bytes.
    private fun input(dataType: DataType, value: String): ByteArray? {
        val normalized = dataType.normalizationRule.normalize(value) ?:
            return null

        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        for (part in listOf(FORMAT, dataType.id.toString(), dataType.normalizationRule.id.toString(), normalized)) {
            val encoded = part.toByteArray(Charsets.UTF_8)
            out.writeInt(encoded.size)
            out.write(encoded)
        }
        return bytes.toByteArray()
    }

    companion object {
        internal const val HASH_BYTES = 32
        private const val FORMAT = "fingerprint-v1"
    }
}
