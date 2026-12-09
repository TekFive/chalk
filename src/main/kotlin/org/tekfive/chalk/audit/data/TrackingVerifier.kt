package org.tekfive.chalk.audit.data

import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.ChainedEntry
import org.tekfive.chalk.audit.EventType
import org.tekfive.ack.Ack
import org.tekfive.keep.db.DatabaseHandle
import java.util.UUID

/** An entry whose record no longer matches what the entry recorded about it. */
class TrackingMismatch(
    /** The entry's place in the data chain. */
    val sequence: Long,
    val entryId: UUID,
    val recordId: UUID,
    val reason: String,
)

/** What comparing the tracking tables with the data chain found. */
class TrackingVerification(
    /** Entries that were compared with the tracking tables. */
    val entriesChecked: Long,
    /** Entries whose detail was removed when its retention ended. Nothing says what they recorded. */
    val entriesWithoutDetail: Long,
    val mismatches: List<TrackingMismatch>,
    /** True when the check stopped at `DATA_AUDIT_VERIFY_MAX_MISMATCHES`. There may be more. */
    val isTruncated: Boolean,
) {
    val isIntact: Boolean
        get() = mismatches.isEmpty()
}

/**
 * Checks that the tracking tables still say what the data chain's entries recorded: which subject each row of a
 * record is about, and which records a record was made from and how their rows line up.
 *
 * The chain's own hashes do not cover the tracking tables. Each entry that brings data in or derives it holds a
 * digest of those rows instead, and this compares them. Verify the chain first: this trusts the entries.
 */
class TrackingVerifier(
    private val dataChain: AuditChain,
    private val handle: DatabaseHandle,
) {
    /**
     * Reads every `Entered` and `Derived` entry of the chain and compares it with the tracking tables, so the
     * cost grows with the chain and with the rows of the records.
     *
     * It finds a row pointed at another subject, a subject list added or removed, and a link or row map changed
     * or removed. It does not find a link that was added without an entry.
     */
    fun verify(): TrackingVerification {
        val filter = AuditFilter(eventTypes = setOf(EventType.ENTERED, EventType.DERIVED))
        val limit = pageSize()
        val maxMismatches = maxMismatches()
        val mismatches = mutableListOf<TrackingMismatch>()
        var checked = 0L
        var withoutDetail = 0L
        var after = 0L

        while (mismatches.size < maxMismatches) {
            val page = dataChain.findEntries(filter, after, limit)
            for (chained in page) {
                if (chained.entry.payload == null) {
                    withoutDetail++
                    continue
                }
                checked++
                mismatches.addAll(handle.independentTransaction(cache = false) { problemsWith(chained) })
            }
            if (page.size < limit) {
                break
            }
            after = page.last().sequence
        }
        val isTruncated = mismatches.size >= maxMismatches
        return TrackingVerification(checked, withoutDetail, mismatches.take(maxMismatches), isTruncated)
    }

    private fun problemsWith(chained: ChainedEntry): List<TrackingMismatch> {
        val entry = chained.entry
        val problems = mutableListOf<TrackingMismatch>()
        if (entry.eventType == EventType.ENTERED) {
            val recorded = DataAuditPayload.subjectDigest(entry.payload)
            for (subject in DataAuditPayload.subjects(entry.payload)) {
                if (SubjectTracking.digestOf(subject.recordId) != recorded) {
                    val reason = "The subjects of the record's rows are not the ones the entry recorded."
                    problems.add(TrackingMismatch(chained.sequence, entry.entryId, subject.recordId, reason))
                }
            }
            return problems
        }

        val recorded = DataAuditPayload.linkDigests(entry.payload)
        if (recorded.isEmpty()) {
            return problems
        }
        for (output in DataAuditPayload.outputs(entry.payload)) {
            val stored = RecordLinks.findInto(output.recordId).map { it.digest }.toSet()
            if (!stored.containsAll(recorded)) {
                val reason = "A link or row map the entry recorded is missing or was changed."
                problems.add(TrackingMismatch(chained.sequence, entry.entryId, output.recordId, reason))
            }
        }
        return problems
    }

    companion object {
        private val pageSize = Ack.int(
            "DATA_AUDIT_VERIFY_PAGE_SIZE",
            500,
            min = 1,
            description = "Entries read from the data chain at once while the tracking tables are checked.",
        )

        private val maxMismatches = Ack.int(
            "DATA_AUDIT_VERIFY_MAX_MISMATCHES",
            100,
            min = 1,
            description = "Mismatches after which a check of the tracking tables stops.",
        )
    }
}
