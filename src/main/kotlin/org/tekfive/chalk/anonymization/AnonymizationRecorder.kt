package org.tekfive.chalk.anonymization

import java.util.UUID

/** What one call to an anonymizer did. It holds counts and no content. */
class AnonymizationSummary(
    /** How many parts of content, or cells of a table, were handed over. */
    val parts: Int,
    /** How many values were replaced, by the data type whose treatment was applied. */
    val replacementsByDataType: Map<UUID, Int>,
    /** How many parts could not be fully examined and were replaced whole. */
    val gaps: Int,
    /** Whether the originals were kept in a mapping, so the result can be turned back. */
    val isMapped: Boolean,
)

/** What one restore did: how many replacements were turned back into originals, by data type. */
class RestoreSummary(
    val restoredByDataType: Map<UUID, Int>,
)

/**
 * Receives a summary of each anonymization and each restore, so an application can keep them in its own history.
 * A restore puts sensitive data back, which is the event an audit most needs to show.
 *
 * A recorder is called on the thread that anonymized or restored, after the work is done. One that throws makes
 * the call fail.
 */
abstract class AnonymizationRecorder {
    abstract fun anonymized(summary: AnonymizationSummary)

    abstract fun restored(summary: RestoreSummary)
}
