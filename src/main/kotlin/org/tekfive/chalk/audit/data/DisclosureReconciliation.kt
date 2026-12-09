package org.tekfive.chalk.audit.data

import org.slf4j.LoggerFactory
import org.tekfive.ack.Ack
import org.tekfive.keep.db.DatabaseHandle
import java.time.Clock
import java.time.Duration

/**
 * Finds disclosures that were started and never got an outcome, which happens when a process stops between
 * recording its intent to send and recording how the send ended.
 *
 * It only reports. Nothing here can know whether the data left, so it never records an outcome of its own.
 */
class DisclosureReconciliation(
    private val handle: DatabaseHandle,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Returns the disclosures still unresolved after the grace period and logs each one. */
    fun run(): List<UnresolvedDisclosure> {
        val cutoff = clock.instant().minus(Duration.ofSeconds(graceSeconds().toLong()))
        val unresolved = handle.independentTransaction(cache = false) { DataDisclosures.findUnresolved(cutoff) }
        for (disclosure in unresolved) {
            log.warn(
                "Disclosure {} started at {} has no recorded outcome. Treat the data as sent.",
                disclosure.intentEntryId,
                disclosure.startedAt,
            )
        }
        return unresolved
    }

    companion object {
        private val log = LoggerFactory.getLogger(DisclosureReconciliation::class.java)

        private val graceSeconds = Ack.int(
            "DATA_AUDIT_DISCLOSURE_GRACE_SECONDS",
            300,
            min = 1,
            description = "Seconds a disclosure may go without a recorded outcome before it is reported.",
        )
    }
}
