package org.tekfive.chalk.audit.data

import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.DataType
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.greater
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.data.UuidDataJoinTable
import org.tekfive.keep.data.UuidDataTable
import org.tekfive.keep.data.column
import org.tekfive.keep.data.fkey
import java.time.Instant
import java.util.UUID

/**
 * One piece of source data brought into the system, such as one patient record from one import. It stands for
 * the data in the audit history and holds none of it.
 *
 * A record can also stand for many rows of one shape, such as a batch of a large load. Its fields are then the
 * columns every row has, stated once.
 *
 * The same person arriving twice makes two records. A shared fingerprint links them at search time.
 */
class DataRecord(
    val sourceTypeId: UUID,
    val sourceId: String,
    /** False when the data could not be fully classified. Such a record is handled at the strictest level. */
    var complete: Boolean,
    val addedAt: Instant,
    /** How many rows the record stands for. One for a single piece of data. */
    val rowCount: Int = 1,
    /**
     * The earliest moment what is tracked about the record may be removed. Every operation on the record moves
     * it to after the moment that operation's entry may lose its detail. Null keeps the tracking for good.
     */
    var keepUntil: Instant? = null,
) : UuidData() {
    val hasSeveralRows: Boolean
        get() = rowCount > 1

    companion object : UuidDataTable<DataRecord>("data_records") {
        val sourceTypeId = column(DataRecord::sourceTypeId)
        val sourceId = column(DataRecord::sourceId, maxSize = REFERENCE_MAX_SIZE)
        val complete = column(DataRecord::complete)
        val addedAt = column(DataRecord::addedAt)
        val rowCount = column(DataRecord::rowCount)
        val keepUntil = column(DataRecord::keepUntil)

        init {
            index(false, sourceTypeId, sourceId)
            index(false, keepUntil)
            check("data_records_row_count_check") { rowCount greater 0 }
        }
    }
}

/**
 * States that the value at [path] in a record is of a data type. A path with two data types has two rows.
 *
 * A row is kept after its value is removed from the record, so the history of the field stays readable.
 */
class DataRecordField(
    val recordId: UUID,
    val path: String,
    val dataTypeId: UUID,
    /** When the value was taken out of the record. Null while the record still has it. */
    var removedAt: Instant? = null,
) : UuidData() {
    companion object : UuidDataTable<DataRecordField>("data_record_fields") {
        val recordId = fkey(DataRecordField::recordId, DataRecord)
        val path = column(DataRecordField::path, maxSize = PATH_MAX_SIZE)

        // A data type in use cannot be deleted, or the record's sensitivity level could no longer be worked out.
        val dataTypeId = fkey(DataRecordField::dataTypeId, DataType, onDelete = ReferenceOption.RESTRICT)
        val removedAt = column(DataRecordField::removedAt)

        init {
            uniqueIndex("data_record_fields_record_path_type_ix", recordId, path, dataTypeId)
        }
    }
}

object DataRecordLabels : UuidDataJoinTable<DataRecord, DataLabel>(
    name = "data_record_labels",
    tableA = DataRecord,
    tableB = DataLabel,
    columnAName = "record_id",
    columnBName = "label_id",
)

internal const val REFERENCE_MAX_SIZE = 255
internal const val PATH_MAX_SIZE = 1024
