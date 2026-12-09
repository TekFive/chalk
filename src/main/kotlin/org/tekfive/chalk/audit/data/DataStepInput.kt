package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.inList
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.fkey
import java.util.UUID

/**
 * States that a record came out of a step that had received a field, such as a language model that was sent a
 * name and returned a summary. It makes no claim about what the step did with the field: the output may hold it,
 * a changed form of it, or nothing from it.
 */
class DataStepInput(
    val outputRecordId: UUID,
    val inputRecordId: UUID,
    val inputPath: String,
) : UuidData() {
    companion object : UuidDataTable<DataStepInput>("data_step_inputs") {
        val outputRecordId = fkey(DataStepInput::outputRecordId, DataRecord)
        val inputRecordId = fkey(DataStepInput::inputRecordId, DataRecord)
        val inputPath = column(DataStepInput::inputPath, maxSize = PATH_MAX_SIZE)

        /** The statements about outputs of steps that received any field of [recordIds]. */
        fun findOutputsOf(recordIds: Collection<UUID>): List<DataStepInput> {
            return findWhere(inputRecordId inList recordIds)
        }

        /** The statements about what the steps that produced any of [recordIds] had received. */
        fun findInputsOf(recordIds: Collection<UUID>): List<DataStepInput> {
            return findWhere(outputRecordId inList recordIds)
        }
    }
}
