package org.tekfive.chalk.audit.data

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditResources
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.Gap
import org.tekfive.chalk.audit.MissedEntries
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.jetbrains.exposed.v1.core.eq
import org.slf4j.LoggerFactory
import org.tekfive.ack.Ack
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import org.tekfive.keep.db.DatabaseHandle
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Records where sensitive data came from, who saw it, how it changed, and where it went, without storing any of
 * it.
 *
 * Every method holds an entry in the stage before it returns, so the entry exists before the caller acts on the
 * data. What happens when the entry cannot be held depends on the sensitivity level of the data touched: the
 * operation is refused with [AuditUnavailableException], or it goes on and a gap marker is recorded once the stage
 * can be reached again.
 *
 * Tracking rows are written in their own transactions. They describe what happened to the data, and that stays
 * true when the caller's transaction later rolls back.
 */
class DataAudit(
    private val stage: AuditStage,
    private val handle: DatabaseHandle,
    private val fingerprinter: Fingerprinter,
    /** Encrypts the subject references kept in the audit history. */
    references: ReferenceCipher,
    /** Supplies the current policy. Called once per operation, so the caller decides caching. */
    private val policy: () -> SensitivityPolicy,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val tracking = RecordTracking(fingerprinter, references)
    private val missed = MissedEntries()

    /**
     * Registers data entering the system from [source]. [values] maps paths to values and is used only to
     * fingerprint values of searchable data types; nothing from it is stored.
     *
     * [stepInputs] is for data that came out of a step whose work cannot be followed field by field, such as a
     * language model's answer. It names what the step had received. The new record is then marked as output of a
     * step that received those fields, with no claim that it holds them.
     *
     * [subject] says which path holds the reference to what the data is about. See [bringInBatch].
     *
     * [found] makes the record searchable by values inside its text, such as a Social Security number in a
     * note. See [foundValues].
     */
    fun bringIn(
        actor: ResourceRef,
        source: ResourceRef,
        classified: ClassifiedData,
        values: Map<String, String>,
        context: ResourceRef? = null,
        stepInputs: List<DataSubject> = emptyList(),
        subject: SubjectDefinition? = null,
        found: FoundValues? = null,
    ): DataRecord {
        val rowValues = values.mapValues { listOf<String?>(it.value) }
        return bringInRows(actor, source, classified, 1, rowValues, context, stepInputs, subject, found)
    }

    /**
     * A collector for the values a classifier finds inside longer text. Give it to the classifier while the
     * content is examined, then to [bringIn], [changeValue], or [derive]. The record can then be found by a
     * search for one of those values. Without one, a search finds a value only where it is the whole value of a
     * field.
     *
     * - Only a value a pattern found is collected, and only of a data type that is searchable. A value the
     *   classifier missed cannot be searched for, so a search with no result does not prove a text never held
     *   the value.
     * - A record of several rows takes none. A table is searched by the whole values of its cells.
     * - At most `DATA_AUDIT_FOUND_VALUES_MAX` values are collected. [FoundValues.passedOver] counts the rest.
     */
    fun foundValues(): FoundValues {
        val searchable = handle.independentTransaction { DataType.findWhere(DataType.searchable eq true) }
        return FoundValues(fingerprinter, searchable.associateBy { it.id }, foundValuesMax())
    }

    /**
     * Registers [rowCount] rows of one shape entering the system from [source] as one record with one entry.
     * A large load is brought in as a series of these, so its history grows with the number of batches and not
     * with the number of rows.
     *
     * [classified] states what each path holds, once for every row. A path that holds a data type in only some
     * rows is stated for all of them. [values] gives, for a path, the value of every row in order, with null
     * where a row has none. It is used only to fingerprint values of searchable data types, each with its row;
     * nothing from it is stored, except a subject reference.
     *
     * [subject] says which path holds the reference to what each row is about, such as a medical record number.
     * Each row is then tied to its subject. The reference is kept encrypted, once for each subject, and the
     * searchable values of the row are kept with the subject, once each, in place of a fingerprint for every row.
     * A row with no reference is brought in with no subject, unless the definition requires one.
     *
     * @throws IllegalArgumentException when [rowCount] is not between 1 and `DATA_AUDIT_BATCH_MAX_ROWS`, a path
     * of [values] does not have one value for each row, or the path [subject] names has no data type marked as
     * usable for a subject reference.
     * @throws SubjectMissingException when a row has no reference and [subject] requires one. Nothing is brought
     * in and no entry is written.
     */
    fun bringInBatch(
        actor: ResourceRef,
        source: ResourceRef,
        classified: ClassifiedData,
        rowCount: Int,
        values: Map<String, List<String?>>,
        context: ResourceRef? = null,
        stepInputs: List<DataSubject> = emptyList(),
        subject: SubjectDefinition? = null,
    ): DataRecord {
        return bringInRows(actor, source, classified, rowCount, values, context, stepInputs, subject, null)
    }

    private fun bringInRows(
        actor: ResourceRef,
        source: ResourceRef,
        classified: ClassifiedData,
        rowCount: Int,
        values: Map<String, List<String?>>,
        context: ResourceRef?,
        stepInputs: List<DataSubject>,
        subject: SubjectDefinition?,
        found: FoundValues?,
    ): DataRecord {
        require(rowCount in 1..batchMaxRows()) { "A record has between 1 and ${batchMaxRows()} rows." }
        require(values.values.all { it.size == rowCount }) { "Every path needs one value for each row." }

        val current = policy()
        val now = clock.instant()
        var received: TouchedData? = null
        val stored = handle.independentTransaction {
            val stored = tracking.store(source, classified, rowCount, values, now, subject, found)
            if (stepInputs.isNotEmpty()) {
                val inputs = tracking.resolve(stepInputs, current, now)
                tracking.addStepInputs(stored.record.id, inputs.subjects)
                received = inputs
            }
            stored
        }
        val record = stored.record

        val details = mutableMapOf<String, Any?>(
            "source" to DataAuditPayload.ref(source),
            "classification" to DataAuditPayload.classification(classified),
            DataAuditPayload.ROW_COUNT to rowCount,
        )
        val inputs = received
        if (inputs != null) {
            details["stepInputs"] = DataAuditPayload.subjectItems(inputs.subjects, inputs.wholeRecordIds)
        }
        if (subject != null && stored.subjects != null) {
            details[DataAuditPayload.SUBJECT_REFERENCE] = DataAuditPayload.subjectReference(subject, stored.subjects)
        }
        val touched = touched(listOf(DataSubject(record.id)), current)
        hold(entry(EventType.ENTERED, ACTION_ENTER, actor, touched, current, details, context = context), touched)
        return record
    }

    /**
     * Records that [holder] received data already in the system. As with every operation that takes subjects, a
     * subject that names rows covers those rows only, and one that names none covers every row of its record.
     */
    fun acquire(actor: ResourceRef, holder: ResourceRef, subjects: List<DataSubject>, context: ResourceRef? = null) {
        val current = policy()
        val touched = touched(subjects, current)
        val entry = entry(EventType.ACQUIRED, "acquire", actor, touched, current, target = holder, context = context)
        hold(entry, touched)
    }

    /** Records that [holder] no longer has the data. A subject with no paths releases everything of that record. */
    fun release(actor: ResourceRef, holder: ResourceRef, subjects: List<DataSubject>, context: ResourceRef? = null) {
        val current = policy()
        val touched = touched(subjects, current)
        val entry = entry(EventType.RELEASED, "release", actor, touched, current, target = holder, context = context)
        hold(entry, touched)
    }

    /**
     * Records that [actor] saw the data, or with [decision] denied, that they tried to and were refused.
     * [reasonCode] says why an attempt was refused.
     */
    fun access(
        actor: ResourceRef,
        subjects: List<DataSubject>,
        context: ResourceRef? = null,
        decision: AuditDecision = AuditDecision.ALLOWED,
        reasonCode: String? = null,
    ) {
        val current = policy()
        val touched = touched(subjects, current)
        val entry = entry(
            EventType.ACCESSED,
            "access",
            actor,
            touched,
            current,
            context = context,
            decision = decision,
            reasonCode = reasonCode,
        )
        hold(entry, touched)
    }

    /**
     * Records that values were put in fields of a record that had none there: a field that was empty when the
     * record was brought in, or one whose value had been removed. [classified] says what each added field is, and
     * [values] is used only to fingerprint searchable ones; nothing from it is stored.
     *
     * A field that already has a value is left as it is and gets no fingerprint. Use [changeValue] for it.
     *
     * [found] holds the values a classifier found inside the text of the added fields. See [foundValues].
     *
     * @throws IllegalArgumentException when [classified] states no field, or there is no such record, or it has
     * several rows.
     */
    fun addValues(
        actor: ResourceRef,
        recordId: UUID,
        classified: ClassifiedData,
        values: Map<String, String>,
        context: ResourceRef? = null,
        found: FoundValues? = null,
    ) {
        require(classified.fields.isNotEmpty()) { "Adding values needs at least one field." }

        val current = policy()
        val now = clock.instant()
        handle.independentTransaction { tracking.addValues(recordId, classified, values, now, found) }

        val touched = touched(listOf(DataSubject(recordId, classified.paths)), current)
        val details = mapOf("classification" to DataAuditPayload.classification(classified))
        hold(entry(EventType.VALUE_ADDED, "add-value", actor, touched, current, details, context = context), touched)
    }

    /**
     * Records that the value at [field] was replaced. Pass [newValue] so a searchable field can be found by it;
     * nothing from it is stored. The old value's fingerprint is kept with an end time, so a search by the old value
     * still finds the record.
     *
     * [row] says which row changed. A record of several rows needs it, because a path alone does not say.
     *
     * [found] holds the values a classifier found inside [newValue], so the record can be searched by them. The
     * values found inside the old value end with it.
     *
     * @throws IllegalArgumentException when the record has no value at that path in that row, has several rows
     * and no [row] is given, or has no such row.
     */
    fun changeValue(
        actor: ResourceRef,
        field: FieldRef,
        newValue: String? = null,
        context: ResourceRef? = null,
        row: Int? = null,
        found: FoundValues? = null,
    ) {
        val current = policy()
        val rows = row?.let { RowSet.of(it) }
        val touched = touchedField(field, current, rows, needsRow = row == null)
        hold(entry(EventType.VALUE_CHANGED, "change-value", actor, touched, current, context = context), touched)

        val now = clock.instant()
        handle.independentTransaction { tracking.replaceValue(field, row ?: 0, newValue, now, found) }
    }

    /**
     * Records that the value at [field] was taken out of its record: out of [rows], or out of every row when
     * none are given. The field stays in the history, and its fingerprints keep leading to the record, but later
     * operations on the record no longer include it for the rows that lost it.
     *
     * @throws IllegalArgumentException when the record has no value at that path, or in none of [rows].
     */
    fun removeValue(actor: ResourceRef, field: FieldRef, context: ResourceRef? = null, rows: RowSet? = null) {
        val current = policy()
        val touched = touchedField(field, current, rows)
        hold(entry(EventType.VALUE_REMOVED, "remove-value", actor, touched, current, context = context), touched)

        val now = clock.instant()
        handle.independentTransaction { tracking.removeValue(field, rows, now) }
    }

    /** Puts a label on a record and records who did it. The label counts toward the record's level from then on. */
    fun applyLabel(actor: ResourceRef, recordId: UUID, labelId: UUID, context: ResourceRef? = null) {
        val current = policy()
        val subjects = listOf(DataSubject(recordId))

        // Applied before the entry is built, so the entry is held at the level the label gives the record. The
        // first read refuses an unknown record before anything is written.
        val now = clock.instant()
        val touched = handle.independentTransaction {
            tracking.resolve(subjects, current, now)
            tracking.addLabels(recordId, setOf(labelId))
            tracking.resolve(subjects, current, now)
        }
        val details = mapOf("labelId" to labelId.toString())
        val entry = entry(EventType.LABEL_APPLIED, "apply-label", actor, touched, current, details, context = context)
        hold(entry, touched)
    }

    /**
     * Takes a label off a record and records who did it. Entries written while the record carried the label keep
     * saying so.
     *
     * @throws IllegalArgumentException when the record does not carry the label.
     */
    fun removeLabel(actor: ResourceRef, recordId: UUID, labelId: UUID, context: ResourceRef? = null) {
        val current = policy()
        val now = clock.instant()
        val touched = handle.independentTransaction {
            require(tracking.hasLabel(recordId, labelId)) { "The record does not carry that label." }
            tracking.resolve(listOf(DataSubject(recordId)), current, now)
        }
        val details = mapOf("labelId" to labelId.toString())
        val entry = entry(EventType.LABEL_REMOVED, "remove-label", actor, touched, current, details, context = context)
        hold(entry, touched)

        handle.independentTransaction { tracking.removeLabel(recordId, labelId) }
    }

    /**
     * Records that fields were made from other fields under [scope], and stores the links between them.
     * [outputs] says what each new field is, and [values] is used only to fingerprint searchable ones.
     *
     * With [into] the new fields are added to that record. Without it they go in a new record whose source is
     * [scope], which is how a copy made without some fields stays linked to the record it came from. Returns the
     * record that holds the outputs.
     *
     * The output is one row. Made from a record of one row, it is linked to that row. Made from a record of
     * several rows, it is linked to the record with no claim about which rows. Use [deriveBatch] to say which.
     *
     * [found] holds the values a classifier found inside the text of the new fields. See [foundValues].
     *
     * @throws IllegalArgumentException when a link's output has no data type in [outputs], or [into] names a
     * record of several rows.
     */
    fun derive(
        actor: ResourceRef,
        scope: ResourceRef,
        edges: List<LineageEdge>,
        outputs: ClassifiedData,
        into: UUID? = null,
        values: Map<String, String> = emptyMap(),
        found: FoundValues? = null,
    ): DataRecord {
        val rowValues = values.mapValues { listOf<String?>(it.value) }
        return deriveRows(actor, scope, edges, outputs, into, 1, null, rowValues, found)
    }

    /**
     * Records that the fields of [rowCount] rows were made from other fields under [scope]. It is [derive] for a
     * step that works on many rows at once.
     *
     * [rows] says, for each record the outputs were made from, how the output rows line up with its rows. With
     * a map that names rows, a row of the output leads back to the exact rows it came from, and a row dropped by
     * a filter is known not to be in the output. With [RowMap.Combined] every row of the input counts as a
     * possible source of every output row.
     *
     * With [into] the new fields are added to that record, which must have [rowCount] rows. Fields made from
     * the record's own fields need no row map. [values] gives, for a path, the value of every output row in
     * order, and is used only to fingerprint searchable ones. Give it only for values the step made: a value
     * copied through is found by its fingerprint where it entered.
     *
     * @throws IllegalArgumentException when [rowCount] is not between 1 and `DATA_AUDIT_BATCH_MAX_ROWS`, a path
     * of [values] does not have one value for each row, a record the outputs were made from has no row map, or
     * a row map does not fit the rows of the two records. Nothing is stored and no entry is written.
     */
    fun deriveBatch(
        actor: ResourceRef,
        scope: ResourceRef,
        edges: List<LineageEdge>,
        outputs: ClassifiedData,
        rowCount: Int,
        rows: Map<UUID, RowMap>,
        into: UUID? = null,
        values: Map<String, List<String?>> = emptyMap(),
    ): DataRecord {
        require(rowCount in 1..batchMaxRows()) { "A record has between 1 and ${batchMaxRows()} rows." }
        require(values.values.all { it.size == rowCount }) { "Every path needs one value for each row." }
        return deriveRows(actor, scope, edges, outputs, into, rowCount, rows, values, null)
    }

    private fun deriveRows(
        actor: ResourceRef,
        scope: ResourceRef,
        edges: List<LineageEdge>,
        outputs: ClassifiedData,
        into: UUID?,
        rowCount: Int,
        rows: Map<UUID, RowMap>?,
        values: Map<String, List<String?>>,
        found: FoundValues?,
    ): DataRecord {
        require(edges.isNotEmpty()) { "A derivation needs at least one link." }
        require(edges.all { it.outputPath in outputs.paths }) { "Every derived field needs a data type." }

        val current = policy()
        val now = clock.instant()
        val derived = handle.independentTransaction {
            tracking.storeDerived(scope, edges, outputs, into, rowCount, rows, values, now, found)
        }
        val record = derived.record

        val outputPaths = edges.map { it.outputPath }.toSet()
        val paths = mutableMapOf(record.id to outputPaths.toMutableSet())
        for (edge in edges) {
            paths.getOrPut(edge.input.recordId) { mutableSetOf() }.add(edge.input.path)
        }
        val touched = touched(paths.map { DataSubject(it.key, it.value) }, current)

        val details = mapOf(
            DataAuditPayload.OUTPUTS to DataAuditPayload.subjectItems(listOf(DataSubject(record.id, outputPaths))),
            "edges" to DataAuditPayload.edges(record.id, edges),
            "classification" to DataAuditPayload.classification(outputs),
            DataAuditPayload.ROW_COUNT to rowCount,
            DataAuditPayload.LINKS to DataAuditPayload.links(derived.links),
        )
        hold(entry(EventType.DERIVED, "derive", actor, touched, current, details, context = scope), touched)
        return record
    }

    /**
     * Records the intent to send data to [counterparty], runs [send] with a permit, then records how it ended.
     * [send] is not run when the intent cannot be held and the data's level does not allow that.
     *
     * The level is that of the fields being sent, not of everything their records hold. A counterparty whose
     * rating is below that level, or that has no rating, is refused: the attempt is recorded as denied and
     * [send] is not run.
     *
     * The entries stay when the caller's transaction later rolls back, because the data did leave.
     *
     * @throws DisclosureDeniedException when the counterparty may not receive the data.
     */
    fun <T> disclose(
        actor: ResourceRef,
        counterparty: ResourceRef,
        subjects: List<DataSubject>,
        context: ResourceRef? = null,
        send: (DisclosurePermit) -> T,
    ): T {
        val current = policy()
        val touched = touched(subjects, current)
        if (!current.mayReceive(counterparty, touched.level)) {
            deny(actor, counterparty, touched, current, context)
        }

        val intent = entry(
            EventType.DISCLOSED,
            ACTION_INTENT,
            actor,
            touched,
            current,
            context = context,
            counterparty = counterparty,
        )
        val permit = DisclosurePermit(intent.entryId, isRecorded = hold(intent, touched))
        val outcome = mapOf(DataAuditPayload.INTENT_ENTRY_ID to intent.entryId.toString())

        val result = try {
            send(permit)
        } catch (failure: Exception) {
            holdOutcome(
                entry(
                    EventType.DISCLOSED,
                    ACTION_FAILED,
                    actor,
                    touched,
                    current,
                    outcome,
                    context = context,
                    counterparty = counterparty,
                    reasonCode = failure.javaClass.simpleName,
                ),
            )
            throw failure
        }

        holdOutcome(
            entry(
                EventType.DISCLOSED,
                ACTION_DELIVERED,
                actor,
                touched,
                current,
                outcome,
                context = context,
                counterparty = counterparty,
            ),
        )
        return result
    }

    private fun deny(
        actor: ResourceRef,
        counterparty: ResourceRef,
        touched: TouchedData,
        current: SensitivityPolicy,
        context: ResourceRef?,
    ): Nothing {
        val reasonCode = if (current.isRated(counterparty)) {
            REASON_RATING
        } else {
            REASON_UNRATED
        }
        val denied = entry(
            EventType.DISCLOSED,
            ACTION_DENIED,
            actor,
            touched,
            current,
            context = context,
            counterparty = counterparty,
            decision = AuditDecision.DENIED,
            reasonCode = reasonCode,
        )

        // The send is refused either way, so a denial that cannot be held is counted instead of thrown.
        holdOutcome(denied)
        throw DisclosureDeniedException(reasonCode)
    }

    private fun touched(subjects: List<DataSubject>, current: SensitivityPolicy): TouchedData {
        val now = clock.instant()
        return handle.independentTransaction { tracking.resolve(subjects, current, now) }
    }

    private fun touchedField(
        field: FieldRef,
        current: SensitivityPolicy,
        rows: RowSet?,
        needsRow: Boolean = false,
    ): TouchedData {
        val now = clock.instant()
        return handle.independentTransaction {
            require(tracking.hasValue(field, rows)) { "The record has no value at that path." }
            require(!needsRow || !tracking.hasSeveralRows(field.recordId)) {
                "A record of several rows needs a row to change."
            }
            tracking.resolve(listOf(DataSubject(field.recordId, setOf(field.path), rows)), current, now)
        }
    }

    private fun entry(
        eventType: EventType,
        action: String,
        actor: ResourceRef,
        touched: TouchedData,
        current: SensitivityPolicy,
        details: Map<String, Any?> = emptyMap(),
        target: ResourceRef? = null,
        context: ResourceRef? = null,
        counterparty: ResourceRef? = null,
        decision: AuditDecision = AuditDecision.ALLOWED,
        reasonCode: String? = null,
    ): AuditEntry {
        val content = details.toMutableMap()
        content[DataAuditPayload.SUBJECTS] = DataAuditPayload.subjectItems(touched.subjects, touched.wholeRecordIds)
        content["levelId"] = touched.level.id.toString()
        content["labelIds"] = touched.labelIds.map { it.toString() }.sorted()
        val occurredAt = clock.instant()
        val retentionDays = touched.level.retentionDays
        val retainUntil = retentionDays?.let { occurredAt.plus(Duration.ofDays(it.toLong())) }
        return AuditEntry(
            entryId = uuidV7(),
            chain = CHAIN,
            eventType = eventType,
            action = action,
            actor = actor,
            decision = decision,
            occurredAt = occurredAt,
            context = context,
            target = target,
            counterparty = counterparty,
            reasonCode = reasonCode,
            policyVersion = current.version,
            failureMode = touched.level.failureMode,
            retainUntil = retainUntil,
            payload = JsonObject(content),
        )
    }

    /** Returns whether the entry was held. Throws when it was not and the level does not allow going on. */
    private fun hold(entry: AuditEntry, touched: TouchedData): Boolean {
        try {
            holdWithGap(entry)
            return true
        } catch (failure: Exception) {
            if (touched.level.failureMode == AuditFailureMode.BLOCK) {
                throw AuditUnavailableException(REFUSED, failure)
            }
            missed.add(entry)
            log.error("Audit entry {} ({}) could not be held. The operation went on.", entry.entryId, entry.action)
            log.error("Cause of the missing audit entry {}.", entry.entryId, failure)
            return false
        }
    }

    // The data has already been sent or the attempt has already ended, so a missing entry cannot stop anything.
    // The intent entry still shows that the disclosure was started.
    private fun holdOutcome(entry: AuditEntry) {
        try {
            holdWithGap(entry)
        } catch (failure: Exception) {
            missed.add(entry)
            log.error("Audit entry {} ({}) could not be held.", entry.entryId, entry.action, failure)
        }
    }

    // A gap is reported together with the next entry that can be held.
    private fun holdWithGap(entry: AuditEntry) {
        val gap = missed.take()
        if (gap != null) {
            try {
                stage.hold(gap.toEntry(CHAIN, clock.instant()), StagedState.CONFIRMED)
            } catch (failure: Exception) {
                missed.add(gap)
                throw failure
            }
        }
        stage.hold(entry, StagedState.CONFIRMED)
    }

    companion object {
        /** The chain every data audit entry belongs to. */
        const val CHAIN = "data"

        const val ACTION_ENTER = "enter"
        const val ACTION_INTENT = "disclose.intent"
        const val ACTION_DELIVERED = "disclose.delivered"
        const val ACTION_FAILED = "disclose.failed"
        const val ACTION_DENIED = "disclose.denied"

        /** The counterparty's rating is below the level of the data. */
        const val REASON_RATING = "counterparty-rating"

        /** The counterparty has no rating. */
        const val REASON_UNRATED = "counterparty-unrated"

        private const val REFUSED = "The audit entry could not be held, so the operation was refused."

        private val batchMaxRows = Ack.int(
            "DATA_AUDIT_BATCH_MAX_ROWS",
            100_000,
            min = 1,
            description = "Most rows one data audit record may stand for.",
        )

        private val foundValuesMax = Ack.int(
            "DATA_AUDIT_FOUND_VALUES_MAX",
            1_000,
            min = 1,
            description = "Most values found inside the text of one record that are kept for search by value.",
        )

        private val log = LoggerFactory.getLogger(DataAudit::class.java)
    }
}
