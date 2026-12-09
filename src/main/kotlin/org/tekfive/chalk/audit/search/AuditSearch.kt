package org.tekfive.chalk.audit.search

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.ChainedEntry
import org.tekfive.chalk.audit.CheckpointStore
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.data.DataAudit
import org.tekfive.chalk.audit.data.DataSubject
import org.tekfive.chalk.audit.data.RowMatch
import org.tekfive.chalk.audit.data.RowReach
import org.tekfive.chalk.audit.data.RowSet
import org.tekfive.chalk.audit.data.FieldRef
import org.tekfive.chalk.audit.data.Fingerprinter
import org.tekfive.chalk.audit.data.RecordLinkKind
import org.tekfive.chalk.audit.data.TrackedData
import org.tekfive.chalk.classification.CounterpartyRating
import org.tekfive.chalk.classification.DataType
import org.tekfive.ack.Ack
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import org.tekfive.keep.db.DatabaseHandle
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Answers an investigator's questions from the two audit chains.
 *
 * Every search is itself recorded on the data chain before any result is returned, and a search that cannot be
 * recorded is refused whatever the level of the data it would return. Results name records, fields, and data
 * types. They hold no values from the data, because none are stored.
 *
 * A search sees only entries the relay has already written to a chain.
 *
 * A result holds at most `AUDIT_SEARCH_MAX_RESULTS` entries from each chain. When there are more, the result says
 * where it stopped, and the same search run again from there returns what follows. Each of those runs is recorded.
 */
class AuditSearch(
    private val changeChain: AuditChain,
    private val dataChain: AuditChain,
    private val stage: AuditStage,
    private val handle: DatabaseHandle,
    private val fingerprinter: Fingerprinter,
    private val clock: Clock = Clock.systemUTC(),
    /** Where checkpoints are kept, so each result can name the checkpoint it can be checked against. */
    private val checkpoints: CheckpointStore? = null,
    /** The chain of the events audit. With it, a search by actor or by context also returns their events. */
    eventChain: AuditChain? = null,
    private val limits: SearchLimits = configuredLimits(),
) {
    private val everyChain = listOfNotNull(changeChain, dataChain, eventChain)

    /**
     * Finds every row that held [value] as a [dataType], the rows made from those in other records, and every
     * operation that covered one of them. A row still leads here after the value was replaced or removed from
     * it. The search entry keeps the value's fingerprints, never the value.
     *
     * A record whose rows a filter all dropped is left out, and so is an operation on other rows of a record,
     * such as a view of another page of the same batch. What was reached through a link that does not say which
     * rows came from which is returned and marked as possible.
     */
    fun byValue(
        searcher: ResourceRef,
        dataType: DataType,
        value: String,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): ValueSearchResult {
        val candidates = fingerprinter.candidates(dataType, value)
        val fingerprints = mutableListOf<JsonObject>()
        for (candidate in candidates) {
            fingerprints.add(
                JsonObject(mapOf("keyVersion" to candidate.keyVersion, "hash" to candidate.hash.toHexString())),
            )
        }
        record(
            searcher,
            "search.value",
            narrowing,
            mapOf("dataTypeId" to dataType.id.toString(), "fingerprints" to fingerprints),
        )

        val searched = candidates.map { it.keyVersion }.toSet()
        val (matches, stored) = handle.independentTransaction {
            Pair(TrackedData.findValueMatches(dataType.id, candidates), TrackedData.findKeyVersions(dataType.id))
        }
        val matchedRows = mutableMapOf<UUID, MutableList<Int>>()
        for (match in matches) {
            matchedRows.getOrPut(match.field.recordId) { mutableListOf() }.add(match.row)
        }
        val trace = trace(matchedRows.mapValues { RowSet.of(it.value) }, narrowing)
        return ValueSearchResult(matches, searched, stored - searched, trace)
    }

    /**
     * One record, the records made from it, and everything recorded about them. With [rows], it is those rows of
     * the record, the rows made from them, and the operations that covered one of them.
     */
    fun aboutRecord(
        searcher: ResourceRef,
        recordId: UUID,
        narrowing: SearchNarrowing = SearchNarrowing(),
        rows: RowSet? = null,
    ): RecordTrace {
        val details = mutableMapOf<String, Any?>("recordId" to recordId.toString())
        if (rows != null) {
            details["rows"] = rows.toText()
        }
        record(searcher, "search.record", narrowing, details)
        return trace(mapOf(recordId to rows), narrowing)
    }

    /**
     * Which fields of a record went to which counterparty. It covers the record and the records derived from it,
     * so a field sent from a copy is counted. Output of a step that only received the record's fields is left
     * out, because nothing says it holds them.
     *
     * It reads every send, however many there are, because a list that stopped early would leave a counterparty
     * out without saying so.
     */
    fun distributionOf(searcher: ResourceRef, recordId: UUID): Distribution {
        record(searcher, "search.distribution", SearchNarrowing(), mapOf("recordId" to recordId.toString()))

        val linked = handle.independentTransaction { TrackedData.findLinks(setOf(recordId), limits.maxRecords) }
        val recordIds = mutableSetOf(recordId)
        for (link in linked.links) {
            if (link.kind != RecordLinkKind.STEP_OUTPUT) {
                recordIds.add(link.recordId)
            }
        }
        val filter = AuditFilter(eventTypes = setOf(EventType.DISCLOSED))

        val deliveries = mutableListOf<Delivery>()
        var after: SearchPosition? = null
        do {
            val sends = readAbout(recordIds, filter, after)
            for (found in sends.entries) {
                val isUnknown = found.entry.entryId in sends.unknownOutcomeEntryIds
                val delivery = delivery(found, recordIds, isUnknown)
                if (delivery != null) {
                    deliveries.add(delivery)
                }
            }
            after = sends.next
        } while (after != null)
        return Distribution(deliveries, linked.isLimitReached)
    }

    // Null for an entry that is not a delivery: a refusal, a failure, or an intent whose outcome is recorded.
    private fun delivery(found: FoundEntry, recordIds: Set<UUID>, isUnknown: Boolean): Delivery? {
        val counterparty = found.entry.counterparty
        if (counterparty == null || (found.entry.action != DataAudit.ACTION_DELIVERED && !isUnknown)) {
            return null
        }
        val fields = mutableSetOf<FieldRef>()
        val rows = mutableMapOf<UUID, RowSet>()
        for (subject in TrackedData.subjects(found.entry.payload)) {
            if (subject.recordId !in recordIds) {
                continue
            }
            fields.addAll(subject.paths.map { FieldRef(subject.recordId, it) })
            if (subject.rows != null) {
                rows[subject.recordId] = subject.rows
            }
        }
        return Delivery(counterparty, fields, found, isOutcomeKnown = !isUnknown, rows = rows)
    }

    /**
     * Whose data the operations in [request] covered, such as everyone whose birthdate was sent to one system in
     * a month. Each operation's rows are followed back to the data they were made from, where the subject of
     * each row is known. The report counts subjects and reads no reference.
     *
     * A refused operation is not counted. A send is counted when it was delivered, or when it has no recorded
     * outcome. It reads every matching operation, however many there are, because a report that stopped early
     * would leave people out without saying so.
     */
    fun subjectsOf(searcher: ResourceRef, request: SubjectReportRequest): SubjectReport {
        val narrowing = SearchNarrowing(request.from, request.until, request.eventTypes, AuditDecision.ALLOWED)
        record(searcher, "search.subjects", narrowing, request.toFields())

        val who = AuditFilter(
            actor = request.actor,
            target = request.holder,
            context = request.context,
            counterparty = request.counterparty,
        )
        val covered = CoveredRows()
        var after: SearchPosition? = null
        do {
            val page = read(listOf(dataChain), narrowing.filter(who), after)
            count(page, request.dataTypeId, covered)
            after = page.next
        } while (after != null)

        // The starting records do not count against the limit, which is for the records they were made from.
        val maxRecords = covered.rows.size + limits.maxRecords
        val subjects = handle.independentTransaction { TrackedData.findSubjects(covered.rows, maxRecords) }
        val gaps = AuditFilter(eventTypes = setOf(EventType.GAP), from = request.from, until = request.until)
        return SubjectReport(
            subjects,
            covered.entryCount,
            covered.unknownOutcomeEntryIds,
            covered.entriesWithoutDetail,
            read(listOf(dataChain), gaps).entries,
        )
    }

    // Adds what the entries of one page covered. With a data type, a record counts only for an entry that
    // touched a field of that type.
    private fun count(page: SearchResult, dataTypeId: UUID?, covered: CoveredRows) {
        val counted = page.entries.filter { isCounted(it.entry, page.unknownOutcomeEntryIds) }
        val subjects = counted.flatMap { TrackedData.subjects(it.entry.payload) }
        val typedPaths = if (dataTypeId == null) {
            null
        } else {
            val recordIds = subjects.map { it.recordId }
            handle.independentTransaction { TrackedData.findPathsOfType(recordIds, dataTypeId) }
        }

        for (found in counted) {
            if (found.entry.payload == null) {
                covered.entriesWithoutDetail++
                continue
            }
            var isAbout = false
            for (subject in TrackedData.subjects(found.entry.payload)) {
                val ofType = typedPaths?.get(subject.recordId)
                if (typedPaths == null || (ofType != null && subject.paths.any { it in ofType })) {
                    covered.add(subject)
                    isAbout = true
                }
            }
            if (!isAbout) {
                continue
            }
            covered.entryCount++
            if (found.entry.entryId in page.unknownOutcomeEntryIds) {
                covered.unknownOutcomeEntryIds.add(found.entry.entryId)
            }
        }
    }

    // Of the entries of a send, only the delivery counts, or the intent when no outcome was recorded.
    private fun isCounted(entry: AuditEntry, unknownOutcomeEntryIds: Set<UUID>): Boolean {
        if (entry.eventType != EventType.DISCLOSED) {
            return true
        }
        return entry.action == DataAudit.ACTION_DELIVERED || entry.entryId in unknownOutcomeEntryIds
    }

    /** What the operations of a subject report covered so far: the rows of each record, or null for every row. */
    private class CoveredRows {
        val rows = mutableMapOf<UUID, RowSet?>()
        val unknownOutcomeEntryIds = mutableSetOf<UUID>()
        var entryCount = 0
        var entriesWithoutDetail = 0

        fun add(subject: DataSubject) {
            val isFirst = subject.recordId !in rows
            val before = rows[subject.recordId]
            if (subject.rows == null || isFirst) {
                rows[subject.recordId] = subject.rows
            } else if (before != null) {
                rows[subject.recordId] = before.union(subject.rows)
            }
        }
    }

    /** The change history of one resource: who changed it, when, and its values before and after. */
    fun changesTo(
        searcher: ResourceRef,
        resource: ResourceRef,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): SearchResult {
        record(searcher, "search.resource", narrowing, emptyMap(), target = resource)
        return read(listOf(changeChain), narrowing.filter(AuditFilter(target = resource)), narrowing.after)
    }

    /**
     * The last change made to [resource] at or before [policyVersion], which shows the definition as it stood
     * under that version. Null when the resource did not exist yet, and a `delete` entry when it had been removed.
     * Use it to read back the rules a data entry was decided under.
     */
    fun definitionAt(searcher: ResourceRef, resource: ResourceRef, policyVersion: Long): FoundEntry? {
        val details = mapOf("policyVersion" to policyVersion)
        record(searcher, "search.definition", SearchNarrowing(), details, target = resource)

        val filter = AuditFilter(target = resource, maxPolicyVersion = policyVersion)
        val last = changeChain.findLastEntry(filter) ?:
            return null

        return found(changeChain, last)
    }

    /** Everything one actor did, across every chain. */
    fun byActor(
        searcher: ResourceRef,
        actor: ResourceRef,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): SearchResult {
        record(searcher, "search.actor", narrowing, emptyMap(), target = actor)
        return read(everyChain, narrowing.filter(AuditFilter(actor = actor)), narrowing.after)
    }

    /** Everything done under one context, such as one workflow run, across every chain. */
    fun byContext(
        searcher: ResourceRef,
        context: ResourceRef,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): SearchResult {
        record(searcher, "search.context", narrowing, emptyMap(), target = context)
        return read(everyChain, narrowing.filter(AuditFilter(context = context)), narrowing.after)
    }

    /**
     * Everything sent to one counterparty or refused to it, together with every change to its rating. Each
     * entry names its chain.
     */
    fun byCounterparty(
        searcher: ResourceRef,
        counterparty: ResourceRef,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): SearchResult {
        record(searcher, "search.counterparty", narrowing, emptyMap(), target = counterparty)

        val reading = Reading()
        val sends = narrowing.filter(AuditFilter(counterparty = counterparty))
        val ratings = narrowing.filter(AuditFilter(target = CounterpartyRating.resourceOf(counterparty)))
        readInto(reading, dataChain, sends, narrowing.after)
        readInto(reading, changeChain, ratings, narrowing.after)
        return finish(reading)
    }

    /**
     * The fields [holder] had at [at]: what it acquired or made under its own context, less what it released.
     * A subject in the answer names rows when the holder has only some rows of the record.
     *
     * @throws IllegalStateException when the holder has more entries than `AUDIT_SEARCH_MAX_RESULTS`, because a
     * partial history would give a wrong answer.
     */
    fun heldBy(searcher: ResourceRef, holder: ResourceRef, at: Instant): List<DataSubject> {
        record(searcher, "search.holder", SearchNarrowing(until = at), emptyMap(), target = holder)

        val moved = AuditFilter(
            target = holder,
            eventTypes = setOf(EventType.ACQUIRED, EventType.RELEASED),
            until = at,
        )
        val made = AuditFilter(context = holder, eventTypes = setOf(EventType.DERIVED), until = at)
        val movedEntries = read(listOf(dataChain), moved)
        val madeEntries = read(listOf(dataChain), made)
        check(!movedEntries.isTruncated && !madeEntries.isTruncated) {
            "The holder's history is too long to answer from. Narrow the time."
        }

        val held = Holdings()
        val history = movedEntries.entries + madeEntries.entries
        for (found in history.sortedWith(compareBy({ it.entry.occurredAt }, { it.sequence }))) {
            apply(found.entry, held)
        }

        val partlyReleased = held.partlyReleasedRecordIds
        val records = handle.independentTransaction { TrackedData.findRecords(partlyReleased) }
        return held.subjects(records.associate { it.id to it.rowCount })
    }

    private fun apply(entry: AuditEntry, held: Holdings) {
        if (entry.eventType == EventType.DERIVED) {
            for (output in TrackedData.outputs(entry.payload)) {
                held.add(output)
            }
            return
        }

        val wholeRecordIds = TrackedData.wholeRecordIds(entry.payload)
        for (subject in TrackedData.subjects(entry.payload)) {
            if (entry.eventType == EventType.ACQUIRED) {
                held.add(subject)
            } else {
                held.remove(subject, isWholeRecord = subject.recordId in wholeRecordIds)
            }
        }
    }

    // [start] gives the rows to start from in each record, or null for every row of it.
    private fun trace(start: Map<UUID, RowSet?>, narrowing: SearchNarrowing): RecordTrace {
        val reached = handle.independentTransaction { TrackedData.findReached(start, limits.maxRecords) }
        val allIds = reached.rows.keys

        // Read for an empty trace too. A search that finds nothing must still say that history was pruned.
        val prunings = read(listOf(dataChain), AuditFilter(eventTypes = setOf(EventType.PRUNED)))
        if (allIds.isEmpty()) {
            val nothing = SearchResult(emptyList(), isTruncated = false)
            return RecordTrace(emptyList(), emptyList(), emptyList(), nothing, prunings.entries)
        }

        val (records, lineage) = handle.independentTransaction {
            Pair(TrackedData.findRecords(allIds), TrackedData.findLineage(allIds))
        }
        val reachedLineage = lineage.filter { it.outputRecordId in allIds }
        val about = readAbout(allIds, narrowing.filter(AuditFilter()), narrowing.after)
        val entries = covering(about, reached.rows)
        return RecordTrace(
            records,
            reached.links,
            reachedLineage,
            entries,
            prunings.entries,
            reached.isLimitReached,
            reached.rows,
        )
    }

    /**
     * Leaves out of [result] the entries whose operation covered no reached row, and marks the ones that covered
     * only possibly reached rows. A page can then hold fewer entries than the limit and still have a next page.
     */
    private fun covering(result: SearchResult, reach: Map<UUID, RowReach>): SearchResult {
        val kept = mutableListOf<FoundEntry>()
        val possible = mutableSetOf<UUID>()
        for (found in result.entries) {
            val match = matchOf(found.entry, reach)
            if (match == RowMatch.NONE) {
                continue
            }
            kept.add(found)
            if (match == RowMatch.POSSIBLE) {
                possible.add(found.entry.entryId)
            }
        }
        val keptIds = kept.map { it.entry.entryId }.toSet()
        val unknown = result.unknownOutcomeEntryIds.filter { it in keptIds }.toSet()
        return SearchResult(kept, result.isTruncated, unknown, result.basis, result.next, possible)
    }

    private fun matchOf(entry: AuditEntry, reach: Map<UUID, RowReach>): RowMatch {
        // Nothing says which rows an entry covered once its detail is gone, so it is kept and not vouched for.
        if (entry.payload == null) {
            return RowMatch.POSSIBLE
        }
        var best = RowMatch.NONE
        for (subject in TrackedData.subjects(entry.payload) + TrackedData.outputs(entry.payload)) {
            val match = reach[subject.recordId]?.match(subject.rows) ?: RowMatch.NONE
            if (match == RowMatch.CERTAIN) {
                return RowMatch.CERTAIN
            }
            if (match == RowMatch.POSSIBLE) {
                best = RowMatch.POSSIBLE
            }
        }
        return best
    }

    // One page of the entries about some records. The index picks the page, so the narrowing is applied before
    // the limit and the chain is asked only for the entries of this page.
    private fun readAbout(recordIds: Set<UUID>, filter: AuditFilter, after: SearchPosition?): SearchResult {
        val start = after?.sequenceIn(dataChain.name) ?: 0
        val indexed = handle.independentTransaction {
            TrackedData.findEntries(recordIds, filter, start, limits.maxResults + 1)
        }
        val page = indexed.take(limits.maxResults)
        if (page.isEmpty()) {
            return SearchResult(emptyList(), isTruncated = false, basis = basis())
        }

        val found = read(listOf(dataChain), AuditFilter(entryIds = page.map { it.entryId }.toSet()))
        val next = if (indexed.size > page.size) {
            SearchPosition(mapOf(dataChain.name to page.last().sequence))
        } else {
            null
        }
        return SearchResult(found.entries, next != null, found.unknownOutcomeEntryIds, found.basis, next)
    }

    // Held before any result is read, so nobody can search the history without leaving an entry.
    private fun record(
        searcher: ResourceRef,
        action: String,
        narrowing: SearchNarrowing,
        details: Map<String, Any?>,
        target: ResourceRef? = null,
    ) {
        val payload = details.toMutableMap()
        payload.putAll(narrowing.toFields())
        val entry = AuditEntry(
            entryId = uuidV7(),
            chain = DataAudit.CHAIN,
            eventType = EventType.SEARCHED,
            action = action,
            actor = searcher,
            decision = AuditDecision.ALLOWED,
            occurredAt = clock.instant(),
            target = target,
            payload = JsonObject(payload),
        )
        try {
            stage.hold(entry, StagedState.CONFIRMED)
        } catch (failure: Exception) {
            throw AuditUnavailableException("The search could not be recorded, so it was refused.", failure)
        }
    }

    private fun read(chains: List<AuditChain>, filter: AuditFilter, after: SearchPosition? = null): SearchResult {
        val reading = Reading()
        for (chain in chains) {
            readInto(reading, chain, filter, after)
        }
        return finish(reading)
    }

    // Reads one page of a chain. The position reached is kept for every chain read, also one that had no more,
    // so the next page does not return that chain's entries again.
    private fun readInto(reading: Reading, chain: AuditChain, filter: AuditFilter, after: SearchPosition?) {
        val limit = limits.maxResults
        val start = after?.sequenceIn(chain.name) ?: 0
        val page = chain.findEntries(filter, afterSequence = start, limit = limit + 1)
        if (page.size > limit) {
            reading.isTruncated = true
        }

        var reached = start
        for (chained in page.take(limit)) {
            reading.found.add(found(chain, chained))
            if (chain === dataChain && chained.entry.action == DataAudit.ACTION_INTENT) {
                reading.intentIds.add(chained.entry.entryId)
            }
            reached = chained.sequence
        }
        reading.reached[chain.name] = reached
    }

    private fun found(chain: AuditChain, chained: ChainedEntry): FoundEntry {
        val lateAfter = Duration.ofSeconds(limits.lateSeconds.toLong())
        val isLate = Duration.between(chained.entry.occurredAt, chained.writtenAt) > lateAfter
        return FoundEntry(chain.name, chained.sequence, chained.entry, chained.writtenAt, isLate)
    }

    private fun finish(reading: Reading): SearchResult {
        reading.found.sortBy { it.entry.occurredAt }
        val unknown = handle.independentTransaction { TrackedData.findUnresolvedIntents(reading.intentIds) }
        val next = if (reading.isTruncated) {
            SearchPosition(reading.reached.toMap())
        } else {
            null
        }
        return SearchResult(reading.found, reading.isTruncated, unknown, basis(), next)
    }

    /** What one search has read so far, over one or more chains. */
    private class Reading {
        val found = mutableListOf<FoundEntry>()
        val intentIds = mutableListOf<UUID>()
        val reached = mutableMapOf<String, Long>()
        var isTruncated = false
    }

    private fun basis(): SearchBasis? {
        val checkpoint = checkpoints?.latest() ?:
            return null
        return SearchBasis(checkpoint.id, checkpoint.takenAt, checkpoint.heads.associate { it.chain to it.sequence })
    }

    companion object {
        // Both limits end up as the length of a list of IDs in one query, which the database driver caps.
        private const val MAX_RESULTS_CEILING = 10_000
        private const val MAX_RECORDS_CEILING = 30_000

        private val maxResults = Ack.int(
            "AUDIT_SEARCH_MAX_RESULTS",
            1000,
            min = 1,
            max = MAX_RESULTS_CEILING,
            description = "Most entries one audit search returns from each chain before it says where to continue.",
        )

        private val maxRecords = Ack.int(
            "AUDIT_SEARCH_MAX_RECORDS",
            10_000,
            min = 1,
            max = MAX_RECORDS_CEILING,
            description = "Most records one audit search holds: those searched for and every record linked to them.",
        )

        private val lateSeconds = Ack.int(
            "AUDIT_SEARCH_LATE_SECONDS",
            60,
            min = 1,
            description = "Seconds between an event and its entry being stored after which the entry is shown as late.",
        )

        fun configuredLimits(): SearchLimits {
            return SearchLimits(maxResults(), maxRecords(), lateSeconds())
        }
    }
}
