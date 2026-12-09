package org.tekfive.chalk.audit

import com.google.crypto.tink.Aead
import org.tekfive.jfk.Json
import java.util.UUID

/** Encrypts a whole entry for a stage, and reads it back. */
internal class EntrySeal(private val aead: Aead) {
    fun seal(entry: AuditEntry): ByteArray {
        val json = entry.toJsonObject().toJsonString()
        return aead.encrypt(json.toByteArray(Charsets.UTF_8), associatedData(entry.entryId))
    }

    /** @throws java.security.GeneralSecurityException when [sealed] was not written for [entryId]. */
    fun open(entryId: UUID, sealed: ByteArray): AuditEntry {
        val json = aead.decrypt(sealed, associatedData(entryId))
        return AuditEntry.fromJson(Json.parse(String(json, Charsets.UTF_8)).reqObj)
    }

    // Binding the ciphertext to the entry ID stops stored content from being swapped for another entry's.
    private fun associatedData(entryId: UUID): ByteArray {
        return entryId.toString().toByteArray(Charsets.UTF_8)
    }
}
