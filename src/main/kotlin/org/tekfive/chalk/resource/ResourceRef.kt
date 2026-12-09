package org.tekfive.chalk.resource

import java.util.UUID

/**
 * A kind of thing in the system that can act, be changed, be viewed, or receive data. Each one is declared in code
 * with an [id] that is never reused, because audit history refers to it for as long as the history is kept.
 */
class ResourceType(
    val id: UUID,
    val name: String,
) {
    fun ref(resourceId: String): ResourceRef {
        return ResourceRef(id, resourceId)
    }
}

/** Points at one resource: its type and its ID within that type. */
data class ResourceRef(
    val typeId: UUID,
    val id: String,
)
