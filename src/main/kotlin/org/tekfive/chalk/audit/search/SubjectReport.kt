package org.tekfive.chalk.audit.search

import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.data.CoveredSubjects
import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.jfk.JsonObject
import java.time.Instant
import java.util.UUID

/**
 * Which operations a subject report counts. [eventTypes] says what happened, such as views or sends. The other
 * fields narrow it to who or what was involved, one data type, and a time range.
 *
 * @throws IllegalArgumentException when no event type is given.
 */
data class SubjectReportRequest(
    val eventTypes: Set<EventType>,
    /** Who did it, such as the person who viewed the data. */
    val actor: ResourceRef? = null,
    /** Where the data was sent. */
    val counterparty: ResourceRef? = null,
    /** What received or released a stored copy. */
    val holder: ResourceRef? = null,
    /** What it was done under, such as one workflow run. */
    val context: ResourceRef? = null,
    /** Counts an operation only for the fields of this data type it touched, such as birthdates. */
    val dataTypeId: UUID? = null,
    val from: Instant? = null,
    val until: Instant? = null,
) {
    init {
        require(eventTypes.isNotEmpty()) { "A subject report needs at least one event type." }
    }

    internal fun toFields(): Map<String, Any?> {
        val fields = mutableMapOf<String, Any?>()
        val involved = mapOf("actor" to actor, "counterparty" to counterparty, "holder" to holder, "context" to context)
        for ((name, ref) in involved) {
            if (ref != null) {
                fields[name] = JsonObject(mapOf("typeId" to ref.typeId.toString(), "id" to ref.id))
            }
        }
        if (dataTypeId != null) {
            fields["dataTypeId"] = dataTypeId.toString()
        }
        return fields
    }
}

/**
 * Whose data a set of operations covered. It counts subjects and names them by number. It holds no reference
 * such as a medical record number: reading those is a separate step.
 */
class SubjectReport(
    val subjects: CoveredSubjects,
    /** How many operations were counted. With a data type, only those that touched a field of that type. */
    val entryCount: Int,
    /**
     * Sends that were counted though they have no recorded outcome. The data is assumed to have been sent, so
     * their subjects are in the report.
     */
    val unknownOutcomeEntryIds: Set<UUID>,
    /**
     * Operations that matched and whose detail was removed when its retention ended. Whose data they covered is
     * no longer known, so their subjects are missing from the report.
     */
    val entriesWithoutDetail: Int,
    /**
     * Gap markers in the time range. Each stands for operations that could not be recorded, so the report may
     * be missing their subjects.
     */
    val gaps: List<FoundEntry>,
)
