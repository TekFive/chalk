package org.tekfive.chalk.classification

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/**
 * What happens to an operation on data when its audit entry cannot be held in a stage. An entry that is held is
 * always written to its chain later, so holding it is the only step that can fail the operation.
 */
enum class AuditFailureMode(
    override val id: Int,
    override val displayName: String,
    /** A higher value stops more operations. An operation over several levels uses the highest. */
    val strictness: Int,
) : DataEnum {
    /** The operation does not happen. */
    BLOCK(0, "Block", 1),

    /** The operation happens, and the missing entry is reported. */
    PROCEED(1, "Proceed", 0),
    ;

    companion object : DataEnumColumnType<AuditFailureMode>()
}
