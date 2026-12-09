package org.tekfive.chalk.audit.change

import org.tekfive.chalk.resource.ResourceType
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.resource.RecordedChange
import org.tekfive.chalk.resource.RecordedTable
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.db.db

/**
 * A recorded table whose changes go to the change chain. Each change holds an entry for the chain in the same
 * transaction, so a change and its entry succeed or fail together.
 */
abstract class AuditedTable<D : UuidData>(
    name: String,
    resourceType: ResourceType,
) : RecordedTable<D>(name, resourceType) {
    override fun record(change: RecordedChange) {
        ChangeAudit.record(change)
    }

    /** See [ChangeAudit.verifyRows]. */
    fun verifyRows(chain: AuditChain): List<RowProblem> {
        return ChangeAudit.verifyRows(this, chain)
    }
}
