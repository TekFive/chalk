package org.tekfive.chalk.audit.search

import org.tekfive.chalk.audit.AuditDecision
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.AuditStage
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.audit.EventType
import org.tekfive.chalk.audit.StagedState
import org.tekfive.chalk.audit.data.DataAudit
import org.tekfive.chalk.audit.data.Fingerprint
import org.tekfive.chalk.audit.data.Fingerprinter
import org.tekfive.chalk.audit.data.ReferenceCipher
import org.tekfive.chalk.audit.data.SubjectReference
import org.tekfive.chalk.audit.data.TrackedData
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.resource.ResourceType
import org.tekfive.ack.Ack
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.data.uuidV7
import org.tekfive.keep.db.DatabaseHandle
import java.time.Clock

/**
 * Turns subject numbers into references, such as medical record numbers, and references into subject numbers.
 *
 * A reference is regulated data, so every call is recorded on the data chain before it returns anything, and a
 * call that cannot be recorded is refused. This class does not decide who may read a reference or under what
 * approval. The application decides that before it calls, and passes what it wants kept about why.
 */
class SubjectReferences(
    private val stage: AuditStage,
    private val handle: DatabaseHandle,
    private val fingerprinter: Fingerprinter,
    private val cipher: ReferenceCipher,
    private val clock: Clock = Clock.systemUTC(),
    /** The most subjects one call may name. A longer list is read in several calls, each recorded. */
    private val maxSubjects: Int = configuredMaxSubjects(),
) {
    /**
     * Opens the reference of each of [subjectNumbers]. A number that names no subject is left out.
     *
     * The entry names [reader], the subjects by number, [reason], and [context], such as the request or the
     * approval the read was made under. It holds no reference.
     *
     * @throws IllegalArgumentException when more subjects are named than `AUDIT_REFERENCE_MAX_SUBJECTS`.
     * @throws AuditUnavailableException when the read cannot be recorded. No reference is opened.
     * @throws java.security.GeneralSecurityException when a stored reference does not open with the key given.
     */
    fun read(
        reader: ResourceRef,
        subjectNumbers: Set<Long>,
        reason: String? = null,
        context: ResourceRef? = null,
    ): List<SubjectReference> {
        requireWithinLimit(subjectNumbers.size)
        if (subjectNumbers.isEmpty()) {
            return emptyList()
        }

        val details = subjectFields(subjectNumbers)
        if (reason != null) {
            details[REASON] = reason
        }
        record(reader, EventType.REFERENCE_READ, ACTION_READ, details, context)
        return handle.independentTransaction { TrackedData.readReferences(subjectNumbers, cipher) }
    }

    /**
     * Finds the subject number of each of [references], which are IDs of [kind] in [system] and values of
     * [dataType]. The result has every given reference, with null for one that names no known subject.
     *
     * It opens no stored reference: it compares fingerprints. Use it to check a list of references against the
     * subject numbers of a report. The entry names [searcher] and the subjects found, and holds no reference.
     *
     * @throws IllegalArgumentException when more references are given than `AUDIT_REFERENCE_MAX_SUBJECTS`.
     * @throws AuditUnavailableException when the lookup cannot be recorded. Nothing is returned.
     */
    fun find(
        searcher: ResourceRef,
        kind: ResourceType,
        system: ResourceRef,
        dataType: DataType,
        references: Collection<String>,
        context: ResourceRef? = null,
    ): Map<String, Long?> {
        requireWithinLimit(references.size)
        val candidates = mutableMapOf<String, List<Fingerprint>>()
        for (reference in references) {
            candidates[reference] = fingerprinter.candidates(dataType, reference)
        }
        val known = handle.independentTransaction {
            TrackedData.findSubjectNumbers(kind.id, system, candidates.values.flatten())
        }

        val found = mutableMapOf<String, Long?>()
        for ((reference, fingerprints) in candidates) {
            found[reference] = fingerprints.firstNotNullOfOrNull { known[it.key] }
        }

        val details = subjectFields(found.values.filterNotNull())
        details["kindId"] = kind.id.toString()
        details["system"] = JsonObject(mapOf("typeId" to system.typeId.toString(), "id" to system.id))
        details["dataTypeId"] = dataType.id.toString()
        details["referenceCount"] = candidates.size
        record(searcher, EventType.SEARCHED, ACTION_FIND, details, context)
        return found
    }

    private fun requireWithinLimit(count: Int) {
        require(count <= maxSubjects) { "One call may name at most $maxSubjects subjects." }
    }

    private fun subjectFields(numbers: Collection<Long>): MutableMap<String, Any?> {
        val distinct = numbers.toSortedSet()
        return mutableMapOf(SUBJECTS to rangesText(distinct), "subjectCount" to distinct.size)
    }

    // Held before anything is returned, so nobody can read or look up a reference without leaving an entry.
    private fun record(
        actor: ResourceRef,
        eventType: EventType,
        action: String,
        details: Map<String, Any?>,
        context: ResourceRef?,
    ) {
        val entry = AuditEntry(
            entryId = uuidV7(),
            chain = DataAudit.CHAIN,
            eventType = eventType,
            action = action,
            actor = actor,
            decision = AuditDecision.ALLOWED,
            occurredAt = clock.instant(),
            context = context,
            payload = JsonObject(details),
        )
        try {
            stage.hold(entry, StagedState.CONFIRMED)
        } catch (failure: Exception) {
            throw AuditUnavailableException("The call could not be recorded, so it was refused.", failure)
        }
    }

    companion object {
        const val ACTION_READ = "reference.read"
        const val ACTION_FIND = "search.references"
        private const val SUBJECTS = "subjects"
        private const val REASON = "reason"

        private val maxSubjectsSetting = Ack.int(
            "AUDIT_REFERENCE_MAX_SUBJECTS",
            10_000,
            min = 1,
            description = "Most subjects one read or lookup of subject references may name.",
        )

        fun configuredMaxSubjects(): Int {
            return maxSubjectsSetting()
        }

        /** The subject numbers an entry written by this class names. */
        fun numbersIn(payload: JsonObject?): Set<Long> {
            val text = payload?.string(SUBJECTS)
            if (text.isNullOrEmpty()) {
                return emptySet()
            }

            val numbers = mutableSetOf<Long>()
            for (part in text.split(",")) {
                val ends = part.split("-")
                for (number in ends.first().toLong()..ends.last().toLong()) {
                    numbers.add(number)
                }
            }
            return numbers
        }

        // Runs of numbers as text such as `4-9,12`, which keeps the entry small for subjects added together.
        private fun rangesText(sorted: Collection<Long>): String {
            val parts = mutableListOf<String>()
            var first: Long? = null
            var last = 0L
            for (number in sorted) {
                if (first != null && number == last + 1) {
                    last = number
                    continue
                }
                if (first != null) {
                    parts.add(rangeText(first, last))
                }
                first = number
                last = number
            }
            if (first != null) {
                parts.add(rangeText(first, last))
            }
            return parts.joinToString(",")
        }

        private fun rangeText(first: Long, last: Long): String {
            if (first == last) {
                return first.toString()
            }
            return "$first-$last"
        }
    }
}
