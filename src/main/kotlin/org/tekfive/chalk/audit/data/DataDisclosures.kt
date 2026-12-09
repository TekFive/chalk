package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.UUID

/**
 * One row per disclosure that was started, and how it ended once that is known. It repeats what the chain's
 * entries say and can be rebuilt from them. A row with no outcome is a disclosure whose result is unknown.
 */
internal object DataDisclosures : Table("data_disclosures") {
    private const val OUTCOME_MAX_SIZE = 64

    val intentEntryId = javaUUID("intent_entry_id")
    val startedAt = long("started_at")
    val outcome = varchar("outcome", OUTCOME_MAX_SIZE).nullable()

    override val primaryKey = PrimaryKey(intentEntryId)

    fun start(entryId: UUID, at: Instant) {
        insertIgnore {
            it[intentEntryId] = entryId
            it[startedAt] = at.toEpochMilli()
        }
    }

    fun end(entryId: UUID, at: Instant, action: String) {
        // The intent may never have been held, when its level let the disclosure go on without it.
        start(entryId, at)
        update({ intentEntryId eq entryId }) { it[outcome] = action }
    }

    /** Drops the rows of the intents in [entryIds] whose outcome is known. An unknown outcome is still reported. */
    fun forget(entryIds: Collection<UUID>) {
        deleteWhere { (intentEntryId inList entryIds) and outcome.isNotNull() }
    }

    fun findUnresolved(startedBefore: Instant): List<UnresolvedDisclosure> {
        val rows = selectAll().where { outcome.isNull() and (startedAt less startedBefore.toEpochMilli()) }
        return rows.map { UnresolvedDisclosure(it[intentEntryId], Instant.ofEpochMilli(it[startedAt])) }
    }

    /** The members of [entryIds] that are intents with no outcome. */
    fun findUnresolvedAmong(entryIds: Collection<UUID>): Set<UUID> {
        if (entryIds.isEmpty()) {
            return emptySet()
        }
        val rows = selectAll().where { outcome.isNull() and (intentEntryId inList entryIds) }
        return rows.map { it[intentEntryId] }.toSet()
    }
}

/** A disclosure that was started and has no recorded outcome. Treat the data as sent. */
class UnresolvedDisclosure(
    val intentEntryId: UUID,
    val startedAt: Instant,
)
