package org.tekfive.chalk.audit.data

import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFilter
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.tekfive.keep.db.DatabaseHandle
import java.util.UUID

/** An entry the index found, and its place in the data chain. */
class IndexedEntry(
    val entryId: UUID,
    val sequence: Long,
)

/**
 * Which records each data chain entry touched, so every entry about a record can be found without reading the
 * whole chain. Each row also holds what a search narrows by, so a search for a few sends among many views reads
 * only the sends. Everything here repeats what the entries say and can be rebuilt from them.
 */
internal object DataEntrySubjects : Table("data_entry_subjects") {
    val entryId = javaUUID("entry_id")
    val recordId = javaUUID("record_id")

    /** The entry's place in the data chain. A search pages through entries in this order. */
    val sequence = long("sequence")
    val eventTypeId = integer("event_type_id")
    val decisionId = integer("decision_id")

    /** In milliseconds, as the chain stores it, so a time range selects the same entries here as there. */
    val occurredAt = long("occurred_at")

    override val primaryKey = PrimaryKey(entryId, recordId)

    init {
        index(false, recordId, sequence)
    }

    /**
     * The entries about any of [recordIds], oldest first, starting after [afterSequence] and returning at most
     * [limit]. Of [filter], only the event types, the decision, and the time range apply. An entry that touched
     * several of the records is listed once.
     */
    fun findEntries(recordIds: Set<UUID>, filter: AuditFilter, afterSequence: Long, limit: Int): List<IndexedEntry> {
        if (recordIds.isEmpty()) {
            return emptyList()
        }

        var condition: Op<Boolean> = (recordId inList recordIds) and (sequence greater afterSequence)
        if (filter.eventTypes.isNotEmpty()) {
            condition = condition and (eventTypeId inList filter.eventTypes.map { it.id })
        }
        if (filter.decision != null) {
            condition = condition and (decisionId eq filter.decision.id)
        }
        if (filter.from != null) {
            condition = condition and (occurredAt greaterEq filter.from.toEpochMilli())
        }
        if (filter.until != null) {
            condition = condition and (occurredAt lessEq filter.until.toEpochMilli())
        }

        val rows = select(sequence, entryId)
            .withDistinct()
            .where { condition }
            .orderBy(sequence, SortOrder.ASC)
            .limit(limit)
        return rows.map { IndexedEntry(it[entryId], it[sequence]) }
    }
}

/**
 * Records which records an entry touched and how each disclosure ended, once the entry is in its chain. Pass
 * [index] to the relay as its after-append step. An entry delivered twice is indexed once.
 */
class DataAuditIndex(private val handle: DatabaseHandle) {
    /** [sequence] is the entry's place in its chain, which the relay passes with the entry. */
    fun index(entry: AuditEntry, sequence: Long) {
        if (entry.chain != DataAudit.CHAIN) {
            return
        }
        val recordIds = DataAuditPayload.recordIds(entry.payload)

        handle.independentTransaction(cache = false) {
            for (id in recordIds) {
                DataEntrySubjects.insertIgnore {
                    it[entryId] = entry.entryId
                    it[recordId] = id
                    it[DataEntrySubjects.sequence] = sequence
                    it[eventTypeId] = entry.eventType.id
                    it[decisionId] = entry.decision.id
                    it[occurredAt] = entry.occurredAt.toEpochMilli()
                }
            }
            indexDisclosure(entry)
        }
    }

    /**
     * Drops what the index holds about entries whose payloads were removed. Pass it to `AuditPruner` as its last
     * step. A record with no entry left here can then be removed by [RecordPruner].
     */
    fun forget(entryIds: List<UUID>) {
        if (entryIds.isEmpty()) {
            return
        }
        handle.independentTransaction(cache = false) {
            DataEntrySubjects.deleteWhere { entryId inList entryIds }
            DataDisclosures.forget(entryIds)
        }
    }

    private fun indexDisclosure(entry: AuditEntry) {
        if (entry.action == DataAudit.ACTION_INTENT) {
            DataDisclosures.start(entry.entryId, entry.occurredAt)
            return
        }
        if (entry.action != DataAudit.ACTION_DELIVERED && entry.action != DataAudit.ACTION_FAILED) {
            return
        }
        val intentEntryId = entry.payload?.uuid(DataAuditPayload.INTENT_ENTRY_ID) ?:
            return
        DataDisclosures.end(intentEntryId, entry.occurredAt, entry.action)
    }
}
