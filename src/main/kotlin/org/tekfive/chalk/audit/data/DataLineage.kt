package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.inList
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.fkey
import java.util.UUID

/**
 * States that one field was made from another, so data stays traceable after it is copied or transformed.
 * [scopeTypeId] and [scopeId] name the resource the derivation happened under, such as a workflow run.
 */
class DataLineage(
    val scopeTypeId: UUID,
    val scopeId: String,
    val outputRecordId: UUID,
    val outputPath: String,
    val inputRecordId: UUID,
    val inputPath: String,
    val transform: String,
) : UuidData() {
    companion object : UuidDataTable<DataLineage>("data_lineage") {
        val scopeTypeId = column(DataLineage::scopeTypeId)
        val scopeId = column(DataLineage::scopeId, maxSize = REFERENCE_MAX_SIZE)
        val outputRecordId = fkey(DataLineage::outputRecordId, DataRecord)
        val outputPath = column(DataLineage::outputPath, maxSize = PATH_MAX_SIZE)
        val inputRecordId = fkey(DataLineage::inputRecordId, DataRecord)
        val inputPath = column(DataLineage::inputPath, maxSize = PATH_MAX_SIZE)
        val transform = column(DataLineage::transform, maxSize = REFERENCE_MAX_SIZE)

        /** The links to fields made directly from any field of [recordIds]. */
        fun findDerivedFrom(recordIds: Collection<UUID>): List<DataLineage> {
            return findWhere(inputRecordId inList recordIds)
        }
    }
}
