package org.tekfive.chalk.audit.change

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.tekfive.keep.db.db
import java.time.Instant
import java.util.UUID

/**
 * One row per change entry, written in the same transaction as the change. A committed marker proves the change
 * committed, which is how recovery decides what to do with an entry a crash left pending.
 */
internal object ChangeMarkers : Table("change_audit_markers") {
    val entryId = javaUUID("entry_id")
    val addedAt = timestamp("added_at").index("change_audit_markers_added_at_ix")

    override val primaryKey = PrimaryKey(entryId)

    fun add(entryId: UUID, addedAt: Instant) {
        db {
            insert { statement ->
                statement[ChangeMarkers.entryId] = entryId
                statement[ChangeMarkers.addedAt] = addedAt
            }
        }
    }

    /**
     * Returns true when the change that wrote [entryId] committed. Blocks while that change's transaction is still
     * open, so an entry is never judged before its change has ended.
     */
    fun isCommitted(entryId: UUID): Boolean {
        return db {
            val claimed = insertIgnore { statement ->
                statement[ChangeMarkers.entryId] = entryId
                statement[ChangeMarkers.addedAt] = Instant.EPOCH
            }
            if (claimed.insertedCount == 0) {
                true
            } else {
                deleteWhere { ChangeMarkers.entryId eq entryId }
                false
            }
        }
    }

    fun removeAddedBefore(cutoff: Instant): Int {
        return db { deleteWhere { addedAt less cutoff } }
    }
}
