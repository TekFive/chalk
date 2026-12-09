package org.tekfive.chalk.audit

import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import java.time.Instant
import java.util.TreeMap

/**
 * Counts the entries that could not be held while their operations went on, until a gap marker can be recorded
 * for them. The count lives in memory, so a process that stops before the stage returns leaves only its log lines.
 */
internal class MissedEntries {
    private var count = 0
    private var firstAt: Instant? = null
    private var lastAt: Instant? = null
    private val countsByAction = TreeMap<String, Int>()

    @Synchronized
    fun add(entry: AuditEntry) {
        add(entry.action, entry.occurredAt)
    }

    /** Counts one missed entry that would have carried [action] and happened at [at]. */
    @Synchronized
    fun add(action: String, at: Instant) {
        add(Gap(1, at, at, mapOf(action to 1)))
    }

    /** Puts back a gap whose marker could not be recorded either. */
    @Synchronized
    fun add(gap: Gap) {
        count += gap.count
        val first = firstAt
        if (first == null || gap.firstAt.isBefore(first)) {
            firstAt = gap.firstAt
        }
        val last = lastAt
        if (last == null || gap.lastAt.isAfter(last)) {
            lastAt = gap.lastAt
        }
        for ((action, missed) in gap.countsByAction) {
            countsByAction[action] = countsByAction.getOrDefault(action, 0) + missed
        }
    }

    /** Returns what was missed and starts counting again, or null when nothing was missed. */
    @Synchronized
    fun take(): Gap? {
        val first = firstAt
        val last = lastAt
        if (count == 0 || first == null || last == null) {
            return null
        }

        val gap = Gap(count, first, last, TreeMap(countsByAction))
        count = 0
        firstAt = null
        lastAt = null
        countsByAction.clear()
        return gap
    }
}

internal class Gap(
    val count: Int,
    val firstAt: Instant,
    val lastAt: Instant,
    val countsByAction: Map<String, Int>,
) {
    /**
     * The marker for this gap on [chain]. It carries the times of the entries it stands for, because its own
     * place in the chain says only when the stage came back.
     */
    fun toEntry(chain: String, at: Instant): AuditEntry {
        val content = mapOf(
            "count" to count,
            "firstAt" to firstAt.toEpochMilli(),
            "lastAt" to lastAt.toEpochMilli(),
            "countsByAction" to JsonObject(countsByAction),
        )
        return AuditEntry(
            entryId = uuidV7(),
            chain = chain,
            eventType = EventType.GAP,
            action = "gap",
            actor = AuditResources.ledger.ref(chain),
            decision = AuditDecision.ALLOWED,
            occurredAt = at,
            payload = JsonObject(content),
        )
    }
}
