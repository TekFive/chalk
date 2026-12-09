package org.tekfive.chalk.audit.change

import org.tekfive.chalk.audit.AuditStage
import org.tekfive.ack.Ack
import org.tekfive.keep.db.DatabaseHandle
import java.time.Clock

/**
 * Resolves change entries that stayed pending because the process stopped between holding an entry and learning
 * how its transaction ended.
 */
class ChangeAuditRecovery(
    private val stage: AuditStage,
    private val handle: DatabaseHandle,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Returns how many pending entries were confirmed or discarded. */
    fun run(): Int {
        val graceSeconds = graceSeconds().toLong()
        val now = clock.instant()
        val pending = stage.findPending(now.minusSeconds(graceSeconds))

        for (entry in pending) {
            val committed = handle.independentTransaction { ChangeMarkers.isCommitted(entry.entryId) }
            if (committed) {
                stage.confirm(entry.entryId)
            } else {
                stage.discard(entry.entryId)
            }
        }

        // A marker is needed only while its entry can still be pending. Twice the grace period leaves room for
        // an entry held just after its marker's timestamp.
        val markerCutoff = now.minusSeconds(graceSeconds * MARKER_GRACE_PERIODS)
        handle.independentTransaction { ChangeMarkers.removeAddedBefore(markerCutoff) }
        return pending.size
    }

    companion object {
        private const val MARKER_GRACE_PERIODS = 2

        private val graceSeconds = Ack.int(
            "CHANGE_AUDIT_RECOVERY_GRACE_SECONDS",
            300,
            min = 1,
            description = "Seconds a change audit entry may stay pending before recovery resolves it.",
        )
    }
}
