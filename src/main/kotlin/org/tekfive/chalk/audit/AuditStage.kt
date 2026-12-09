package org.tekfive.chalk.audit

import java.time.Instant
import java.util.UUID

/**
 * A durable place where an audit entry waits before it is written to its chain. Callers record through a stage so
 * they never wait on the chain, and an [AuditRelay] moves entries on later.
 *
 * An entry about a change that has not committed yet is held as pending. The caller confirms it once the commit
 * is known to have succeeded, or discards it when the change rolled back. Only confirmed entries are delivered.
 */
interface AuditStage {
    /**
     * Returns only after [entry] is durable. A caller must not perform the operation the entry describes when
     * this throws.
     */
    fun hold(entry: AuditEntry, state: StagedState)

    /** Makes a pending entry deliverable. Confirming an entry that is no longer pending does nothing. */
    fun confirm(entryId: UUID)

    /** Removes a pending entry whose operation did not happen. */
    fun discard(entryId: UUID)

    /**
     * Passes confirmed entries to [sink] in the order they were created and removes each one after [sink] returns.
     * An entry can be delivered again after a failure, so [sink] must accept an entry it has already stored.
     * Returns the number delivered.
     *
     * An entry is never dropped. When [sink] throws [AuditEntryRejectedException], or the stage cannot read an
     * entry, that entry is set aside as rejected and the run goes on. Any other exception from [sink] ends the run
     * and leaves the entry and those after it for the next run.
     */
    fun drain(sink: (AuditEntry) -> Unit): Int

    /** Makes every rejected entry deliverable again, once the cause of its rejection is fixed. Returns the number. */
    fun requeueRejected(): Int

    /** What is waiting in the stage, so a stuck relay or a rejected entry is noticed. */
    fun backlog(): StageBacklog

    /**
     * Returns entries still pending that were held before [heldBefore]. These were left behind by a process that
     * stopped between holding an entry and learning whether its change committed.
     */
    fun findPending(heldBefore: Instant): List<AuditEntry>
}

/** Thrown by a drain sink for an entry that can never be written as it is, such as one naming an unknown chain. */
class AuditEntryRejectedException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class StageBacklog(
    val pending: Int,
    val confirmed: Int,
    val rejected: Int,
    /** When the longest-waiting confirmed entry was held. Null when none is waiting. */
    val oldestConfirmedAt: Instant?,
)

enum class StagedState {
    /** The operation's outcome is not known yet. */
    PENDING,

    /** The operation happened, so the entry can be written to its chain. */
    CONFIRMED,
}
