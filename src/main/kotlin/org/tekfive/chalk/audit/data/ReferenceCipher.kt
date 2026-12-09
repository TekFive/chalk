package org.tekfive.chalk.audit.data

import com.google.crypto.tink.Aead

/**
 * Encrypts subject references for storage, and opens them again.
 *
 * A reference such as a medical record number is regulated data by itself. Use a keyset kept apart from the
 * fingerprint keys and from the keys that protect chain payloads, so a copy of the database and of those keys
 * still shows no reference.
 */
class ReferenceCipher(private val aead: Aead) {
    /** [identity] ties the result to one subject, so it cannot be opened in the place of another subject's. */
    internal fun seal(reference: String, identity: ByteArray): ByteArray {
        return aead.encrypt(reference.toByteArray(Charsets.UTF_8), identity)
    }

    internal fun open(sealed: ByteArray, identity: ByteArray): String {
        return String(aead.decrypt(sealed, identity), Charsets.UTF_8)
    }
}
