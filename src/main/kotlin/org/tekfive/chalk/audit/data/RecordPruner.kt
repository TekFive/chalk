package org.tekfive.chalk.audit.data

import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.resource.ResourceRef
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tekfive.ack.Ack
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import org.tekfive.keep.db.DatabaseHandle
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** What one run of [RecordPruner] removed. */
class RecordPruneResult(
    val records: Int,
    /** Subjects no remaining record is about. Their values and encrypted references were removed with them. */
    val subjects: Int,
    /** True when the run looked at as many records as one run may. Run it again for more. */
    val isBatchFull: Boolean,
)

/**
 * Removes what is tracked about records nothing needs any more: their fields, labels, fingerprints, links, row
 * maps, and subject lists. A subject that no remaining record is about goes with them, with its values and its
 * encrypted reference. Nothing else ever removes a stored reference.
 *
 * A record is removed when its keep time has passed, no entry about it still has its detail, and no remaining
 * record was made from it. Run `AuditPruner` with `DataAuditIndex.forget` first: until an entry's payload is
 * removed, its records stay.
 */
class RecordPruner(
    private val stage: AuditStage,
    private val handle: DatabaseHandle,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * Removes at most `DATA_AUDIT_PRUNE_BATCH_RECORDS` records. A `Pruned` entry naming [actor] and how much is
     * removed is held before anything is removed.
     *
     * A record that others were made from goes in a later run than they do, so a chain of records takes one run
     * for each step.
     *
     * While it removes subjects, a run stops data with subjects from being brought in and searches from reading
     * subjects. That lasts for one transaction.
     */
    fun prune(actor: ResourceRef): RecordPruneResult {
        val now = clock.instant()
        val limit = batchRecords()
        val candidates = handle.independentTransaction(cache = false) { findUnused(now, limit) }
        if (candidates.isEmpty()) {
            return RecordPruneResult(0, 0, isBatchFull = false)
        }

        // Read before the subjects are locked, so the lock is held only while reading what was added since.
        val numbers = handle.independentTransaction(cache = false) { subjectNumbers(candidates) }
        val before = handle.independentTransaction(cache = false) {
            RecordSubjects.findUsed(numbers, skipping = candidates.toSet())
        }
        val removed = handle.independentTransaction(cache = false) {
            remove(actor, candidates, before, hasSubjects = numbers.isNotEmpty(), now)
        }
        return RecordPruneResult(removed.records, removed.subjects, isBatchFull = candidates.size == limit)
    }

    private fun remove(
        actor: ResourceRef,
        candidates: List<UUID>,
        before: SubjectUse,
        hasSubjects: Boolean,
        now: Instant,
    ): RecordPruneResult {
        // Taken first, so this transaction never waits for the lock while it holds another. With it held, no
        // record can be given a subject this run is about to remove: bringing data in reads the subjects first.
        if (hasSubjects) {
            TransactionManager.current().exec("LOCK TABLE ${SubjectDictionary.tableName} IN ACCESS EXCLUSIVE MODE")
        }

        // An operation on one of these records now waits, and then finds the record gone. One that got in
        // first has moved the record's keep time, and the record is left out here.
        val isExpired = (DataRecord.id inList candidates) and (DataRecord.keepUntil less now)
        val held = DataRecord.select(DataRecord.id).where { isExpired }.forUpdate().map { it[DataRecord.id] }

        // A new statement, so it sees an entry or a link that was committed while the rows were being locked.
        val removable = findUnused(now, held.size, among = held)
        if (removable.isEmpty()) {
            return RecordPruneResult(0, 0, isBatchFull = false)
        }

        val numbers = subjectNumbers(removable) - before.used
        val since = RecordSubjects.findUsed(numbers, skipping = removable.toSet() + before.readRecordIds)
        val unused = numbers - since.used

        stage.hold(pruned(actor, removable.size, unused.size, now), StagedState.CONFIRMED)
        DataFingerprints.deleteWhere { DataFingerprints.recordId inList removable }
        RemovedValues.deleteWhere { RemovedValues.recordId inList removable }
        RecordSubjects.deleteWhere { RecordSubjects.recordId inList removable }
        RecordLinks.deleteWhere { RecordLinks.outputRecordId inList removable }
        DataRecord.deleteWhere { DataRecord.id inList removable }
        for (chunk in unused.chunked(LOOKUP_CHUNK)) {
            SubjectValues.deleteWhere { SubjectValues.subjectNumber inList chunk }
            SubjectDictionary.deleteWhere { SubjectDictionary.number inList chunk }
        }
        return RecordPruneResult(removable.size, unused.size, isBatchFull = false)
    }

    /**
     * The records whose keep time has passed, that no entry with its detail names, and that no other record was
     * made from. Oldest keep time first.
     */
    private fun findUnused(now: Instant, limit: Int, among: List<UUID>? = null): List<UUID> {
        if (among != null && among.isEmpty()) {
            return emptyList()
        }
        var condition: Op<Boolean> = (DataRecord.keepUntil less now) and isUnused()
        if (among != null) {
            condition = condition and (DataRecord.id inList among)
        }
        val rows = DataRecord.select(DataRecord.id)
            .where { condition }
            .orderBy(DataRecord.keepUntil, SortOrder.ASC)
            .limit(limit)
        return rows.map { it[DataRecord.id] }
    }

    private fun isUnused(): Op<Boolean> {
        val entries = DataEntrySubjects.select(DataEntrySubjects.entryId)
            .where { DataEntrySubjects.recordId eq DataRecord.id }
        val links = RecordLinks.select(RecordLinks.outputRecordId)
            .where { RecordLinks.inputRecordId eq DataRecord.id }
        val madeFromField = (DataLineage.inputRecordId eq DataRecord.id) and
            (DataLineage.outputRecordId neq DataRecord.id)
        val lineage = DataLineage.select(DataLineage.id).where { madeFromField }
        val receivedByStep = (DataStepInput.inputRecordId eq DataRecord.id) and
            (DataStepInput.outputRecordId neq DataRecord.id)
        val steps = DataStepInput.select(DataStepInput.id).where { receivedByStep }
        return notExists(entries) and notExists(links) and notExists(lineage) and notExists(steps)
    }

    private fun subjectNumbers(recordIds: List<UUID>): Set<Long> {
        val numbers = mutableSetOf<Long>()
        for (list in RecordSubjects.findLists(recordIds).values) {
            numbers.addAll(list.filterNotNull())
        }
        return numbers
    }

    private fun pruned(actor: ResourceRef, records: Int, subjects: Int, now: Instant): AuditEntry {
        val payload = mapOf("records" to records, "subjects" to subjects, "before" to now.toEpochMilli())
        return AuditEntry(
            entryId = uuidV7(),
            chain = DataAudit.CHAIN,
            eventType = EventType.PRUNED,
            action = ACTION,
            actor = actor,
            decision = AuditDecision.ALLOWED,
            occurredAt = now,
            payload = JsonObject(payload),
        )
    }

    companion object {
        const val ACTION = "prune.records"

        private val batchRecords = Ack.int(
            "DATA_AUDIT_PRUNE_BATCH_RECORDS",
            500,
            min = 1,
            max = LOOKUP_CHUNK,
            description = "Most records one run removes from what the data audit tracks.",
        )
    }
}
