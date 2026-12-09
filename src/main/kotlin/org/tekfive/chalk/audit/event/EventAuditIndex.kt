package org.tekfive.chalk.audit.event

import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.EventType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.tekfive.keep.db.DatabaseHandle
import java.util.UUID

/**
 * The fingerprints of the searchable attributes of each event entry, so entries can be found by an attribute
 * value. It repeats what the entries' payloads say and can be rebuilt from them.
 */
internal object EventAttributeFingerprints : Table("event_attribute_fingerprints") {
    val entryId = javaUUID("entry_id")
    val attribute = varchar("attribute", ATTRIBUTE_MAX_SIZE)
    val keyVersion = integer("key_version")
    val hash = binary("hash", AttributeFingerprinter.HASH_BYTES)

    override val primaryKey = PrimaryKey(entryId, attribute, keyVersion)

    init {
        index(false, attribute, keyVersion, hash)
    }

    private const val ATTRIBUTE_MAX_SIZE = 64
}

/**
 * Makes event entries searchable by attribute value once they are in their chain. Pass [index] to the relay as
 * its after-append step, and [forget] to the pruner as its last step. An entry delivered twice is indexed once.
 */
class EventAuditIndex(private val handle: DatabaseHandle) {
    fun index(entry: AuditEntry) {
        // A search entry on this chain also carries fingerprints: those of the value searched for.
        if (entry.chain != EventAudit.CHAIN || entry.eventType != EventType.OCCURRED) {
            return
        }
        val fingerprints = EventPayload.fingerprints(entry.payload)
        if (fingerprints.isEmpty()) {
            return
        }

        handle.independentTransaction(cache = false) {
            for (fingerprint in fingerprints) {
                EventAttributeFingerprints.insertIgnore {
                    it[entryId] = entry.entryId
                    it[attribute] = fingerprint.attribute
                    it[keyVersion] = fingerprint.keyVersion
                    it[hash] = fingerprint.hash
                }
            }
        }
    }

    /** Drops the index rows of entries whose payloads were removed. */
    fun forget(entryIds: List<UUID>) {
        if (entryIds.isEmpty()) {
            return
        }
        handle.independentTransaction(cache = false) {
            EventAttributeFingerprints.deleteWhere { entryId inList entryIds }
        }
    }

    /** The entries that carry one of [candidates] as a fingerprint. */
    fun findEntryIds(candidates: List<AttributeFingerprint>): Set<UUID> {
        return handle.independentTransaction(cache = false) {
            val entryIds = mutableSetOf<UUID>()
            for (candidate in candidates) {
                val rows = EventAttributeFingerprints.selectAll().where {
                    (EventAttributeFingerprints.attribute eq candidate.attribute) and
                        (EventAttributeFingerprints.keyVersion eq candidate.keyVersion) and
                        (EventAttributeFingerprints.hash eq candidate.hash)
                }
                for (row in rows) {
                    entryIds.add(row[EventAttributeFingerprints.entryId])
                }
            }
            entryIds
        }
    }

    /** Every key version a fingerprint of [attribute] was stored under. */
    fun findKeyVersions(attribute: String): Set<Int> {
        return handle.independentTransaction(cache = false) {
            val rows = EventAttributeFingerprints.select(EventAttributeFingerprints.keyVersion)
                .where { EventAttributeFingerprints.attribute eq attribute }
                .withDistinct()
            rows.map { it[EventAttributeFingerprints.keyVersion] }.toSet()
        }
    }
}
