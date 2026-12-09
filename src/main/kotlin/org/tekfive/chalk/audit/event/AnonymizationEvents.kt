package org.tekfive.chalk.audit.event

import org.tekfive.chalk.anonymization.AnonymizationRecorder
import org.tekfive.chalk.anonymization.AnonymizationSummary
import org.tekfive.chalk.anonymization.RestoreSummary
import org.tekfive.chalk.audit.AuditUnavailableException
import org.tekfive.chalk.resource.ResourceRef
import java.util.UUID

/**
 * Writes each anonymization and each restore to the event chain. An application passes one to an anonymizer and
 * to a mapping as their recorder, which puts the ledger behind both.
 *
 * ```kotlin
 * val ledger = AnonymizationEvents(events, actor = { currentUser() })
 * val anonymizer = Anonymizer.load(classifier, profile, key, recorder = ledger)
 * val mapping = AnonymizationMapping(ledger)
 * ```
 *
 * An entry holds counts by data type and no content. When the entry cannot be held the call fails: content is
 * not handed back anonymized, and originals are not handed back restored, without a record of it.
 */
class AnonymizationEvents(
    private val events: EventAudit,
    /** Who is anonymizing or restoring. Called once for each entry, on the thread that does the work. */
    private val actor: () -> ResourceRef,
    /** What the work is part of, such as a workflow run. Called once for each entry. */
    private val context: () -> ResourceRef? = { null },
) : AnonymizationRecorder() {
    /** @throws AuditUnavailableException when the entry cannot be held. */
    override fun anonymized(summary: AnonymizationSummary) {
        val attributes = countsOf(summary.replacementsByDataType)
        attributes[PARTS] = summary.parts.toString()
        attributes[GAPS] = summary.gaps.toString()
        attributes[MAPPED] = summary.isMapped.toString()
        events.record(Occurrence(ANONYMIZED, actor(), context = context(), attributes = attributes))
    }

    /** @throws AuditUnavailableException when the entry cannot be held. */
    override fun restored(summary: RestoreSummary) {
        val attributes = countsOf(summary.restoredByDataType)
        events.record(Occurrence(RESTORED, actor(), context = context(), attributes = attributes))
    }

    /** The count of each data type under its id, and the count of them all. */
    private fun countsOf(byDataType: Map<UUID, Int>): MutableMap<String, String> {
        val attributes = LinkedHashMap<String, String>()
        attributes[VALUES] = byDataType.values.sum().toString()
        for ((dataTypeId, count) in byDataType) {
            attributes["$DATA_TYPE_PREFIX$dataTypeId"] = count.toString()
        }
        return attributes
    }

    companion object {
        /** Content was anonymized. */
        val ANONYMIZED = EventKind(
            id = UUID.fromString("8c1f2b6a-3d47-4e0b-9a52-1f6e0d7c2a01"),
            key = "anonymization.anonymized",
            name = "Content anonymized",
        )

        /**
         * Replacements were turned back into originals. It cannot be turned off, because a restore puts
         * sensitive data back in front of someone.
         */
        val RESTORED = EventKind(
            id = UUID.fromString("8c1f2b6a-3d47-4e0b-9a52-1f6e0d7c2a02"),
            key = "anonymization.restored",
            name = "Anonymized content restored",
            isAlwaysRecorded = true,
        )

        /** Both kinds, for `EventKindSetting.install` when the application starts. */
        val KINDS = listOf(ANONYMIZED, RESTORED)

        /** The attribute that holds how many values were replaced or restored. */
        const val VALUES = "values"

        /** The attribute that holds how many parts of content were handed over. */
        const val PARTS = "parts"

        /** The attribute that holds how many parts could not be examined and were replaced whole. */
        const val GAPS = "gaps"

        /** The attribute that says whether the originals were kept in a mapping. */
        const val MAPPED = "mapped"

        /** An attribute named this followed by a data type's id holds the count of that data type. */
        const val DATA_TYPE_PREFIX = "dataType."
    }
}
