package org.tekfive.chalk.audit.event

import com.google.crypto.tink.prf.PrfSet
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Locale

/** A keyed hash of one attribute value, and the version of the key that made it. */
class AttributeFingerprint(
    val attribute: String,
    val keyVersion: Int,
    val hash: ByteArray,
)

/**
 * Turns an attribute value, such as a source address, into a fingerprint, so events can be searched by a value
 * that is stored only encrypted.
 *
 * Anyone holding the key can fingerprint every possible address and reverse the stored fingerprints, so keep the
 * keyset apart from the encryption keys. Each key in the keyset is one version. New fingerprints use the primary
 * key, and removing a key makes its fingerprints permanently unsearchable.
 *
 * Values are compared after trimming and lowercasing. A value with several written forms, such as an IPv6
 * address, must be passed in one form every time.
 */
class AttributeFingerprinter(private val keys: PrfSet) {
    fun fingerprint(attribute: String, value: String): AttributeFingerprint {
        return AttributeFingerprint(attribute, keys.primaryId, keys.computePrimary(input(attribute, value), HASH_BYTES))
    }

    /** The fingerprint of [value] under every key version still in the keyset, for searching. */
    fun candidates(attribute: String, value: String): List<AttributeFingerprint> {
        val input = input(attribute, value)
        val candidates = mutableListOf<AttributeFingerprint>()
        for ((version, key) in keys.prfs) {
            candidates.add(AttributeFingerprint(attribute, version, key.compute(input, HASH_BYTES)))
        }
        return candidates
    }

    // The attribute name is part of the input, so equal text in two attributes gives two fingerprints. The format
    // name keeps these apart from every other fingerprint made with the same keyset. Each part is written with
    // its length, so no two different sets of parts give the same bytes.
    private fun input(attribute: String, value: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        for (part in listOf(FORMAT, attribute, value.trim().lowercase(Locale.ROOT))) {
            val encoded = part.toByteArray(Charsets.UTF_8)
            out.writeInt(encoded.size)
            out.write(encoded)
        }
        return bytes.toByteArray()
    }

    companion object {
        internal const val HASH_BYTES = 32
        private const val FORMAT = "event-attribute-v1"
    }
}
