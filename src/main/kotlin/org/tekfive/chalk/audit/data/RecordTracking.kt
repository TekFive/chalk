package org.tekfive.chalk.audit.data

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.tekfive.ack.Ack
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The fields an operation touched, with their paths spelled out, and how they must be handled together. */
internal class TouchedData(
    val subjects: List<DataSubject>,
    /** The records the caller named without paths. */
    val wholeRecordIds: Set<UUID>,
    val level: SensitivityLevel,
    /** The labels the touched records carried at that moment. */
    val labelIds: Set<UUID>,
)

/** A record just brought in, and the subjects of its rows when its entry point named where to find them. */
internal class StoredData(
    val record: DataRecord,
    val subjects: AssignedSubjects?,
)

/** The record the outputs of a derivation went in, and its links to the other records it was made from. */
internal class DerivedData(
    val record: DataRecord,
    val links: List<StoredLink>,
)

/** Reads and writes the tracking tables for the data audit. Every method must be called inside a transaction. */
internal class RecordTracking(
    private val fingerprinter: Fingerprinter,
    cipher: ReferenceCipher,
) {
    private val subjects = SubjectTracking(fingerprinter, cipher)

    /**
     * [values] gives, for a path, the value of every row in order. With a [definition] each row is tied to its
     * subject, and nothing is stored when a row lacks a subject the definition requires.
     */
    fun store(
        source: ResourceRef,
        classified: ClassifiedData,
        rowCount: Int,
        values: Map<String, List<String?>>,
        at: Instant,
        definition: SubjectDefinition? = null,
        found: FoundValues? = null,
    ): StoredData {
        val assigned = if (definition == null) {
            null
        } else {
            subjects.resolve(definition, classified, values, at)
        }

        val created = DataRecord(source.typeId, source.id, classified.isComplete, at, rowCount, keepUntil(at, 0))
        val record = DataRecord.create(created)
        if (definition != null && assigned != null) {
            RecordSubjects.store(record.id, definition, assigned.numbers)
        }
        addFields(record, classified, values, at, assigned?.numbers, found)
        return StoredData(record, assigned)
    }

    /**
     * Adds the statements of [classified] to [record]. A field stated again is left as it is, and one whose value
     * had been removed is treated as present again. Only a field added here gets fingerprints.
     *
     * [values] gives, for a path, the value of every row of the record in order. [subjectNumbers] gives the
     * subject of every row, when the record has subjects. A searchable value of a row with a subject is stored
     * with the subject, once. A row without one gets a fingerprint of its own.
     *
     * [found] holds the values a classifier found inside the text of the added fields. Each gets a fingerprint
     * of its own at its path, whether or not the row has a subject.
     */
    fun addFields(
        record: DataRecord,
        classified: ClassifiedData,
        values: Map<String, List<String?>>,
        at: Instant,
        subjectNumbers: List<Long?>? = null,
        found: FoundValues? = null,
    ) {
        require(values.values.all { it.size == record.rowCount }) { "Every path needs one value for each row." }
        require(found == null || record.rowCount == 1) { "Values found inside text need a record of one row." }

        val existing = mutableMapOf<Pair<String, UUID>, DataRecordField>()
        for (field in DataRecordField.findWhere(DataRecordField.recordId eq record.id)) {
            existing[field.path to field.dataTypeId] = field
        }

        val added = mutableSetOf<Pair<String, UUID>>()
        for (field in classified.fields) {
            val key = field.path to field.dataTypeId
            val stored = existing[key]
            if (stored == null) {
                if (added.add(key)) {
                    DataRecordField.create(DataRecordField(record.id, field.path, field.dataTypeId))
                }
            } else if (stored.removedAt != null && added.add(key)) {
                stored.removedAt = null
                DataRecordField.update(stored)
                RemovedValues.forget(FieldRef(record.id, field.path))
            }
        }
        addLabels(record.id, classified.labelIds)

        val dataTypes = DataType.findByIds(classified.dataTypeIds.toList()).associateBy { it.id }
        val placed = mutableListOf<PlacedFingerprint>()
        for ((path, dataTypeId) in added) {
            val dataType = checkNotNull(dataTypes[dataTypeId]) { "Data type $dataTypeId is not defined." }
            val rows = values[path].orEmpty()
            placed.addAll(fingerprints(path, dataType, rows, subjectNumbers, at))
            if (found != null) {
                placed.addAll(found.placed(path, 0, dataType, rows.firstOrNull()))
            }
        }
        if (placed.isNotEmpty()) {
            DataFingerprints.addAll(record.id, placed, at)
        }
    }

    /**
     * Adds the fields of [classified] to the record of one row [recordId], with the one value [values] gives for
     * each path. The record is marked as not fully classified when [classified] is not.
     */
    fun addValues(
        recordId: UUID,
        classified: ClassifiedData,
        values: Map<String, String>,
        at: Instant,
        found: FoundValues?,
    ) {
        val stored = DataRecord.findById(recordId)
        val record = requireNotNull(stored) { "There is no record to add the values to." }
        require(!record.hasSeveralRows) { "Values are added to a record of one row." }

        val rowValues = values.mapValues { listOf<String?>(it.value) }
        addFields(record, classified, rowValues, at, RecordSubjects.find(recordId), found)
        if (record.complete && !classified.isComplete) {
            record.complete = false
            DataRecord.update(record)
        }
    }

    /**
     * Stores the values of rows that have a subject with their subjects, and returns a fingerprint for each of
     * the other rows. A row with no value, or one with no standard form, gets neither.
     */
    private fun fingerprints(
        path: String,
        dataType: DataType,
        rows: List<String?>,
        subjectNumbers: List<Long?>?,
        at: Instant,
    ): List<PlacedFingerprint> {
        if (!dataType.searchable) {
            return emptyList()
        }
        if (subjectNumbers != null) {
            subjects.addValues(dataType, rows, subjectNumbers, at)
        }

        val placed = mutableListOf<PlacedFingerprint>()
        for ((row, value) in rows.withIndex()) {
            if (value == null || subjectNumbers?.get(row) != null) {
                continue
            }
            val fingerprint = fingerprinter.fingerprint(dataType, value) ?:
                continue
            placed.add(PlacedFingerprint(path, row, dataType.id, fingerprint))
        }
        return placed
    }

    fun addLabels(recordId: UUID, labelIds: Set<UUID>) {
        for (labelId in labelIds) {
            DataRecordLabels.insertIgnore {
                it[aId] = recordId
                it[bId] = labelId
            }
        }
    }

    fun removeLabel(recordId: UUID, labelId: UUID) {
        DataRecordLabels.deleteWhere { (aId eq recordId) and (bId eq labelId) }
    }

    fun hasLabel(recordId: UUID, labelId: UUID): Boolean {
        val rows = DataRecordLabels.selectAll().where {
            (DataRecordLabels.aId eq recordId) and (DataRecordLabels.bId eq labelId)
        }
        return !rows.empty()
    }

    /**
     * Works out what [subjects] cover and the level of those fields taken together. A subject whose record is not
     * fully classified, or that names a path its record does not have now, is handled at the strictest level.
     * A field whose value was taken out of every row a subject names is not among what the subject covers.
     *
     * The records are kept for at least as long as an entry written at [at] about them, so what is tracked
     * about a record in use is never pruned.
     *
     * @throws IllegalArgumentException when no subject is given, one names a record or a row that does not
     * exist, or two subjects of one record name different rows.
     */
    fun resolve(subjects: List<DataSubject>, policy: SensitivityPolicy, at: Instant): TouchedData {
        require(subjects.isNotEmpty()) { "A data audit entry needs at least one record." }
        val named = LinkedHashMap<UUID, MutableSet<String>>()
        val wholeRecordIds = mutableSetOf<UUID>()
        val rows = mutableMapOf<UUID, RowSet>()
        for (subject in subjects) {
            // Paths of one record are listed together in the entry, so they must cover the same rows.
            val isFirstOfRecord = subject.recordId !in named
            require(isFirstOfRecord || rows[subject.recordId] == subject.rows) {
                "One operation names one set of rows for a record."
            }
            named.getOrPut(subject.recordId) { mutableSetOf() }.addAll(subject.paths)
            if (subject.paths.isEmpty()) {
                wholeRecordIds.add(subject.recordId)
            }
            if (subject.rows != null) {
                rows[subject.recordId] = subject.rows
            }
        }

        val records = DataRecord.findByIds(named.keys.toList())
        require(records.size == named.size) { "A data audit entry names a record that does not exist." }
        for (record in records) {
            val ofRecord = rows[record.id]
            require(ofRecord == null || (!ofRecord.isEmpty && ofRecord.last < record.rowCount)) {
                "A data audit entry names a row its record does not have."
            }
        }
        var known = records.all { it.complete }

        val removedRows = RemovedValues.findRows(rows.keys)
        val dataTypeIds = mutableSetOf<UUID>()
        val touchedPaths = mutableMapOf<UUID, MutableSet<String>>()
        for (field in liveFields(named.keys)) {
            val isNamed = field.recordId in wholeRecordIds || field.path in named.getValue(field.recordId)
            val removed = removedRows[FieldRef(field.recordId, field.path)]
            val ofRecord = rows[field.recordId]
            val isGone = removed != null && ofRecord != null && removed.containsAll(ofRecord)
            if (isNamed && !isGone) {
                dataTypeIds.add(field.dataTypeId)
                touchedPaths.getOrPut(field.recordId) { mutableSetOf() }.add(field.path)
            }
        }

        val resolved = mutableListOf<DataSubject>()
        for ((recordId, paths) in named) {
            val live = touchedPaths[recordId].orEmpty()
            if (recordId !in wholeRecordIds && paths.any { it !in live }) {
                known = false
            }
            if (recordId in wholeRecordIds) {
                resolved.add(DataSubject(recordId, live, rows[recordId]))
            } else {
                resolved.add(DataSubject(recordId, paths, rows[recordId]))
            }
        }

        val labelIds = labelIds(named.keys)
        val level = if (known) {
            policy.levelFor(dataTypeIds, labelIds)
        } else {
            policy.strictest
        }
        keep(records, level.retentionDays, at)
        return TouchedData(resolved, wholeRecordIds, level, labelIds)
    }

    // Moves the moment the tracking of each record may be removed to after an entry written now at a level with
    // [retentionDays] may lose its detail. With no retention period the entry is kept for good, and so are the
    // records.
    private fun keep(records: List<DataRecord>, retentionDays: Int?, at: Instant) {
        val until = if (retentionDays == null) {
            null
        } else {
            keepUntil(at, retentionDays)
        }
        val moved = mutableListOf<UUID>()
        val expired = mutableListOf<UUID>()
        for (record in records) {
            val current = record.keepUntil
            if (current == null || (until != null && !current.isBefore(until))) {
                continue
            }
            moved.add(record.id)
            if (!current.isAfter(at)) {
                expired.add(record.id)
            }
            record.keepUntil = until
        }
        if (moved.isEmpty()) {
            return
        }

        // The condition is repeated in the statement, so a later time set by another operation is not undone.
        val isEarlier = if (until == null) {
            DataRecord.keepUntil.isNotNull()
        } else {
            DataRecord.keepUntil less until
        }
        DataRecord.update({ (DataRecord.id inList moved) and isEarlier }) { it[DataRecord.keepUntil] = until }

        // A record whose time had passed may have been pruned while this ran. The update waits for a pruning
        // run that holds the record, so the record is either still here now or gone for good.
        if (expired.isNotEmpty()) {
            val left = DataRecord.select(DataRecord.id).where { DataRecord.id inList expired }.count()
            require(left == expired.size.toLong()) { "A data audit entry names a record that does not exist." }
        }
    }

    /**
     * True when the record has a value at [field], in at least one of [rows] when rows are given. A row outside
     * the record counts as having one here: [resolve] refuses it.
     */
    fun hasValue(field: FieldRef, rows: RowSet? = null): Boolean {
        if (liveFieldsAt(field).isEmpty()) {
            return false
        }
        if (rows == null) {
            return true
        }
        val removed = RemovedValues.findRows(listOf(field.recordId))[field] ?:
            return true

        return !removed.containsAll(rows)
    }

    fun hasSeveralRows(recordId: UUID): Boolean {
        return DataRecord.findById(recordId)?.hasSeveralRows == true
    }

    /**
     * Ends the fingerprints of the value at [field] in [row] and fingerprints [newValue] in its place, when one
     * is given.
     *
     * When the row has a subject, the new value is added to the subject's values and the old one stays. Both
     * lead to the subject from then on.
     *
     * [found] holds the values a classifier found inside [newValue]. Those found inside the old value end with it.
     */
    fun replaceValue(field: FieldRef, row: Int, newValue: String?, at: Instant, found: FoundValues? = null) {
        DataFingerprints.end(field, RowSet.of(row), at)
        val subjectNumber = RecordSubjects.find(field.recordId)?.get(row)
        val fields = liveFieldsAt(field)
        val dataTypes = DataType.findByIds(fields.map { it.dataTypeId }).associateBy { it.id }
        val placed = mutableListOf<PlacedFingerprint>()
        for (stored in fields) {
            val dataType = dataTypes[stored.dataTypeId]
            checkNotNull(dataType) { "Data type ${stored.dataTypeId} is not defined." }
            val fingerprint = fingerprintRow(field.path, dataType, row, newValue, subjectNumber, at)
            if (fingerprint != null) {
                placed.add(fingerprint)
            }
            if (found != null) {
                placed.addAll(found.placed(field.path, row, dataType, newValue))
            }
        }
        if (placed.isNotEmpty()) {
            DataFingerprints.addAll(field.recordId, placed, at)
        }
    }

    // Stores the value with the row's subject when it has one, and otherwise returns a fingerprint for the row.
    private fun fingerprintRow(
        path: String,
        dataType: DataType,
        row: Int,
        value: String?,
        subjectNumber: Long?,
        at: Instant,
    ): PlacedFingerprint? {
        if (!dataType.searchable || value == null) {
            return null
        }
        if (subjectNumber != null) {
            subjects.addValues(dataType, listOf(value), listOf(subjectNumber), at)
            return null
        }
        val fingerprint = fingerprinter.fingerprint(dataType, value) ?:
            return null

        return PlacedFingerprint(path, row, dataType.id, fingerprint)
    }

    /**
     * Takes the value at [field] out of [rows], or out of every row when none are given. Once no row has a
     * value, the field itself is ended, as when every row is removed at once.
     */
    fun removeValue(field: FieldRef, rows: RowSet?, at: Instant) {
        var isEveryRow = rows == null
        if (rows == null) {
            DataFingerprints.end(field, at)
        } else {
            DataFingerprints.end(field, rows, at)
            RemovedValues.add(field, rows, at)
            val record = checkNotNull(DataRecord.findById(field.recordId)) { "Record ${field.recordId} is gone." }
            val removed = RemovedValues.findRows(listOf(field.recordId)).getValue(field)
            isEveryRow = removed.containsAll(RowSet.all(record.rowCount))
        }
        if (!isEveryRow) {
            return
        }
        for (stored in liveFieldsAt(field)) {
            stored.removedAt = at
            DataRecordField.update(stored)
        }
    }

    /**
     * Stores the output fields of a derivation, the links to the fields they were made from, and how the rows of
     * the output line up with the rows of each record it was made from. With no [into] the outputs go in a new
     * record of [rowCount] rows whose source is [scope].
     *
     * [rows] gives the row map for each input record. With null, a link between two records of one row is row
     * for row, and any other link says nothing about rows.
     *
     * The output record takes every label of the input records, and is marked as not fully classified when an
     * input record is. A copy of marked data is not handled more loosely than the data it came from.
     */
    fun storeDerived(
        scope: ResourceRef,
        edges: List<LineageEdge>,
        outputs: ClassifiedData,
        into: UUID?,
        rowCount: Int,
        rows: Map<UUID, RowMap>?,
        values: Map<String, List<String?>>,
        at: Instant,
        foundValues: FoundValues? = null,
    ): DerivedData {
        val inputRecordIds = edges.map { it.input.recordId }.toSet()
        val inputRecords = DataRecord.findByIds(inputRecordIds.toList())
        require(inputRecords.size == inputRecordIds.size) { "A derivation names an input record that does not exist." }
        val isComplete = outputs.isComplete && inputRecords.all { it.complete }

        val record = if (into == null) {
            val made = DataRecord(scope.typeId, scope.id, isComplete, at, rowCount, keepUntil(at, 0))
            val created = DataRecord.create(made)
            addFields(created, outputs, values, at, found = foundValues)
            created
        } else {
            val found = DataRecord.findById(into)
            val existing = requireNotNull(found) { "A derivation names an output record that does not exist." }
            // New fields of a record line up with its own rows, so there must be one value for each of them.
            require(existing.rowCount == rowCount) { "Fields added to a record need one value for each of its rows." }
            addFields(existing, outputs, values, at, RecordSubjects.find(existing.id), foundValues)
            if (existing.complete && !isComplete) {
                existing.complete = false
                DataRecord.update(existing)
            }
            existing
        }
        addLabels(record.id, labelIds(inputRecordIds - record.id))
        val links = addLinks(record, inputRecords.filter { it.id != record.id }, rows, at)

        for (edge in edges) {
            DataLineage.create(
                DataLineage(
                    scopeTypeId = scope.typeId,
                    scopeId = scope.id,
                    outputRecordId = record.id,
                    outputPath = edge.outputPath,
                    inputRecordId = edge.input.recordId,
                    inputPath = edge.input.path,
                    transform = edge.transform,
                ),
            )
        }
        return DerivedData(record, links)
    }

    private fun addLinks(
        output: DataRecord,
        inputs: List<DataRecord>,
        rows: Map<UUID, RowMap>?,
        at: Instant,
    ): List<StoredLink> {
        if (rows != null) {
            val inputIds = inputs.map { it.id }.toSet()
            require(rows.keys == inputIds) { "A derivation needs one row map for each other record it was made from." }
        }

        val links = mutableListOf<StoredLink>()
        for (input in inputs) {
            val map = if (rows != null) {
                rows.getValue(input.id)
            } else if (input.hasSeveralRows || output.hasSeveralRows) {
                RowMap.Combined
            } else {
                RowMap.SameRows
            }
            map.check(input.rowCount, output.rowCount)

            val link = StoredLink(output.id, input.id, map.kind, map.pack())
            RecordLinks.add(link, at)
            links.add(link)
        }
        return links
    }

    fun addStepInputs(outputRecordId: UUID, inputs: List<DataSubject>) {
        for (input in inputs) {
            for (path in input.paths) {
                DataStepInput.create(DataStepInput(outputRecordId, input.recordId, path))
            }
        }
    }

    private fun liveFields(recordIds: Collection<UUID>): List<DataRecordField> {
        if (recordIds.isEmpty()) {
            return emptyList()
        }
        return DataRecordField.findWhere(DataRecordField.recordId inList recordIds).filter { it.removedAt == null }
    }

    private fun liveFieldsAt(field: FieldRef): List<DataRecordField> {
        val fields = DataRecordField.findWhere(
            (DataRecordField.recordId eq field.recordId) and (DataRecordField.path eq field.path),
        )
        return fields.filter { it.removedAt == null }
    }

    private fun labelIds(recordIds: Collection<UUID>): Set<UUID> {
        if (recordIds.isEmpty()) {
            return emptySet()
        }
        val labelIds = mutableSetOf<UUID>()
        for (row in DataRecordLabels.selectAll().where { DataRecordLabels.aId inList recordIds }) {
            labelIds.add(row[DataRecordLabels.bId])
        }
        return labelIds
    }

    companion object {
        private val keepExtraDays = Ack.int(
            "DATA_AUDIT_RECORD_KEEP_EXTRA_DAYS",
            2,
            min = 1,
            description = "Days a record's tracking is kept past the retention of the last entry about it.",
        )

        /**
         * When the tracking of a record used at [at] may be removed. It is a whole day, so a record is written
         * at most once a day however often it is used. The extra days cover an entry that waits in the stage.
         */
        fun keepUntil(at: Instant, retentionDays: Int): Instant {
            val days = retentionDays + keepExtraDays() + 1
            return at.truncatedTo(ChronoUnit.DAYS).plus(Duration.ofDays(days.toLong()))
        }
    }
}
