package org.tekfive.chalk.audit

import com.google.crypto.tink.Aead
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import org.tekfive.ack.Ack
import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.migration.Migration
import org.tekfive.keep.migration.MigrationRunner
import java.security.GeneralSecurityException
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Holds entries as encrypted rows in the database, so they survive the loss of an application host's disk.
 *
 * Every call uses its own transaction. An entry held for a change that later rolls back must stay held until it
 * is discarded, so it cannot share the caller's transaction. A call made inside a transaction therefore uses a
 * second database connection for a moment.
 */
class DatabaseAuditStage(
    private val handle: DatabaseHandle,
    aead: Aead,
    private val clock: Clock = Clock.systemUTC(),
) : AuditStage {
    private val seal = EntrySeal(aead)

    override fun hold(entry: AuditEntry, state: StagedState) {
        val heldState = when (state) {
            StagedState.PENDING -> HeldState.PENDING
            StagedState.CONFIRMED -> HeldState.CONFIRMED
        }
        val sealed = seal.seal(entry)
        handle.independentTransaction(cache = false) {
            StagedEntries.insert {
                it[entryId] = entry.entryId
                it[StagedEntries.state] = heldState.id
                it[heldAt] = clock.instant()
                it[content] = sealed
            }
        }
    }

    override fun confirm(entryId: UUID) {
        move(HeldState.PENDING, HeldState.CONFIRMED, entryId)
    }

    override fun discard(entryId: UUID) {
        handle.independentTransaction(cache = false) {
            StagedEntries.deleteWhere { (StagedEntries.entryId eq entryId) and (state eq HeldState.PENDING.id) }
        }
    }

    override fun drain(sink: (AuditEntry) -> Unit): Int {
        val pageSize = drainPageSize()
        var delivered = 0
        while (true) {
            val page = findRows(HeldState.CONFIRMED, heldBefore = null, limit = pageSize)
            if (page.isEmpty()) {
                break
            }
            for (row in page) {
                if (deliver(row, sink)) {
                    remove(row.entryId)
                    delivered++
                } else {
                    move(HeldState.CONFIRMED, HeldState.REJECTED, row.entryId)
                }
            }
        }
        return delivered
    }

    // Returns false for an entry that cannot be written as it is. The log names the entry only, never its content.
    private fun deliver(row: StagedRow, sink: (AuditEntry) -> Unit): Boolean {
        val entry = try {
            seal.open(row.entryId, row.content)
        } catch (failure: GeneralSecurityException) {
            log.error("Staged audit entry {} cannot be decrypted and was set aside.", row.entryId, failure)
            return false
        } catch (failure: RuntimeException) {
            // Content that decrypts but does not parse will not parse on a later run either.
            log.error("Staged audit entry {} cannot be read and was set aside.", row.entryId, failure)
            return false
        }

        try {
            sink(entry)
        } catch (failure: AuditEntryRejectedException) {
            log.error("Audit entry {} was rejected and set aside.", row.entryId, failure)
            return false
        }
        return true
    }

    override fun requeueRejected(): Int {
        return handle.independentTransaction(cache = false) {
            StagedEntries.update({ StagedEntries.state eq HeldState.REJECTED.id }) {
                it[state] = HeldState.CONFIRMED.id
            }
        }
    }

    override fun backlog(): StageBacklog {
        return handle.independentTransaction(cache = false) {
            val oldest = StagedEntries.selectAll()
                .where { StagedEntries.state eq HeldState.CONFIRMED.id }
                .orderBy(StagedEntries.heldAt, SortOrder.ASC)
                .limit(1)
                .firstOrNull()
            StageBacklog(
                pending = count(HeldState.PENDING),
                confirmed = count(HeldState.CONFIRMED),
                rejected = count(HeldState.REJECTED),
                oldestConfirmedAt = oldest?.get(StagedEntries.heldAt),
            )
        }
    }

    override fun findPending(heldBefore: Instant): List<AuditEntry> {
        val entries = mutableListOf<AuditEntry>()
        for (row in findRows(HeldState.PENDING, heldBefore, limit = null)) {
            entries.add(seal.open(row.entryId, row.content))
        }
        return entries
    }

    // Entry IDs are time-ordered UUIDs, so ordering by them gives creation order.
    private fun findRows(state: HeldState, heldBefore: Instant?, limit: Int?): List<StagedRow> {
        return handle.independentTransaction(cache = false) {
            var condition = StagedEntries.state eq state.id
            if (heldBefore != null) {
                condition = condition and (StagedEntries.heldAt less heldBefore)
            }
            val query = StagedEntries.selectAll().where { condition }.orderBy(StagedEntries.entryId, SortOrder.ASC)
            if (limit != null) {
                query.limit(limit)
            }
            query.map { StagedRow(it) }
        }
    }

    private fun count(state: HeldState): Int {
        return StagedEntries.selectAll().where { StagedEntries.state eq state.id }.count().toInt()
    }

    private fun move(from: HeldState, to: HeldState, entryId: UUID) {
        handle.independentTransaction(cache = false) {
            StagedEntries.update({ (StagedEntries.entryId eq entryId) and (StagedEntries.state eq from.id) }) {
                it[state] = to.id
            }
        }
    }

    private fun remove(entryId: UUID) {
        handle.independentTransaction(cache = false) {
            StagedEntries.deleteWhere { StagedEntries.entryId eq entryId }
        }
    }

    /** Creates the stage's table. Safe to call on every start. */
    fun install() {
        val migration = object : Migration {
            override val version = 1L
            override val name = "Create the audit stage"

            override fun apply(tx: JdbcTransaction) {
                SchemaUtils.create(StagedEntries)
            }
        }
        MigrationRunner.run(handle, listOf(migration), namespace = "audit_stage")
    }

    companion object {
        private val log = LoggerFactory.getLogger(DatabaseAuditStage::class.java)

        private val drainPageSize = Ack.int(
            "AUDIT_STAGE_DRAIN_PAGE_SIZE",
            200,
            min = 1,
            description = "Staged audit entries read per query while delivering them to their chains.",
        )
    }
}

internal enum class HeldState(
    override val id: Int,
    override val displayName: String,
) : DataEnum {
    PENDING(0, "Pending"),
    CONFIRMED(1, "Confirmed"),
    REJECTED(2, "Rejected"),
    ;

    companion object : DataEnumColumnType<HeldState>()
}

private class StagedRow(row: ResultRow) {
    val entryId: UUID = row[StagedEntries.entryId]
    val content: ByteArray = row[StagedEntries.content]
}

internal object StagedEntries : Table("audit_stage_entries") {
    val entryId = javaUUID("entry_id")
    val state = integer("state_id")
    val heldAt = timestamp("held_at")
    val content = binary("content")

    override val primaryKey = PrimaryKey(entryId)

    init {
        index(false, state, entryId)
    }
}
