package org.tekfive.chalk.audit.data

import java.util.UUID

/**
 * The part of a record an operation touched. An empty [paths] means every field the record has at that moment.
 * [rows] names the rows the operation covered, for a record of several rows. Null means every row.
 */
data class DataSubject(
    val recordId: UUID,
    val paths: Set<String> = emptySet(),
    val rows: RowSet? = null,
)

/** One field of one record. */
data class FieldRef(
    val recordId: UUID,
    val path: String,
)

/** States that the field at [outputPath] was made from [input] by [transform], such as `copy` or `birth-year`. */
data class LineageEdge(
    val outputPath: String,
    val input: FieldRef,
    val transform: String,
)
