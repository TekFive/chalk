package org.tekfive.chalk.audit.event

import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.MissedEntries
import org.tekfive.chalk.audit.StagedState
import org.slf4j.LoggerFactory
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Records events of the kinds an application declares, such as sign-ins.
 *
 * [record] holds an entry in the stage before it returns. When the entry cannot be held it throws, and the caller
 * decides whether its operation goes on. A caller that goes on says so with [continuedWithout], so the history
 * shows that events are missing.
 */
class EventAudit(
    private val stage: AuditStage,
    /** Supplies the current settings. Called once per event, so the caller decides caching. */
    private val handling: () -> EventHandling,
    /** Needed only when a kind declares searchable attributes. */
    private val fingerprinter: AttributeFingerprinter? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val missed = MissedEntries()

    /**
     * Holds an entry for [occurrence] and returns its ID, or returns null without recording when the kind is
     * turned off.
     *
     * @throws AuditUnavailableException when the settings cannot be read or the entry cannot be held. Nothing was
     * recorded.
     */
    fun record(occurrence: Occurrence): UUID? {
        val current = try {
            handling()
        } catch (failure: Exception) {
            throw AuditUnavailableException(SETTINGS_UNREADABLE, failure)
        }
        if (!current.isRecorded(occurrence.kind)) {
            return null
        }

        val entry = entry(occurrence, current)
        try {
            holdWithGap(entry)
        } catch (failure: Exception) {
            throw AuditUnavailableException(NOT_HELD, failure)
        }
        return entry.entryId
    }

    /**
     * Counts [occurrence] as an event that happened without a record. Call it after [record] threw and the
     * operation went on anyway. A gap marker with the count is recorded with the next event that can be held.
     * The count lives in memory, so a process that stops first leaves only its log line.
     */
    fun continuedWithout(occurrence: Occurrence) {
        missed.add(occurrence.kind.key, occurredAt(occurrence))
        log.error("An event of kind {} happened without an audit entry.", occurrence.kind.key)
    }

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

    private fun entry(occurrence: Occurrence, current: EventHandling): AuditEntry {
        val kind = occurrence.kind
        val occurredAt = occurredAt(occurrence)
        val retentionDays = current.retentionDays(kind)
        val retainUntil = retentionDays?.let { occurredAt.plus(Duration.ofDays(it.toLong())) }
        return AuditEntry(
            entryId = uuidV7(),
            chain = CHAIN,
            eventType = EventType.OCCURRED,
            action = kind.key,
            actor = occurrence.actor,
            decision = occurrence.decision,
            occurredAt = occurredAt,
            context = occurrence.context,
            target = occurrence.target,
            reasonCode = occurrence.reasonCode,
            kindId = kind.id,
            retainUntil = retainUntil,
            payload = payload(occurrence),
        )
    }

    private fun occurredAt(occurrence: Occurrence): Instant {
        val stated = occurrence.occurredAt
        if (stated != null) {
            return stated
        }
        return clock.instant()
    }

    private fun payload(occurrence: Occurrence): JsonObject? {
        val content = LinkedHashMap<String, Any?>()
        if (occurrence.attributes.isNotEmpty()) {
            content[EventPayload.ATTRIBUTES] = JsonObject(occurrence.attributes.toSortedMap())
        }
        val fingerprints = fingerprints(occurrence)
        if (fingerprints.isNotEmpty()) {
            content[EventPayload.FINGERPRINTS] = fingerprints.map { EventPayload.fingerprint(it) }
        }
        val summary = occurrence.summary
        if (summary != null) {
            content[EventPayload.SUMMARY] = EventPayload.summary(summary)
        }
        if (content.isEmpty()) {
            return null
        }
        return JsonObject(content)
    }

    private fun fingerprints(occurrence: Occurrence): List<AttributeFingerprint> {
        val fingerprints = mutableListOf<AttributeFingerprint>()
        for (attribute in occurrence.kind.searchableAttributes.sorted()) {
            val value = occurrence.attributes[attribute] ?:
                continue
            val hasher = checkNotNull(fingerprinter) {
                "Event kind ${occurrence.kind.key} has searchable attributes, which need a fingerprinter."
            }
            fingerprints.add(hasher.fingerprint(attribute, value))
        }
        return fingerprints
    }

    companion object {
        /** The chain every event entry belongs to. */
        const val CHAIN = "event"

        private const val SETTINGS_UNREADABLE = "The event settings could not be read, so the event was not recorded."
        private const val NOT_HELD = "The event could not be held, so it was not recorded."

        private val log = LoggerFactory.getLogger(EventAudit::class.java)
    }
}
