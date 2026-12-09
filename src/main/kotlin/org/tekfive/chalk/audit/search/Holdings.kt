package org.tekfive.chalk.audit.search

import org.tekfive.chalk.audit.data.DataSubject
import org.tekfive.chalk.audit.data.RowSet
import java.util.UUID

/** The rows of one field a holder has: [rows], or with [isAllBut] every row of the record except [rows]. */
private class HeldRows(
    val isAllBut: Boolean,
    val rows: RowSet,
)

/**
 * What a holder has after a history of receiving, making, and releasing data, kept by record, field, and row.
 * Apply the entries oldest first.
 */
internal class Holdings {
    private val held = LinkedHashMap<UUID, MutableMap<String, HeldRows>>()

    /** The records whose row count [subjects] needs, because some of their rows were released. */
    val partlyReleasedRecordIds: Set<UUID>
        get() {
            val recordIds = mutableSetOf<UUID>()
            for ((recordId, fields) in held) {
                if (fields.values.any { it.isAllBut && !it.rows.isEmpty }) {
                    recordIds.add(recordId)
                }
            }
            return recordIds
        }

    fun add(subject: DataSubject) {
        val fields = held.getOrPut(subject.recordId) { LinkedHashMap() }
        for (path in subject.paths) {
            val before = fields[path]
            fields[path] = when {
                subject.rows == null -> HeldRows(isAllBut = true, NO_ROWS)
                before == null -> HeldRows(isAllBut = false, subject.rows)
                before.isAllBut -> HeldRows(isAllBut = true, before.rows.minus(subject.rows))
                else -> HeldRows(isAllBut = false, before.rows.union(subject.rows))
            }
        }
    }

    /**
     * Takes [subject] out. With [isWholeRecord] it covers every field held of the record, including one removed
     * from the record since it was received.
     */
    fun remove(subject: DataSubject, isWholeRecord: Boolean) {
        val fields = held[subject.recordId] ?:
            return

        if (isWholeRecord && subject.rows == null) {
            held.remove(subject.recordId)
            return
        }
        val paths = if (isWholeRecord) {
            fields.keys.toList()
        } else {
            subject.paths
        }
        for (path in paths) {
            val before = fields[path]
            if (before == null || subject.rows == null) {
                fields.remove(path)
            } else if (before.isAllBut) {
                fields[path] = HeldRows(isAllBut = true, before.rows.union(subject.rows))
            } else {
                fields[path] = HeldRows(isAllBut = false, before.rows.minus(subject.rows))
            }
        }
    }

    /**
     * What is held, one subject for each record and set of rows. [rowCounts] gives the row count of every record
     * in [partlyReleasedRecordIds].
     */
    fun subjects(rowCounts: Map<UUID, Int>): List<DataSubject> {
        val subjects = mutableListOf<DataSubject>()
        for ((recordId, fields) in held) {
            val pathsByRows = LinkedHashMap<RowSet?, MutableSet<String>>()
            for ((path, rows) in fields) {
                val remaining = when {
                    !rows.isAllBut -> rows.rows
                    rows.rows.isEmpty -> null
                    else -> RowSet.all(rowCounts.getValue(recordId)).minus(rows.rows)
                }
                if (remaining == null || !remaining.isEmpty) {
                    pathsByRows.getOrPut(remaining) { mutableSetOf() }.add(path)
                }
            }
            for ((rows, paths) in pathsByRows) {
                subjects.add(DataSubject(recordId, paths, rows))
            }
        }
        return subjects
    }

    private companion object {
        val NO_ROWS = RowSet.of()
    }
}
