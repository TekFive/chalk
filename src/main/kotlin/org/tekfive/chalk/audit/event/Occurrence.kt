package org.tekfive.chalk.audit.event

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.audit.AuditDecision
import java.time.Instant

/**
 * One event as the caller describes it.
 *
 * [actor] is who did it; pass `AuditResources.unknownActor` when the application could not tell. [target] is what
 * it was done to, such as the account a sign-in named. [attributes] are details such as the source address. They
 * are stored encrypted, and those the kind declares searchable can be searched by value. [occurredAt] defaults to
 * now.
 */
data class Occurrence(
    val kind: EventKind,
    val actor: ResourceRef,
    val decision: AuditDecision = AuditDecision.ALLOWED,
    val target: ResourceRef? = null,
    val context: ResourceRef? = null,
    val reasonCode: String? = null,
    val attributes: Map<String, String> = emptyMap(),
    val summary: OccurrenceSummary? = null,
    val occurredAt: Instant? = null,
)

/** Says that one entry stands for [count] events of the same kind between [firstAt] and [lastAt]. */
data class OccurrenceSummary(
    val count: Int,
    val firstAt: Instant,
    val lastAt: Instant,
) {
    init {
        require(count >= 1) { "A summary stands for at least one event." }
        require(!lastAt.isBefore(firstAt)) { "A summary cannot end before it starts." }
    }
}
