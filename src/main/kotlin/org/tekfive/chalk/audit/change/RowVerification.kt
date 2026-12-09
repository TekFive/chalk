package org.tekfive.chalk.audit.change

import org.tekfive.chalk.resource.ResourceType
import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditFilter
import org.tekfive.chalk.audit.CanonicalJson
import org.tekfive.chalk.audit.EventType
import org.tekfive.ack.Ack
import org.tekfive.jfk.JsonObject
import org.tekfive.jfk.JsonValue

/** How a stored row disagrees with its recorded history. */
enum class RowStanding {
    /** The row holds values its history does not record. */
    DIFFERS,

    /** The row exists, and its history has no entry for it or says it was removed. */
    NOT_RECORDED,

    /** The history says the row exists, and it does not. */
    MISSING,

    /** An entry of the row's history has no payload, so the row cannot be checked. */
    UNREADABLE,
}

/** One row that disagrees with its history. [properties] names what differs, for [RowStanding.DIFFERS]. */
class RowProblem(
    val resource: ResourceRef,
    val standing: RowStanding,
    val properties: List<String> = emptyList(),
)

/** What the change chain says each row of one table holds now, built by replaying the table's entries in order. */
internal class RecordedRows private constructor(
    private val resourceType: ResourceType,
    private val values: Map<String, Map<String, JsonValue>?>,
    private val unreadable: Set<String>,
) {
    /** Compares the row kept under [resourceId], holding [stored], with its history. Null when they agree. */
    fun problemWith(resourceId: String, stored: JsonObject): RowProblem? {
        val resource = resourceType.ref(resourceId)
        if (resourceId in unreadable) {
            return RowProblem(resource, RowStanding.UNREADABLE)
        }
        val recorded = values[resourceId] ?:
            return RowProblem(resource, RowStanding.NOT_RECORDED)

        val differing = mutableListOf<String>()
        for (name in stored.keys) {
            if (!sameValue(recorded[name], stored[name])) {
                differing.add(name)
            }
        }
        if (differing.isEmpty()) {
            return null
        }
        return RowProblem(resource, RowStanding.DIFFERS, differing.sorted())
    }

    /** The rows the history says exist that are not among [storedResourceIds]. */
    fun missingFrom(storedResourceIds: Set<String>): List<RowProblem> {
        val problems = mutableListOf<RowProblem>()
        for ((resourceId, recorded) in values) {
            if (recorded != null && resourceId !in storedResourceIds && resourceId !in unreadable) {
                problems.add(RowProblem(resourceType.ref(resourceId), RowStanding.MISSING))
            }
        }
        return problems
    }

    // A number read back from a chain can have another type than the one a row gives, so the comparison is on
    // the bytes both would be hashed as.
    private fun sameValue(recorded: JsonValue?, stored: JsonValue): Boolean {
        if (recorded == null) {
            return false
        }
        return CanonicalJson.encode(recorded).contentEquals(CanonicalJson.encode(stored))
    }

    companion object {
        private val pageSize = Ack.int(
            "CHANGE_AUDIT_ROW_VERIFY_PAGE_SIZE",
            500,
            min = 1,
            description = "Change entries read per query while comparing a table's rows with their history.",
        )

        fun read(chain: AuditChain, resourceType: ResourceType): RecordedRows {
            val values = mutableMapOf<String, Map<String, JsonValue>?>()
            val unreadable = mutableSetOf<String>()
            val filter = AuditFilter(targetType = resourceType, eventTypes = setOf(EventType.CHANGED))
            val limit = pageSize()
            var afterSequence = 0L

            while (true) {
                val page = chain.findEntries(filter, afterSequence, limit)
                for (found in page) {
                    replay(found.entry, values, unreadable)
                }
                if (page.size < limit) {
                    break
                }
                afterSequence = page.last().sequence
            }
            return RecordedRows(resourceType, values, unreadable)
        }

        private fun replay(
            entry: AuditEntry,
            values: MutableMap<String, Map<String, JsonValue>?>,
            unreadable: MutableSet<String>,
        ) {
            val resourceId = entry.target?.id ?:
                return
            val payload = entry.payload
            if (payload == null) {
                unreadable.add(resourceId)
                return
            }
            val after = payload.obj("after")
            if (after == null) {
                values[resourceId] = null
                return
            }

            // A create carries every property and an update only those that changed, so both lay their values
            // over what is known. A create after a delete starts from nothing.
            val known = LinkedHashMap<String, JsonValue>()
            val earlier = values[resourceId]
            if (earlier != null) {
                known.putAll(earlier)
            }
            for (name in after.keys) {
                known[name] = after[name]
            }
            values[resourceId] = known
        }
    }
}
