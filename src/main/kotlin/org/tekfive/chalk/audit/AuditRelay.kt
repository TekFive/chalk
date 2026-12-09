package org.tekfive.chalk.audit

/**
 * Moves confirmed entries from a stage into their chains. Run it on a schedule; one run delivers everything
 * waiting at that moment.
 *
 * Only one relay should drain a stage at a time. Two would still store each entry once, but could store entries
 * in a different order than they were created.
 */
class AuditRelay(
    private val stage: AuditStage,
    chains: List<AuditChain>,
    /**
     * Runs for each entry once it is in its chain, with the entry's sequence number there, for example to index it
     * for search. It can run more than once for an entry, and an exception from it leaves the entry in the stage
     * to be delivered again.
     */
    private val afterAppend: (AuditEntry, Long) -> Unit = { _, _ -> },
) {
    private val chainsByName = chains.associateBy { it.name }

    /**
     * Returns the number of entries written. When a chain cannot be reached the run stops with the exception, and
     * the undelivered entries stay in the stage for the next run. An entry that can never be written as it is gets
     * set aside in the stage, so it does not hold up the entries after it.
     */
    fun run(): Int {
        return stage.drain { entry -> write(entry) }
    }

    private fun write(entry: AuditEntry) {
        val chain = chainsByName[entry.chain] ?:
            throw AuditEntryRejectedException("No audit chain named ${entry.chain} is registered with this relay.")

        val sequence: Long
        try {
            sequence = chain.append(entry)
        } catch (failure: IllegalArgumentException) {
            // The chain refuses content it cannot hash, and would refuse it again on every later run.
            throw AuditEntryRejectedException("The audit chain ${entry.chain} cannot store this entry.", failure)
        }
        afterAppend(entry, sequence)
    }
}
