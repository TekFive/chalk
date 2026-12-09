package org.tekfive.chalk.audit.search

import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.CheckpointStore
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.audit.event.AttributeFingerprinter
import org.tekfive.chalk.audit.event.EventAudit
import org.tekfive.chalk.audit.event.EventAuditIndex
import org.tekfive.chalk.audit.event.EventKind
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import java.time.Clock
import java.time.Duration

/** The events found by an attribute value, and the key versions the value was tried under. */
class AttributeSearchResult(
    val result: SearchResult,
    val keyVersionsSearched: Set<Int>,
    /**
     * Key versions that fingerprints of this attribute were stored under and that are no longer in the keyset.
     * When this is not empty, an empty result does not mean the value never appeared.
     */
    val retiredKeyVersions: Set<Int>,
)

/**
 * Answers an investigator's questions from the events chain.
 *
 * Every search is itself recorded on the events chain before any result is returned, and a search that cannot be
 * recorded is refused. A search sees only entries the relay has already written to the chain.
 */
class EventSearch(
    private val eventChain: AuditChain,
    private val stage: AuditStage,
    private val index: EventAuditIndex,
    /** Needed only for [byAttribute]. */
    private val fingerprinter: AttributeFingerprinter? = null,
    private val clock: Clock = Clock.systemUTC(),
    /** Where checkpoints are kept, so each result can name the checkpoint it can be checked against. */
    private val checkpoints: CheckpointStore? = null,
    private val limits: SearchLimits = AuditSearch.configuredLimits(),
) {
    /** Every event of one kind. */
    fun byKind(
        searcher: ResourceRef,
        kind: EventKind,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): SearchResult {
        record(searcher, "search.event-kind", narrowing, mapOf("kindId" to kind.id.toString()))
        return read(narrowing.filter(AuditFilter(kindId = kind.id)), narrowing.after)
    }

    /** Every event done to one resource, such as each sign-in attempt that named an account. */
    fun about(
        searcher: ResourceRef,
        target: ResourceRef,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): SearchResult {
        record(searcher, "search.event-target", narrowing, emptyMap(), target = target)
        return read(narrowing.filter(AuditFilter(target = target)), narrowing.after)
    }

    /** Every event one actor caused. */
    fun byActor(
        searcher: ResourceRef,
        actor: ResourceRef,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): SearchResult {
        record(searcher, "search.event-actor", narrowing, emptyMap(), target = actor)
        return read(narrowing.filter(AuditFilter(actor = actor)), narrowing.after)
    }

    /**
     * Every event recorded with [value] as [attribute], whatever its kind, for kinds that declare the attribute
     * searchable. The search entry keeps the value's fingerprints, never the value.
     */
    fun byAttribute(
        searcher: ResourceRef,
        attribute: String,
        value: String,
        narrowing: SearchNarrowing = SearchNarrowing(),
    ): AttributeSearchResult {
        val hasher = checkNotNull(fingerprinter) { "A search by attribute needs a fingerprinter." }
        val candidates = hasher.candidates(attribute, value)
        val fingerprints = mutableListOf<JsonObject>()
        for (candidate in candidates) {
            fingerprints.add(
                JsonObject(mapOf("keyVersion" to candidate.keyVersion, "hash" to candidate.hash.toHexString())),
            )
        }
        record(
            searcher,
            "search.event-attribute",
            narrowing,
            mapOf("attribute" to attribute, "fingerprints" to fingerprints),
        )

        val searched = candidates.map { it.keyVersion }.toSet()
        val retired = index.findKeyVersions(attribute) - searched
        val entryIds = index.findEntryIds(candidates)
        if (entryIds.isEmpty()) {
            val nothing = SearchResult(emptyList(), isTruncated = false, basis = basis())
            return AttributeSearchResult(nothing, searched, retired)
        }
        val found = read(narrowing.filter(AuditFilter(entryIds = entryIds)), narrowing.after)
        return AttributeSearchResult(found, searched, retired)
    }

    /**
     * Where the events history is known to be incomplete: every gap marker, which counts events that happened
     * without a record, and every pruning, which removed the detail of old entries.
     */
    fun missing(searcher: ResourceRef, narrowing: SearchNarrowing = SearchNarrowing()): SearchResult {
        record(searcher, "search.event-missing", narrowing, emptyMap())
        val incomplete = narrowing.filter(AuditFilter()).copy(eventTypes = setOf(EventType.GAP, EventType.PRUNED))
        return read(incomplete, narrowing.after)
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
            chain = EventAudit.CHAIN,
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

    // Unless the caller narrowed by event type, only events are returned. Otherwise a search about an account
    // would also return the earlier searches about it, which name the account as their target.
    private fun read(filter: AuditFilter, after: SearchPosition?): SearchResult {
        val events = if (filter.eventTypes.isEmpty()) {
            filter.copy(eventTypes = setOf(EventType.OCCURRED))
        } else {
            filter
        }
        val limit = limits.maxResults
        val lateAfter = Duration.ofSeconds(limits.lateSeconds.toLong())
        val start = after?.sequenceIn(eventChain.name) ?: 0
        val page = eventChain.findEntries(events, afterSequence = start, limit = limit + 1)

        val found = mutableListOf<FoundEntry>()
        for (chained in page.take(limit)) {
            val isLate = Duration.between(chained.entry.occurredAt, chained.writtenAt) > lateAfter
            found.add(FoundEntry(eventChain.name, chained.sequence, chained.entry, chained.writtenAt, isLate))
        }
        val next = if (page.size > limit) {
            SearchPosition(mapOf(eventChain.name to found.last().sequence))
        } else {
            null
        }
        return SearchResult(found, isTruncated = next != null, basis = basis(), next = next)
    }

    private fun basis(): SearchBasis? {
        val checkpoint = checkpoints?.latest() ?:
            return null
        return SearchBasis(checkpoint.id, checkpoint.takenAt, checkpoint.heads.associate { it.chain to it.sequence })
    }
}
