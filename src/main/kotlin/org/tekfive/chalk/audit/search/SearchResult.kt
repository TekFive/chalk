package org.tekfive.chalk.audit.search

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.data.DataLineage
import org.tekfive.chalk.audit.data.DataRecord
import org.tekfive.chalk.audit.data.FieldRef
import org.tekfive.chalk.audit.data.FingerprintMatch
import org.tekfive.chalk.audit.data.RecordLink
import org.tekfive.chalk.audit.data.RowReach
import org.tekfive.chalk.audit.data.RowSet
import org.tekfive.chalk.audit.data.TrackedData
import org.tekfive.jfk.JsonObject
import java.time.Instant
import java.util.UUID

/**
 * Where a search stopped: the last entry it read from each chain, by sequence number. Pass it back as
 * [SearchNarrowing.after], with the rest of the search unchanged, to read the entries that follow.
 */
data class SearchPosition(val sequences: Map<String, Long>) {
    internal fun sequenceIn(chain: String): Long {
        return sequences[chain] ?: 0
    }
}

/**
 * Limits a search to a time range, some event types, or one decision. Denied attempts are listed by decision.
 * [after] continues a search whose result was cut off.
 */
data class SearchNarrowing(
    val from: Instant? = null,
    val until: Instant? = null,
    val eventTypes: Set<EventType> = emptySet(),
    val decision: AuditDecision? = null,
    val after: SearchPosition? = null,
) {
    internal fun filter(base: AuditFilter): AuditFilter {
        return base.copy(from = from, until = until, eventTypes = eventTypes, decision = decision)
    }

    internal fun toFields(): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        if (from != null) {
            fields["from"] = from.toEpochMilli()
        }
        if (until != null) {
            fields["until"] = until.toEpochMilli()
        }
        if (eventTypes.isNotEmpty()) {
            fields["eventTypes"] = eventTypes.map { it.id }.sorted()
        }
        if (decision != null) {
            fields["decision"] = decision.id
        }
        if (after != null) {
            fields["after"] = JsonObject(after.sequences)
        }
        return fields
    }
}

class FoundEntry(
    val chain: String,
    val sequence: Long,
    val entry: AuditEntry,
    /** When the chain stored the entry. */
    val writtenAt: Instant,
    /** True when the entry was stored well after its event, for example because its chain was unreachable. */
    val isLate: Boolean,
)

class SearchResult(
    /**
     * Ordered by when each event happened. Pages follow the order entries were stored, so an entry stored late
     * can come on a later page than entries of events that happened after it.
     */
    val entries: List<FoundEntry>,
    /** True when a chain had more matches than `AUDIT_SEARCH_MAX_RESULTS`. [next] says where to continue. */
    val isTruncated: Boolean,
    /**
     * The entries in this result that started a disclosure with no recorded outcome. Present each as attempted
     * with an unknown result, and assume the data was sent.
     */
    val unknownOutcomeEntryIds: Set<UUID> = emptySet(),
    /** The checkpoint these entries can be checked against, or null when no checkpoint has been taken. */
    val basis: SearchBasis? = null,
    /**
     * Where to continue when the result was cut off, and null when everything was returned. Run the same search
     * again with this as [SearchNarrowing.after], until a result has none.
     */
    val next: SearchPosition? = null,
    /**
     * The entries in this result that are only possibly about what was searched for. Each covered rows that a
     * link without a row map leads to, or its detail was removed when its retention ended. Present them apart
     * from the entries that are certain.
     */
    val possibleEntryIds: Set<UUID> = emptySet(),
) {
    /** Whether [found] is at or before the checkpoint, and so covered by what the checkpoint protects. */
    fun isCovered(found: FoundEntry): Boolean {
        val coveredThrough = basis?.coveredThrough?.get(found.chain) ?:
            return false
        return found.sequence <= coveredThrough
    }

    /** The entries that name the field at [path] of [recordId], such as every entry about one record's birthdate. */
    fun about(recordId: UUID, path: String): List<FoundEntry> {
        val about = mutableListOf<FoundEntry>()
        for (found in entries) {
            val subjects = TrackedData.subjects(found.entry.payload)
            if (subjects.any { it.recordId == recordId && path in it.paths }) {
                about.add(found)
            }
        }
        return about
    }
}

/** The latest checkpoint when a search ran, and the last entry of each chain it covers. */
class SearchBasis(
    val checkpointId: UUID,
    val takenAt: Instant,
    val coveredThrough: Map<String, Long>,
)

/**
 * Records, how they are connected, and everything recorded about them. A trace that starts from some rows of a
 * record holds only the records those rows reached and the operations that covered a reached row.
 */
class RecordTrace(
    /** The records searched for and every record their rows reached. */
    val records: List<DataRecord>,
    /** How each reached record is connected. A record with no link here was searched for directly. */
    val links: List<RecordLink>,
    /** Every link from a field of these records to a field made from it, including fields in the same record. */
    val lineage: List<DataLineage>,
    val result: SearchResult,
    /**
     * Every `Pruned` entry on the data chain: payloads removed from entries, and records removed from what is
     * tracked. When this is not empty, the entries shown are not the whole history, and a trace that found
     * nothing does not mean nothing happened.
     */
    val prunings: List<FoundEntry> = emptyList(),
    /**
     * True when more records are linked to the ones searched for than `AUDIT_SEARCH_MAX_RECORDS` lets one search
     * hold. The records left out, and everything done with them, are missing from this result.
     */
    val isLinkLimitReached: Boolean = false,
    /** The rows of each record the trace reached, split into certain and possible. */
    val rows: Map<UUID, RowReach> = emptyMap(),
)

class ValueSearchResult(
    /** Every field that held the value, and when. Two records mean the same value arrived twice. */
    val matches: List<FingerprintMatch>,
    /** The fingerprint key versions the value was looked up under. */
    val keyVersionsSearched: Set<Int>,
    /**
     * Key versions that fingerprints of this data type were stored under and that can no longer be searched. When
     * this is not empty, an empty result does not mean the value was never present.
     */
    val retiredKeyVersions: Set<Int>,
    val trace: RecordTrace,
) {
    /** The records that held the value themselves, without the records linked to them. */
    val recordIds: Set<UUID>
        get() = matches.map { it.field.recordId }.toSet()

    val result: SearchResult
        get() = trace.result
}

/** One send of some fields to a counterparty. */
class Delivery(
    val counterparty: ResourceRef,
    val fields: Set<FieldRef>,
    val entry: FoundEntry,
    /** False for a send that was started and has no recorded outcome. Assume it was delivered. */
    val isOutcomeKnown: Boolean,
    /** The rows that were sent, for each record the send named rows of. A record not listed was sent whole. */
    val rows: Map<UUID, RowSet> = emptyMap(),
)

/** Where the fields of a record, and of the records made from it, were sent. */
class Distribution(
    /** Every delivery, however many there are. */
    val deliveries: List<Delivery>,
    /**
     * True when more records were made from the record than `AUDIT_SEARCH_MAX_RECORDS` lets one search hold.
     * Sends of the records left out are missing.
     */
    val isLinkLimitReached: Boolean,
) {
    /** Everything each counterparty received over all its deliveries. */
    fun fieldsByCounterparty(): Map<ResourceRef, Set<FieldRef>> {
        val received = LinkedHashMap<ResourceRef, MutableSet<FieldRef>>()
        for (delivery in deliveries) {
            received.getOrPut(delivery.counterparty) { mutableSetOf() }.addAll(delivery.fields)
        }
        return received
    }
}
