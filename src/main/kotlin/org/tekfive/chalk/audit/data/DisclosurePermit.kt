package org.tekfive.chalk.audit.data

import java.util.UUID

/**
 * Proof that a disclosure was recorded before it happened. Only [DataAudit.disclose] can create one, so code that
 * sends data out and requires a permit cannot be reached without going through the audit history.
 */
class DisclosurePermit internal constructor(
    /** The entry that recorded the intent to disclose. */
    val entryId: UUID,
    /**
     * False when the entry could not be held and the data's sensitivity level allows the disclosure to go on
     * anyway.
     */
    val isRecorded: Boolean,
)

/** Thrown when a counterparty may not receive the data. [reasonCode] is the code on the denied entry. */
class DisclosureDeniedException(
    val reasonCode: String,
) : RuntimeException("The counterparty may not receive this data.")
