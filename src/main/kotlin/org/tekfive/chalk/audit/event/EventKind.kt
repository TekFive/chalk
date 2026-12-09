package org.tekfive.chalk.audit.event

import org.tekfive.chalk.resource.ResourceType
import java.util.UUID

/**
 * A kind of event an application records, such as a failed sign-in. The application declares its kinds in code,
 * because a kind exists only where code records it. How long a kind's entries are kept, and whether it is
 * recorded at all, is a setting an administrator can change within the limits declared here.
 */
class EventKind(
    /** Never reuse an ID: entries name their kind by it. */
    val id: UUID,
    /** The label the kind's entries carry as their action, such as `sign-in.failed`. */
    val key: String,
    val name: String,
    /** The fewest days the kind's entries are kept. A setting below this is not followed. */
    val minimumRetentionDays: Int = 0,
    /** True for a kind that is recorded even when its setting turns it off. */
    val isAlwaysRecorded: Boolean = false,
    /** The attributes the kind's entries can be searched by. */
    val searchableAttributes: Set<String> = emptySet(),
) {
    init {
        require(minimumRetentionDays >= 0) { "The minimum retention cannot be negative." }
    }
}

/** The resource types of the events audit. An ID is never reused. */
object EventResources {
    /** The target of a change to an event kind's setting. */
    val eventKind = ResourceType(UUID.fromString("5f0d5a2e-7c53-4f37-b6f0-6a1d3f0c9e41"), "Event kind")
}
