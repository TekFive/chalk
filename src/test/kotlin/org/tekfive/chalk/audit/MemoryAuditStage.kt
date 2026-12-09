package org.tekfive.chalk.audit

import java.time.Instant
import java.util.UUID

/** Holds entries in memory, for tests that read what was recorded without running a relay. */
class MemoryAuditStage : AuditStage {
    private val pending = LinkedHashMap<UUID, AuditEntry>()
    private val confirmed = LinkedHashMap<UUID, AuditEntry>()

    /** Every confirmed entry not yet drained, in the order it was held. */
    val entries: List<AuditEntry>
        @Synchronized get() = confirmed.values.toList()

    @Synchronized
    override fun hold(entry: AuditEntry, state: StagedState) {
        when (state) {
            StagedState.PENDING -> pending[entry.entryId] = entry
            StagedState.CONFIRMED -> confirmed[entry.entryId] = entry
        }
    }

    @Synchronized
    override fun confirm(entryId: UUID) {
        val entry = pending.remove(entryId) ?:
            return
        confirmed[entryId] = entry
    }

    @Synchronized
    override fun discard(entryId: UUID) {
        pending.remove(entryId)
    }

    @Synchronized
    override fun drain(sink: (AuditEntry) -> Unit): Int {
        var delivered = 0
        for (entry in confirmed.values.toList()) {
            sink(entry)
            confirmed.remove(entry.entryId)
            delivered++
        }
        return delivered
    }

    override fun requeueRejected(): Int {
        return 0
    }

    @Synchronized
    override fun backlog(): StageBacklog {
        return StageBacklog(pending.size, confirmed.size, rejected = 0, oldestConfirmedAt = null)
    }

    @Synchronized
    override fun findPending(heldBefore: Instant): List<AuditEntry> {
        return pending.values.toList()
    }
}
