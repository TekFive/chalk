package org.tekfive.chalk.audit

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import java.time.Clock

/** How much a verification can promise. */
enum class AssuranceTier(val covers: String) {
    /** No checkpoint outside the database was compared. */
    LOCAL(
        "Edited, removed, and reordered entries are detected. A removed tail whose head was made to match, a " +
            "restored older copy, and a fully rewritten chain are not.",
    ),

    /** The chains were compared with a checkpoint kept outside the database. */
    EXTERNAL_CHECKPOINT(
        "Edited, removed, and reordered entries are detected, and so are a removed tail, a restored older copy, " +
            "and a rewritten chain, up to the checkpoint.",
    ),
}

/** How a chain compares with the checkpoint. */
enum class CheckpointStanding {
    /** The chain still holds the entry the checkpoint recorded, unchanged. */
    MATCHES,

    /** The chain is shorter than the checkpoint: its tail was removed or an older copy was restored. */
    ROLLED_BACK,

    /** The chain holds a different entry at the checkpoint's place, so its history was rewritten. */
    REWRITTEN,

    /** No checkpoint covers this chain. */
    NOT_COVERED,
}

class ChainReport(
    val chain: String,
    val verification: AuditVerification,
    val standing: CheckpointStanding,
) {
    val isIntact: Boolean
        get() = verification is AuditVerification.Intact &&
            (standing == CheckpointStanding.MATCHES || standing == CheckpointStanding.NOT_COVERED)
}

class VerificationReport(
    val chains: List<ChainReport>,
    /** The checkpoint the chains were compared with, or null when there was none. */
    val checkpoint: AuditCheckpoint?,
    val tier: AssuranceTier,
) {
    val isIntact: Boolean
        get() = chains.all { it.isIntact }
}

/**
 * Verifies a set of chains together and takes checkpoints of them. Checking the chains against one joint
 * checkpoint shows when one of them was put back to an earlier state while the others were not.
 */
class AuditVerifier(
    private val chains: List<AuditChain>,
    /** Null runs without checkpoints, which leaves the cases named by [AssuranceTier.LOCAL] undetected. */
    private val store: CheckpointStore?,
    private val stage: AuditStage,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * Verifies every chain and compares it with the latest checkpoint. With [headersOnly] no payload is read, so
     * it works on chains opened without their key.
     */
    fun verify(headersOnly: Boolean = false): VerificationReport {
        val checkpoint = store?.latest()
        val reports = mutableListOf<ChainReport>()
        for (chain in chains) {
            reports.add(ChainReport(chain.name, chain.verify(headersOnly), standing(chain, checkpoint)))
        }
        val tier = if (checkpoint == null) {
            AssuranceTier.LOCAL
        } else {
            AssuranceTier.EXTERNAL_CHECKPOINT
        }
        return VerificationReport(reports, checkpoint, tier)
    }

    private fun standing(chain: AuditChain, checkpoint: AuditCheckpoint?): CheckpointStanding {
        val recorded = checkpoint?.heads?.firstOrNull { it.chain == chain.name } ?:
            return CheckpointStanding.NOT_COVERED
        val stored = chain.hashAt(recorded.sequence) ?:
            return CheckpointStanding.ROLLED_BACK
        if (!stored.contentEquals(recorded.hash)) {
            return CheckpointStanding.REWRITTEN
        }
        return CheckpointStanding.MATCHES
    }

    /**
     * Verifies the chains, saves their heads as one checkpoint, and records on each chain that it was taken.
     *
     * @throws IllegalStateException when there is no checkpoint store, or a chain does not verify. A checkpoint
     * of a broken chain would make the damage look approved.
     */
    fun checkpoint(actor: ResourceRef): AuditCheckpoint {
        val checkpoints = checkNotNull(store) { "No checkpoint store is configured." }
        val report = verify()
        check(report.isIntact) { "A chain does not verify, so no checkpoint was taken." }

        val checkpoint = AuditCheckpoint(uuidV7(), clock.instant(), chains.map { it.head() })
        checkpoints.save(checkpoint)
        for (head in checkpoint.heads) {
            stage.hold(recorded(actor, checkpoint, head), StagedState.CONFIRMED)
        }
        return checkpoint
    }

    private fun recorded(actor: ResourceRef, checkpoint: AuditCheckpoint, head: ChainHead): AuditEntry {
        val payload = mapOf(
            "checkpointId" to checkpoint.id.toString(),
            "sequence" to head.sequence,
            "hash" to head.hash.toHexString(),
        )
        return AuditEntry(
            entryId = uuidV7(),
            chain = head.chain,
            eventType = EventType.CHECKPOINTED,
            action = "checkpoint",
            actor = actor,
            decision = AuditDecision.ALLOWED,
            occurredAt = checkpoint.takenAt,
            payload = JsonObject(payload),
        )
    }
}
