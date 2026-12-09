package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ResourceType
import org.tekfive.chalk.resource.ChangeRecorder
import org.tekfive.chalk.resource.RecordedChange
import org.tekfive.chalk.resource.RecordedTable
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.tekfive.keep.data.UuidData
import org.tekfive.keep.db.db

/**
 * A table whose rows decide how data is handled: data types, labels, sensitivity levels, rules, and counterparty
 * ratings. Every change to one names who made it, gives the policy its next version, and is handed to
 * [PolicyChanges] with that version.
 */
abstract class PolicyTable<D : UuidData>(
    name: String,
    resourceType: ResourceType,
) : RecordedTable<D>(name, resourceType) {
    override fun record(change: RecordedChange) {
        PolicyChanges.record(change)
    }

    override fun policyVersionAfterChange(): Long? {
        return PolicyVersion.advance()
    }
}

/**
 * Where the policy tables send the record of each change. The application names a recorder once, when it starts,
 * so policy changes go into the history that application keeps.
 */
object PolicyChanges {
    @Volatile
    private var recorder: ChangeRecorder? = null

    /** Sends every later policy change to [recorder], in place of any recorder named before. */
    fun recordWith(recorder: ChangeRecorder) {
        this.recorder = recorder
    }

    /** Stops recording. The policy then cannot be changed until a recorder is named again. */
    fun stopRecording() {
        recorder = null
    }

    /** @throws IllegalStateException when no recorder is named, so the policy is never changed unrecorded. */
    internal fun record(change: RecordedChange) {
        val active = checkNotNull(recorder) { "No recorder of policy changes is named, so the policy cannot be changed." }
        active.record(change)
    }
}

/**
 * Counts the changes made to the policy. A data audit entry records the version in force when its event happened,
 * so the rules behind a past decision can be read back from the change chain.
 */
object PolicyVersion {
    private const val ROW_ID = 1

    /** Moves the policy to its next version and returns it. Call inside the transaction that changes the policy. */
    fun advance(): Long {
        return db {
            PolicyVersions.update({ PolicyVersions.id eq ROW_ID }) { it[version] = version + 1L }
            read(lock = false)
        }
    }

    /**
     * The version now in force. It holds off policy changes until the caller's transaction ends, so the
     * definitions read in that transaction are the ones of this version.
     */
    fun current(): Long {
        return db { read(lock = true) }
    }

    private fun read(lock: Boolean): Long {
        val query = PolicyVersions.selectAll().where { PolicyVersions.id eq ROW_ID }
        if (lock) {
            query.forUpdate(ForUpdateOption.PostgreSQL.ForShare())
        }
        val row = query.singleOrNull()
        checkNotNull(row) { "The policy version row is missing. Install the classification schema." }
        return row[PolicyVersions.version]
    }

    internal fun createRow() {
        PolicyVersions.insert {
            it[id] = ROW_ID
            it[version] = 0L
        }
    }
}

internal object PolicyVersions : Table("classification_policy_version") {
    val id = integer("id")
    val version = long("version")

    override val primaryKey = PrimaryKey(id)
}
