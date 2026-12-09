package org.tekfive.chalk.resource

import org.tekfive.jfk.JsonObject

/**
 * One change to a row of a [RecordedTable]: who made it, to what, and the values before and after.
 *
 * [payload] holds `before` and `after`, each with the changed properties only for an update, and `redacted`,
 * the names of changed properties whose values are not kept. [policyVersion] is the version of the policy the
 * change produced, for a table whose rows decide how data is handled.
 */
class RecordedChange(
    /** One of [CREATE], [UPDATE], and [DELETE]. */
    val action: String,
    val actor: ResourceRef,
    val target: ResourceRef,
    val payload: JsonObject,
    val policyVersion: Long?,
) {
    companion object {
        const val CREATE = "create"
        const val UPDATE = "update"
        const val DELETE = "delete"
    }
}

/**
 * Keeps the record of changes to recorded tables. An application supplies one, so the record goes into whatever
 * history that application keeps.
 */
abstract class ChangeRecorder {
    /**
     * Called inside the transaction that makes [change]. Throw when the record cannot be kept: the change is then
     * rolled back.
     */
    abstract fun record(change: RecordedChange)
}
