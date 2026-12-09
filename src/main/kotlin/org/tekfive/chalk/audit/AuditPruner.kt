package org.tekfive.chalk.audit

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.ack.Ack
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** What one pruning run removed. */
class PruneResult(
    val removed: Int,
    /** Entries in the range that have no retention period and so were kept. */
    val keptForGood: Int,
    val firstSequence: Long?,
    val lastSequence: Long?,
)

/**
 * Removes the payloads of old entries of one chain. The entries themselves stay, so the chain still verifies and
 * still shows that something happened, by whom, and when.
 *
 * Only an entry whose own retention period has ended can lose its payload. An entry written without one is kept
 * for good.
 */
class AuditPruner(
    private val chain: AuditChain,
    private val stage: AuditStage,
    private val clock: Clock = Clock.systemUTC(),
    /** Runs with the IDs of the entries whose payloads were removed, for example to drop their search index rows. */
    private val afterPrune: (List<UUID>) -> Unit = {},
) {
    /**
     * Removes the payloads of the entries of [eventTypes] that happened before [before]. A `Pruned` entry naming
     * the range and [actor] is held before anything is removed. One run removes at most
     * `AUDIT_PRUNE_BATCH_SIZE` payloads; run it again for more.
     *
     * @throws IllegalArgumentException when an entry in the range must still be kept. Nothing is removed then.
     */
    fun prune(actor: ResourceRef, eventTypes: Set<EventType>, before: Instant): PruneResult {
        require(eventTypes.isNotEmpty()) { "Name the event types to prune." }
        val now = clock.instant()
        val candidates = chain.findWithPayload(eventTypes, before, batchSize())

        val expired = mutableListOf<ChainedEntry>()
        var keptForGood = 0
        var tooEarly = 0
        for (candidate in candidates) {
            val retainUntil = candidate.entry.retainUntil
            if (retainUntil == null) {
                keptForGood++
            } else if (retainUntil.isAfter(now)) {
                tooEarly++
            } else {
                expired.add(candidate)
            }
        }
        require(tooEarly == 0) { "$tooEarly entries in the range must still be kept. Nothing was removed." }
        if (expired.isEmpty()) {
            return PruneResult(0, keptForGood, null, null)
        }

        val first = expired.first().sequence
        val last = expired.last().sequence
        stage.hold(pruned(actor, eventTypes, before, expired.size, first, last), StagedState.CONFIRMED)
        val removed = chain.removePayloads(expired.map { it.sequence })
        afterPrune(expired.map { it.entry.entryId })
        return PruneResult(removed, keptForGood, first, last)
    }

    private fun pruned(
        actor: ResourceRef,
        eventTypes: Set<EventType>,
        before: Instant,
        count: Int,
        firstSequence: Long,
        lastSequence: Long,
    ): AuditEntry {
        val payload = mapOf(
            "eventTypes" to eventTypes.map { it.id }.sorted(),
            "before" to before.toEpochMilli(),
            "count" to count,
            "firstSequence" to firstSequence,
            "lastSequence" to lastSequence,
        )
        return AuditEntry(
            entryId = uuidV7(),
            chain = chain.name,
            eventType = EventType.PRUNED,
            action = "prune",
            actor = actor,
            decision = AuditDecision.ALLOWED,
            occurredAt = clock.instant(),
            payload = JsonObject(payload),
        )
    }

    companion object {
        private val batchSize = Ack.int(
            "AUDIT_PRUNE_BATCH_SIZE",
            1000,
            min = 1,
            description = "Most audit entry payloads one pruning run removes.",
        )
    }
}
