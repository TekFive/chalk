package org.tekfive.chalk.audit.data

import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.resource.ResourceRef
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.tekfive.jfk.JsonObject
import java.time.Instant
import java.util.UUID

/** States that [recordId] is connected to [fromRecordId]. [transforms] names how its fields were made, when known. */
class RecordLink(
    val recordId: UUID,
    val fromRecordId: UUID,
    val kind: RecordLinkKind,
    val transforms: Set<String>,
) {
    /**
     * True when the link says which rows of one record came from which rows of the other. Otherwise every row of
     * [fromRecordId] is only possibly behind any row of [recordId].
     */
    val isCertain: Boolean
        get() = kind.isCertain
}

/** The records connected to some starting records. */
class LinkedRecords(
    val links: List<RecordLink>,
    /** True when more records are connected than the walk was allowed to collect. Those records are left out. */
    val isLimitReached: Boolean,
)

/** What search reads from the tracking tables. Call inside a transaction. */
object TrackedData {
    /**
     * Where a value of [dataTypeId] with one of [candidates] as its fingerprint was held, and when.
     *
     * A row with a subject is found through the subject: every row about a subject that has had the value, in
     * every record that has a field of the data type. Reading those rows takes time that grows with how much data
     * was brought in, because nothing indexes a subject's records.
     */
    fun findValueMatches(dataTypeId: UUID, candidates: List<Fingerprint>): List<FingerprintMatch> {
        return DataFingerprints.findMatches(dataTypeId, candidates) + findSubjectMatches(dataTypeId, candidates)
    }

    /** Every key version a fingerprint of [dataTypeId] was stored under, including versions no longer usable. */
    fun findKeyVersions(dataTypeId: UUID): Set<Int> {
        return DataFingerprints.findKeyVersions(dataTypeId) + SubjectValues.findKeyVersions(dataTypeId)
    }

    /**
     * The digest of the subjects the rows of [recordId] point at now, or null when the record has no subjects.
     * Compare it with [subjectDigest] of the entry that brought the record in: a difference means a row was
     * pointed at another subject after the entry was written.
     */
    fun findSubjectDigest(recordId: UUID): String? {
        return SubjectTracking.digestOf(recordId)
    }

    /** The digest of its rows' subjects that an entry recorded when it brought a record in, or null for none. */
    fun subjectDigest(payload: JsonObject?): String? {
        return DataAuditPayload.subjectDigest(payload)
    }

    private fun findSubjectMatches(dataTypeId: UUID, candidates: List<Fingerprint>): List<FingerprintMatch> {
        val subjectNumbers = SubjectValues.findSubjects(dataTypeId, candidates)
        if (subjectNumbers.isEmpty()) {
            return emptyList()
        }
        val valueCounts = SubjectValues.countValues(subjectNumbers, dataTypeId)
        val rows = RecordSubjects.findRows(subjectNumbers)

        val recordIds = rows.map { it.recordId }.distinct()
        val addedAt = mutableMapOf<UUID, Instant>()
        val fields = mutableMapOf<UUID, MutableList<DataRecordField>>()
        for (chunk in recordIds.chunked(LOOKUP_CHUNK)) {
            for (record in DataRecord.findByIds(chunk)) {
                addedAt[record.id] = record.addedAt
            }
            val ofType = (DataRecordField.recordId inList chunk) and (DataRecordField.dataTypeId eq dataTypeId)
            for (field in DataRecordField.findWhere(ofType)) {
                fields.getOrPut(field.recordId) { mutableListOf() }.add(field)
            }
        }

        val removals = mutableMapOf<FieldRef, MutableList<RemovedValue>>()
        for (chunk in recordIds.chunked(LOOKUP_CHUNK)) {
            for (removal in RemovedValues.find(chunk)) {
                removals.getOrPut(removal.field) { mutableListOf() }.add(removal)
            }
        }

        val matches = mutableListOf<FingerprintMatch>()
        for (row in rows) {
            val isOnlyValue = valueCounts[row.subjectNumber] == 1
            for (field in fields[row.recordId].orEmpty()) {
                val heldFrom = addedAt.getValue(row.recordId)
                val place = FieldRef(row.recordId, field.path)
                val removedFromRow = removals[place].orEmpty().firstOrNull { row.row in it.rows }
                val heldUntil = removedFromRow?.removedAt ?: field.removedAt
                matches.add(FingerprintMatch(place, heldFrom, heldUntil, row.row, isOnlyValue))
            }
        }
        return matches
    }

    fun findRecords(recordIds: Collection<UUID>): List<DataRecord> {
        if (recordIds.isEmpty()) {
            return emptyList()
        }
        return DataRecord.findByIds(recordIds.toList())
    }

    /**
     * The records connected to [recordIds], following links until none are left. A record reached by two routes
     * is listed once for each. The walk holds at most [maxRecords] records, the starting ones included, and says
     * when it had to leave some out.
     */
    fun findLinks(recordIds: Set<UUID>, maxRecords: Int): LinkedRecords {
        val links = LinkedHashMap<Triple<UUID, UUID, RecordLinkKind>, MutableSet<String>>()
        val seen = recordIds.toMutableSet()
        var frontier = recordIds
        var isLimitReached = false

        // Each record joins the frontier once, so a loop of links ends the walk instead of repeating it.
        while (frontier.isNotEmpty()) {
            val next = mutableSetOf<UUID>()
            val transforms = transformsFrom(frontier)
            for (link in RecordLinks.findFrom(frontier)) {
                if (!reach(link.outputRecordId, seen, next, maxRecords)) {
                    isLimitReached = true
                    continue
                }
                val made = transforms[link.outputRecordId to link.inputRecordId].orEmpty()
                val key = Triple(link.outputRecordId, link.inputRecordId, link.kind)
                links.getOrPut(key) { mutableSetOf() }.addAll(made)
            }
            for (input in DataStepInput.findOutputsOf(frontier)) {
                if (!reach(input.outputRecordId, seen, next, maxRecords)) {
                    isLimitReached = true
                    continue
                }
                val key = Triple(input.outputRecordId, input.inputRecordId, RecordLinkKind.STEP_OUTPUT)
                links.getOrPut(key) { mutableSetOf() }
            }
            frontier = next
        }
        return LinkedRecords(
            links.map { RecordLink(it.key.first, it.key.second, it.key.third, it.value) },
            isLimitReached,
        )
    }

    /**
     * The records made from [start], with the rows of each that came from the starting rows. [start] gives the
     * rows to start from in each record, or null for every row of it. The walk holds at most [maxRecords]
     * records, the starting ones included, and says when it had to leave some out.
     *
     * A record whose rows a filter all dropped is not reached, and a row that went through a link with no row
     * map is reached as possible.
     */
    fun findReached(start: Map<UUID, RowSet?>, maxRecords: Int): ReachedRecords {
        return RowWalk(maxRecords).walk(start)
    }

    /**
     * The subjects the rows in [covered] are about. [covered] gives the rows of each record, or null for every
     * row of it. A row of a derived record is followed back through the links to the rows it was made from, and
     * the subjects are read where the data was brought in. The walk holds at most [maxRecords] records.
     */
    fun findSubjects(covered: Map<UUID, RowSet?>, maxRecords: Int): CoveredSubjects {
        val walk = RowWalk(maxRecords, isBackward = true)
        val reached = walk.walk(covered)
        val lists = RecordSubjects.findLists(reached.rows.keys)

        val certain = mutableSetOf<Long>()
        val possible = mutableSetOf<Long>()
        var rowsWithoutSubject = 0
        for ((recordId, rows) in reached.rows) {
            val numbers = lists[recordId]
            if (numbers == null) {
                // A record made from others has its subjects where those were brought in.
                if (recordId !in walk.madeFromOthers) {
                    rowsWithoutSubject += rows.certain.count
                }
                continue
            }
            val ofCertainRows = numbersAt(rows.certain, numbers)
            certain.addAll(ofCertainRows.filterNotNull())
            rowsWithoutSubject += ofCertainRows.count { it == null }
            possible.addAll(numbersAt(rows.possible, numbers).filterNotNull())
        }
        possible.removeAll(certain)

        val kinds = SubjectDictionary.findKinds(certain + possible)
        val certainByKind = byKind(certain, kinds)
        return CoveredSubjects(certainByKind, byKind(possible, kinds), rowsWithoutSubject, reached.isLimitReached)
    }

    /** Opens the reference of each of [numbers], in number order. A number with no subject is left out. */
    internal fun readReferences(numbers: Collection<Long>, cipher: ReferenceCipher): List<SubjectReference> {
        return SubjectDictionary.readReferences(numbers, cipher)
    }

    /**
     * The number of each subject of kind [kindId] in [system] whose reference has one of [candidates] as its
     * fingerprint, by [Fingerprint.key].
     */
    internal fun findSubjectNumbers(
        kindId: UUID,
        system: ResourceRef,
        candidates: Collection<Fingerprint>,
    ): Map<String, Long> {
        return SubjectDictionary.findNumbers(kindId, system, candidates)
    }

    private fun numbersAt(rows: RowSet, numbers: List<Long?>): List<Long?> {
        val found = mutableListOf<Long?>()
        for (range in rows.ranges) {
            for (row in range) {
                found.add(numbers[row])
            }
        }
        return found
    }

    private fun byKind(numbers: Set<Long>, kinds: Map<Long, UUID>): Map<UUID, Set<Long>> {
        val grouped = mutableMapOf<UUID, MutableSet<Long>>()
        for (number in numbers) {
            grouped.getOrPut(kinds.getValue(number)) { mutableSetOf() }.add(number)
        }
        return grouped
    }

    /** The paths of each of [recordIds] that hold, or held, a value of [dataTypeId]. */
    fun findPathsOfType(recordIds: Collection<UUID>, dataTypeId: UUID): Map<UUID, Set<String>> {
        val paths = mutableMapOf<UUID, MutableSet<String>>()
        for (chunk in recordIds.distinct().chunked(LOOKUP_CHUNK)) {
            val ofType = (DataRecordField.recordId inList chunk) and (DataRecordField.dataTypeId eq dataTypeId)
            for (field in DataRecordField.findWhere(ofType)) {
                paths.getOrPut(field.recordId) { mutableSetOf() }.add(field.path)
            }
        }
        return paths
    }

    // How fields were made from fields of [recordIds], by the output record and the input record.
    internal fun transformsFrom(recordIds: Collection<UUID>): Map<Pair<UUID, UUID>, Set<String>> {
        val transforms = mutableMapOf<Pair<UUID, UUID>, MutableSet<String>>()
        for (edge in DataLineage.findDerivedFrom(recordIds)) {
            transforms.getOrPut(edge.outputRecordId to edge.inputRecordId) { mutableSetOf() }.add(edge.transform)
        }
        return transforms
    }

    /**
     * How the rows of [outputRecordId] line up with the rows of [inputRecordId], one map for each derivation
     * that linked them. Empty when the first was not made from the second.
     */
    fun findRowMaps(outputRecordId: UUID, inputRecordId: UUID): List<RowMap> {
        val links = RecordLinks.findInto(outputRecordId).filter { it.inputRecordId == inputRecordId }
        if (links.isEmpty()) {
            return emptyList()
        }
        val found = DataRecord.findById(inputRecordId)
        val input = checkNotNull(found) { "Record $inputRecordId is not tracked." }
        return links.map { RowMap.read(it.kind, it.map, input.rowCount) }
    }

    /**
     * The digest of every link from [outputRecordId] to a record it was made from, as stored now. Every digest
     * [linkDigests] reads from a derivation entry about the record is among them, unless a link or its row map
     * was changed after the entry was written.
     */
    fun findLinkDigests(outputRecordId: UUID): Set<String> {
        return RecordLinks.findInto(outputRecordId).map { it.digest }.toSet()
    }

    /** The digests of the links a derivation entry recorded. */
    fun linkDigests(payload: JsonObject?): Set<String> {
        return DataAuditPayload.linkDigests(payload)
    }

    // Adds a record to the walk. Returns false for a new record the walk has no room for.
    private fun reach(recordId: UUID, seen: MutableSet<UUID>, next: MutableSet<UUID>, maxRecords: Int): Boolean {
        if (recordId in seen) {
            return true
        }
        if (seen.size >= maxRecords) {
            return false
        }
        seen.add(recordId)
        next.add(recordId)
        return true
    }

    /** Every link from a field of [recordIds] to a field made from it. */
    fun findLineage(recordIds: Collection<UUID>): List<DataLineage> {
        if (recordIds.isEmpty()) {
            return emptyList()
        }
        return DataLineage.findDerivedFrom(recordIds)
    }

    /**
     * The data chain entries that touched any of [recordIds], oldest first, starting after [afterSequence] and
     * returning at most [limit]. Of [filter], only the event types, the decision, and the time range apply.
     */
    fun findEntries(recordIds: Set<UUID>, filter: AuditFilter, afterSequence: Long, limit: Int): List<IndexedEntry> {
        return DataEntrySubjects.findEntries(recordIds, filter, afterSequence, limit)
    }

    /** The members of [entryIds] that started a disclosure with no recorded outcome. */
    fun findUnresolvedIntents(entryIds: Collection<UUID>): Set<UUID> {
        return DataDisclosures.findUnresolvedAmong(entryIds)
    }

    fun pathsOf(recordId: UUID): Set<String> {
        return DataRecordField.findWhere(DataRecordField.recordId eq recordId).map { it.path }.toSet()
    }

    /** The records and paths a data chain entry's payload names. */
    fun subjects(payload: JsonObject?): List<DataSubject> {
        return DataAuditPayload.subjects(payload)
    }

    /** The fields a derivation entry says were made. */
    fun outputs(payload: JsonObject?): List<DataSubject> {
        return DataAuditPayload.outputs(payload)
    }

    /** The records a payload names as a whole. */
    fun wholeRecordIds(payload: JsonObject?): Set<UUID> {
        return DataAuditPayload.wholeRecordIds(payload)
    }
}
