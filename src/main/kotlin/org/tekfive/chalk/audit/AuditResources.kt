package org.tekfive.chalk.audit

import org.tekfive.chalk.resource.ResourceType
import java.util.UUID

/** The resource types the audit history itself acts as. An ID is never reused. */
object AuditResources {
    /** The actor of an entry the ledger writes on its own behalf, such as a gap marker. */
    val ledger = ResourceType(UUID.fromString("afa0a2b0-8f85-4ff5-976d-24dae6754a1f"), "Audit ledger")

    private val unknown = ResourceType(UUID.fromString("c1d6a0f4-2f0b-4d0e-9a61-0d1f6c1f7b52"), "Unknown actor")

    /**
     * The actor of an entry about something done by someone the application could not identify, such as a
     * sign-in attempt that failed. What the application does know, such as the name that was typed, belongs in
     * the entry's payload.
     */
    val unknownActor = unknown.ref("unknown")
}
