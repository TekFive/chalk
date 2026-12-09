package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** One stored statement that a record was made from another, and how their rows line up. */
internal class StoredLink(
    val outputRecordId: UUID,
    val inputRecordId: UUID,
    val kind: RecordLinkKind,
    /** The packed row map, or null when the kind alone says how the rows line up. */
    val map: ByteArray?,
) {
    /**
     * A hash over the two records, the kind, and the map. The entry that recorded the derivation holds it, so a
     * link or map changed afterward no longer matches any entry.
     */
    val digest: String
        get() {
            val hash = MessageDigest.getInstance("SHA-256")
            hash.update("$outputRecordId:$inputRecordId:${kind.id}:".toByteArray())
            if (map != null) {
                hash.update(map)
            }
            return hash.digest().toHexString()
        }
}

/**
 * The links from a derived record to each record it was made from, one row per derivation and input record.
 * Which field was made from which is in [DataLineage]. This table says which rows.
 *
 * A link from a record to itself is not stored: fields added to a record line up with its own rows.
 */
internal object RecordLinks : Table("data_record_links") {
    val id = long("id").autoIncrement()
    val outputRecordId = javaUUID("output_record_id").references(DataRecord.id)
    val inputRecordId = javaUUID("input_record_id").references(DataRecord.id)
    val kindId = integer("kind_id")

    /** The packed [RowMap], for the kinds that need one. */
    val map = binary("map").nullable()
    val addedAt = timestamp("added_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, inputRecordId)
        index(false, outputRecordId)
    }

    /**
     * Stores a link, unless the same two records are already linked the same way with no map. A derivation
     * repeated between two records of one row then adds nothing.
     */
    fun add(link: StoredLink, at: Instant) {
        if (link.map == null && hasPlain(link)) {
            return
        }
        insert {
            it[outputRecordId] = link.outputRecordId
            it[inputRecordId] = link.inputRecordId
            it[kindId] = link.kind.id
            it[map] = link.map
            it[addedAt] = at
        }
    }

    /** The links to records made directly from any of [recordIds]. */
    fun findFrom(recordIds: Collection<UUID>): List<StoredLink> {
        return selectAll().where { inputRecordId inList recordIds }.map { stored(it) }
    }

    /** The links from any of [recordIds] to the records they were made from. */
    fun findInto(recordIds: Collection<UUID>): List<StoredLink> {
        return selectAll().where { outputRecordId inList recordIds }.orderBy(id).map { stored(it) }
    }

    /** The links from [record] to the records it was made from. */
    fun findInto(record: UUID): List<StoredLink> {
        return selectAll().where { outputRecordId eq record }.orderBy(id).map { stored(it) }
    }

    private fun hasPlain(link: StoredLink): Boolean {
        val same = (outputRecordId eq link.outputRecordId) and
            (inputRecordId eq link.inputRecordId) and
            (kindId eq link.kind.id) and
            map.isNull()
        return !selectAll().where { same }.limit(1).empty()
    }

    private fun stored(row: ResultRow): StoredLink {
        return StoredLink(row[outputRecordId], row[inputRecordId], RecordLinkKind.map(row[kindId]), row[map])
    }
}
