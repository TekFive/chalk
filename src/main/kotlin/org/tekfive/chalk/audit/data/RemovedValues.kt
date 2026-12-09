package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.util.UUID

/** Rows of a record whose value at one path was taken out at one moment. */
internal class RemovedValue(
    val field: FieldRef,
    val rows: RowSet,
    val removedAt: Instant,
)

/**
 * The rows of a record whose value at a path was taken out while other rows kept theirs, one row here for each
 * removal. A value taken out of every row at once is not listed: its field has an end time instead.
 */
internal object RemovedValues : Table("data_removed_values") {
    val id = long("id").autoIncrement()
    val recordId = javaUUID("record_id").references(DataRecord.id)
    val path = varchar("path", PATH_MAX_SIZE)

    /** The rows, as [RowSet.toText] writes them. */
    val rows = text("rows")
    val removedAt = timestamp("removed_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, recordId)
    }

    fun add(field: FieldRef, removed: RowSet, at: Instant) {
        insert {
            it[recordId] = field.recordId
            it[path] = field.path
            it[rows] = removed.toText()
            it[removedAt] = at
        }
    }

    /** Every removal from any of [recordIds], oldest first. */
    fun find(recordIds: Collection<UUID>): List<RemovedValue> {
        if (recordIds.isEmpty()) {
            return emptyList()
        }
        val stored = selectAll().where { recordId inList recordIds }.orderBy(id)
        return stored.map { RemovedValue(FieldRef(it[recordId], it[path]), RowSet.parse(it[rows]), it[removedAt]) }
    }

    /** The rows of [recordIds] that have no value now, by field. */
    fun findRows(recordIds: Collection<UUID>): Map<FieldRef, RowSet> {
        val removed = mutableMapOf<FieldRef, RowSet>()
        for (removal in find(recordIds)) {
            val before = removed[removal.field]
            removed[removal.field] = before?.union(removal.rows) ?: removal.rows
        }
        return removed
    }

    /** Drops the removals of [field], for a field whose rows all have a value again. */
    fun forget(field: FieldRef) {
        deleteWhere { (recordId eq field.recordId) and (path eq field.path) }
    }
}
