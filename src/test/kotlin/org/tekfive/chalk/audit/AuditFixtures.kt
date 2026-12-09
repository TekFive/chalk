package org.tekfive.chalk.audit

import org.tekfive.chalk.resource.ResourceType
import com.google.crypto.tink.Aead
import com.google.crypto.tink.RegistryConfiguration
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import org.tekfive.keep.encryption.KeysetTemplate
import java.time.Instant
import java.util.UUID

object AuditFixtures {
    val user = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0001"), "User")
    val level = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a0002"), "Sensitivity level")

    fun newAead(): Aead {
        return KeysetTemplate.generateNewKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    fun changed(chain: String, targetId: String, payload: JsonObject? = null): AuditEntry {
        return AuditEntry(
            entryId = uuidV7(),
            chain = chain,
            eventType = EventType.CHANGED,
            action = "level.update",
            actor = user.ref("synthetic-admin"),
            decision = AuditDecision.ALLOWED,
            occurredAt = Instant.ofEpochMilli(1_800_000_000_000),
            target = level.ref(targetId),
            actionId = UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1a00aa"),
            payload = payload,
        )
    }
}
