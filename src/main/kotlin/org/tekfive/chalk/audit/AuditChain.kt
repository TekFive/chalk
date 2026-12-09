package org.tekfive.chalk.audit

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.resource.ResourceType
import org.tekfive.chalk.resource.ResourceRef
import com.google.crypto.tink.Aead
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.tekfive.ack.Ack
import org.tekfive.jfk.Json
import org.tekfive.jfk.JsonObject
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.lock.TransactionLocks
import org.tekfive.keep.migration.Migration
import org.tekfive.keep.migration.MigrationRunner
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

/**
 * One append-only audit history. Each entry's hash covers the entry before it, so an entry that is edited,
 * removed, or reordered no longer matches the entries after it.
 *
 * The hash chain alone does not stop someone who can rewrite the whole table and recompute every hash. That needs
 * a copy of the latest hash kept somewhere they cannot reach.
 */
class AuditChain(
    val name: String,
    private val handle: DatabaseHandle,
    private val aead: Aead,
) {
    init {
        // The name becomes part of table and trigger names.
        require(NAME_PATTERN.matches(name)) { "An audit chain name is lowercase letters, digits, and underscores." }
    }

    internal val entries = AuditEntryTable(name)
    internal val payloads = AuditPayloadTable(name)
    private val random = SecureRandom()

    /**
     * Writes [entry] as the next entry of this chain and returns its sequence number. An entry already stored is
     * left as it is and its existing sequence number is returned, so a stage can deliver an entry twice.
     */
    fun append(entry: AuditEntry): Long {
        require(entry.chain == name) { "Audit entry ${entry.entryId} belongs to another chain." }

        return handle.independentTransaction(cache = false) {
            // One writer at a time, so two entries never claim the same place in the chain.
            TransactionLocks.acquire("$LOCK_PREFIX$name")

            val stored = entries.selectAll().where { entries.entryId eq entry.entryId }.firstOrNull()
            if (stored != null) {
                stored[entries.sequence]
            } else {
                insert(entry)
            }
        }
    }

    private fun insert(entry: AuditEntry): Long {
        val head = entries.selectAll().orderBy(entries.sequence, SortOrder.DESC).limit(1).firstOrNull()
        var sequence = FIRST_SEQUENCE
        var previousHash = GENESIS_HASH
        if (head != null) {
            sequence = head[entries.sequence] + 1
            previousHash = head[entries.hash]
        }

        val payload = entry.payload
        val salt = ByteArray(SALT_BYTES)
        var contentHash: ByteArray? = null
        if (payload != null) {
            random.nextBytes(salt)
            contentHash = contentHash(salt, payload)
        }

        val writtenAt = Instant.now().toEpochMilli()
        val header = StoredHeader(entry.headerFields(), sequence, writtenAt, previousHash, contentHash)
        val hash = header.hash()

        entries.insert {
            it[entries.sequence] = sequence
            it[entryId] = entry.entryId
            it[eventType] = entry.eventType.id
            it[action] = entry.action
            it[actorTypeId] = entry.actor.typeId
            it[actorId] = entry.actor.id
            it[contextTypeId] = entry.context?.typeId
            it[contextId] = entry.context?.id
            it[targetTypeId] = entry.target?.typeId
            it[targetId] = entry.target?.id
            it[counterpartyTypeId] = entry.counterparty?.typeId
            it[counterpartyId] = entry.counterparty?.id
            it[decision] = entry.decision.id
            it[reasonCode] = entry.reasonCode
            it[policyVersion] = entry.policyVersion
            it[actionId] = entry.actionId
            it[kindId] = entry.kindId
            it[failureMode] = entry.failureMode?.id
            it[retainUntil] = entry.retainUntil?.toEpochMilli()
            it[occurredAt] = entry.occurredAt.toEpochMilli()
            it[entries.writtenAt] = writtenAt
            it[entries.contentHash] = contentHash
            it[entries.previousHash] = previousHash
            it[entries.hash] = hash
        }
        if (payload != null) {
            val sealed = aead.encrypt(CanonicalJson.encode(payload), associatedData(entry.entryId))
            payloads.insert {
                it[payloads.sequence] = sequence
                it[payloads.salt] = salt
                it[content] = sealed
            }
        }
        return sequence
    }

    /**
     * Recomputes every hash from the first entry and reports the first entry that does not match. Reads the
     * whole chain, so the cost grows with its length.
     *
     * With [headersOnly] no payload is read or decrypted. The link from each entry to the one before it and every
     * header field are still checked, which is all an assessor without the key can check.
     */
    fun verify(headersOnly: Boolean = false): AuditVerification {
        val limit = verifyPageSize()
        var expectedSequence = FIRST_SEQUENCE
        var expectedPreviousHash = GENESIS_HASH

        while (true) {
            val after = expectedSequence - 1
            val page = handle.independentTransaction(cache = false) {
                val rows = entries.selectAll().where { entries.sequence greater after }
                rows.orderBy(entries.sequence).limit(limit).toList()
            }
            for (row in page) {
                val sequence = row[entries.sequence]
                val problem = problemWith(row, expectedSequence, expectedPreviousHash, headersOnly)
                if (problem != null) {
                    return AuditVerification.Broken(sequence, problem)
                }
                expectedSequence = sequence + 1
                expectedPreviousHash = row[entries.hash]
            }
            if (page.size < limit) {
                break
            }
        }
        return AuditVerification.Intact(expectedSequence - FIRST_SEQUENCE, expectedPreviousHash)
    }

    private fun problemWith(
        row: ResultRow,
        expectedSequence: Long,
        expectedPreviousHash: ByteArray,
        headersOnly: Boolean,
    ): String? {
        val sequence = row[entries.sequence]
        if (sequence != expectedSequence) {
            return "Entry $expectedSequence is missing."
        }
        if (!row[entries.previousHash].contentEquals(expectedPreviousHash)) {
            return "The entry does not follow the entry before it."
        }

        val entry = read(row, payload = null)
        val contentHash = row[entries.contentHash]
        val writtenAt = row[entries.writtenAt]
        val header = StoredHeader(entry.headerFields(), sequence, writtenAt, expectedPreviousHash, contentHash)
        if (!header.hash().contentEquals(row[entries.hash])) {
            return "The entry was changed after it was written."
        }
        if (headersOnly) {
            return null
        }
        return payloadProblem(entry.entryId, sequence, contentHash)
    }

    // A payload may have been removed on purpose after its retention period, so only a present payload is checked.
    private fun payloadProblem(entryId: UUID, sequence: Long, contentHash: ByteArray?): String? {
        val stored = handle.independentTransaction(cache = false) {
            payloads.selectAll().where { payloads.sequence eq sequence }.firstOrNull()
        }
        if (stored == null) {
            return null
        }
        if (contentHash == null) {
            return "The entry has a payload it was not written with."
        }

        val payload = try {
            openPayload(entryId, stored[payloads.content])
        } catch (_: GeneralSecurityException) {
            // Decryption is bound to the entry ID, so this is another entry's payload or altered bytes.
            return "The entry's payload does not belong to it."
        }
        if (!contentHash(stored[payloads.salt], payload).contentEquals(contentHash)) {
            return "The entry's payload was changed after it was written."
        }
        return null
    }

    /** The last entry's place and hash, which is what a checkpoint records. An empty chain has sequence 0. */
    fun head(): ChainHead {
        return handle.independentTransaction(cache = false) {
            val last = entries.selectAll().orderBy(entries.sequence, SortOrder.DESC).limit(1).firstOrNull()
            if (last == null) {
                ChainHead(name, FIRST_SEQUENCE - 1, GENESIS_HASH)
            } else {
                ChainHead(name, last[entries.sequence], last[entries.hash])
            }
        }
    }

    /** The stored hash of the entry at [sequence], or null when the chain has no such entry. */
    fun hashAt(sequence: Long): ByteArray? {
        if (sequence == FIRST_SEQUENCE - 1) {
            return GENESIS_HASH
        }
        return handle.independentTransaction(cache = false) {
            entries.selectAll().where { entries.sequence eq sequence }.firstOrNull()?.get(entries.hash)
        }
    }

    /**
     * The entries of [eventTypes] that happened before [before] and still have a payload, oldest first, at most
     * [limit] of them.
     */
    fun findWithPayload(eventTypes: Set<EventType>, before: Instant, limit: Int): List<ChainedEntry> {
        return handle.independentTransaction(cache = false) {
            val rows = entries.join(payloads, JoinType.INNER, entries.sequence, payloads.sequence)
                .select(entries.columns)
                .where {
                    (entries.eventType inList eventTypes.map { it.id }) and
                        (entries.occurredAt less before.toEpochMilli())
                }
                .orderBy(entries.sequence, SortOrder.ASC)
                .limit(limit)

            val found = mutableListOf<ChainedEntry>()
            for (row in rows) {
                val writtenAt = Instant.ofEpochMilli(row[entries.writtenAt])
                found.add(ChainedEntry(row[entries.sequence], read(row, payload = null), writtenAt))
            }
            found
        }
    }

    /**
     * Removes the payloads of the entries at [sequences] and returns how many were removed. The entries stay, and
     * the chain still verifies, because each entry's hash covers a hash of its payload and not the payload.
     */
    fun removePayloads(sequences: Collection<Long>): Int {
        if (sequences.isEmpty()) {
            return 0
        }
        return handle.independentTransaction(cache = false) {
            payloads.deleteWhere { payloads.sequence inList sequences }
        }
    }

    /** Reads one entry with its payload, or null when the chain has no entry at [sequence]. */
    fun find(sequence: Long): AuditEntry? {
        return handle.independentTransaction(cache = false) {
            val row = entries.selectAll().where { entries.sequence eq sequence }.firstOrNull()
            if (row == null) {
                null
            } else {
                val stored = payloads.selectAll().where { payloads.sequence eq sequence }.firstOrNull()
                val payload = stored?.let { openPayload(row[entries.entryId], it[payloads.content]) }
                read(row, payload)
            }
        }
    }

    /**
     * Reads the entries that match [filter], oldest first, starting after [afterSequence] and returning at most
     * [limit]. Pass the last sequence returned to read the next page.
     */
    fun findEntries(filter: AuditFilter, afterSequence: Long = 0, limit: Int): List<ChainedEntry> {
        return handle.independentTransaction(cache = false) {
            val rows = entries.selectAll()
                .where { conditions(filter, afterSequence) }
                .orderBy(entries.sequence, SortOrder.ASC)
                .limit(limit)
                .toList()

            val found = mutableListOf<ChainedEntry>()
            for (row in rows) {
                found.add(chained(row))
            }
            found
        }
    }

    /**
     * The entry that matches [filter] and was written last, or null when none matches. It reads one entry however
     * many match.
     */
    fun findLastEntry(filter: AuditFilter): ChainedEntry? {
        return handle.independentTransaction(cache = false) {
            val row = entries.selectAll()
                .where { conditions(filter, afterSequence = 0) }
                .orderBy(entries.sequence, SortOrder.DESC)
                .limit(1)
                .firstOrNull()
            if (row == null) {
                null
            } else {
                chained(row)
            }
        }
    }

    private fun chained(row: ResultRow): ChainedEntry {
        val sequence = row[entries.sequence]
        val stored = payloads.selectAll().where { payloads.sequence eq sequence }.firstOrNull()
        val payload = stored?.let { openPayload(row[entries.entryId], it[payloads.content]) }
        val writtenAt = Instant.ofEpochMilli(row[entries.writtenAt])
        return ChainedEntry(sequence, read(row, payload), writtenAt)
    }

    private fun conditions(filter: AuditFilter, afterSequence: Long): Op<Boolean> {
        var condition: Op<Boolean> = entries.sequence greater afterSequence
        if (filter.actor != null) {
            condition = condition and
                (entries.actorTypeId eq filter.actor.typeId) and
                (entries.actorId eq filter.actor.id)
        }
        if (filter.target != null) {
            condition = condition and
                (entries.targetTypeId eq filter.target.typeId) and
                (entries.targetId eq filter.target.id)
        }
        if (filter.targetType != null) {
            condition = condition and (entries.targetTypeId eq filter.targetType.id)
        }
        if (filter.context != null) {
            condition = condition and
                (entries.contextTypeId eq filter.context.typeId) and
                (entries.contextId eq filter.context.id)
        }
        if (filter.counterparty != null) {
            condition = condition and
                (entries.counterpartyTypeId eq filter.counterparty.typeId) and
                (entries.counterpartyId eq filter.counterparty.id)
        }
        if (filter.entryIds != null) {
            condition = condition and (entries.entryId inList filter.entryIds)
        }
        if (filter.kindId != null) {
            condition = condition and (entries.kindId eq filter.kindId)
        }
        if (filter.eventTypes.isNotEmpty()) {
            condition = condition and (entries.eventType inList filter.eventTypes.map { it.id })
        }
        if (filter.decision != null) {
            condition = condition and (entries.decision eq filter.decision.id)
        }
        if (filter.from != null) {
            condition = condition and (entries.occurredAt greaterEq filter.from.toEpochMilli())
        }
        if (filter.until != null) {
            condition = condition and (entries.occurredAt lessEq filter.until.toEpochMilli())
        }
        if (filter.maxPolicyVersion != null) {
            condition = condition and (entries.policyVersion lessEq filter.maxPolicyVersion)
        }
        return condition
    }

    private fun read(row: ResultRow, payload: JsonObject?): AuditEntry {
        val failureModeId = row[entries.failureMode]
        val failureMode = if (failureModeId == null) {
            null
        } else {
            AuditFailureMode.findById(failureModeId)
        }

        return AuditEntry(
            entryId = row[entries.entryId],
            chain = name,
            eventType = EventType.findById(row[entries.eventType]),
            action = row[entries.action],
            actor = ResourceRef(row[entries.actorTypeId], row[entries.actorId]),
            decision = AuditDecision.findById(row[entries.decision]),
            occurredAt = Instant.ofEpochMilli(row[entries.occurredAt]),
            context = ref(row[entries.contextTypeId], row[entries.contextId]),
            target = ref(row[entries.targetTypeId], row[entries.targetId]),
            counterparty = ref(row[entries.counterpartyTypeId], row[entries.counterpartyId]),
            reasonCode = row[entries.reasonCode],
            policyVersion = row[entries.policyVersion],
            actionId = row[entries.actionId],
            kindId = row[entries.kindId],
            failureMode = failureMode,
            retainUntil = row[entries.retainUntil]?.let { Instant.ofEpochMilli(it) },
            payload = payload,
        )
    }

    private fun ref(typeId: UUID?, id: String?): ResourceRef? {
        if (typeId == null || id == null) {
            return null
        }
        return ResourceRef(typeId, id)
    }

    private fun openPayload(entryId: UUID, sealed: ByteArray): JsonObject {
        val json = aead.decrypt(sealed, associatedData(entryId))
        return Json.parse(String(json, Charsets.UTF_8)).reqObj
    }

    // The salt stops a short or predictable payload from being guessed from its hash once the payload is removed.
    private fun contentHash(salt: ByteArray, payload: JsonObject): ByteArray {
        val digest = MessageDigest.getInstance(HASH_ALGORITHM)
        digest.update(salt)
        return digest.digest(CanonicalJson.encode(payload))
    }

    private fun associatedData(entryId: UUID): ByteArray {
        return entryId.toString().toByteArray(Charsets.UTF_8)
    }

    /** Creates this chain's tables and the triggers that keep them append-only. Safe to call on every start. */
    fun install() {
        val migration = object : Migration {
            override val version = 1L
            override val name = "Create the ${this@AuditChain.name} audit chain"

            override fun apply(tx: JdbcTransaction) {
                SchemaUtils.create(entries, payloads)
                for (statement in appendOnlyStatements()) {
                    tx.exec(statement)
                }
            }
        }
        MigrationRunner.run(handle, listOf(migration), namespace = "audit_$name")
    }

    // The triggers stop the application's own database login from rewriting history by mistake or through a bug.
    // A payload can still be deleted, which is how expired content is removed while its entry stays.
    private fun appendOnlyStatements(): List<String> {
        val entriesTable = entries.tableName
        val payloadsTable = payloads.tableName
        val function = "${name}_audit_append_only"
        return listOf(
            "CREATE FUNCTION $function() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION USING MESSAGE = ''audit history is append-only''; END'",
            "CREATE TRIGGER ${entriesTable}_append_only BEFORE UPDATE OR DELETE ON $entriesTable " +
                "FOR EACH ROW EXECUTE FUNCTION $function()",
            "CREATE TRIGGER ${entriesTable}_no_truncate BEFORE TRUNCATE ON $entriesTable " +
                "FOR EACH STATEMENT EXECUTE FUNCTION $function()",
            "CREATE TRIGGER ${payloadsTable}_no_update BEFORE UPDATE ON $payloadsTable " +
                "FOR EACH ROW EXECUTE FUNCTION $function()",
        )
    }

    companion object {
        /**
         * Opens a chain for someone who does not hold its key. Only [verify] with `headersOnly`, [head], and
         * [hashAt] work on it. Reading or appending an entry with a payload fails.
         */
        fun withoutKey(name: String, handle: DatabaseHandle): AuditChain {
            return AuditChain(name, handle, NoKey)
        }

        private const val FIRST_SEQUENCE = 1L
        private const val HASH_BYTES = 32
        private const val SALT_BYTES = 16
        private const val LOCK_PREFIX = "audit-chain:"
        internal const val HASH_ALGORITHM = "SHA-256"
        private val NAME_PATTERN = Regex("[a-z][a-z0-9_]{0,39}")

        // The first entry has no entry before it, so it links to a fixed value.
        private val GENESIS_HASH = ByteArray(HASH_BYTES)

        private val verifyPageSize = Ack.int(
            "AUDIT_VERIFY_PAGE_SIZE",
            500,
            min = 1,
            description = "Entries read per query while verifying an audit chain.",
        )
    }
}

/** The place and hash of one entry of a chain. */
class ChainHead(
    val chain: String,
    val sequence: Long,
    val hash: ByteArray,
)

private object NoKey : Aead {
    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        throw GeneralSecurityException("This chain was opened without its key.")
    }

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        throw GeneralSecurityException("This chain was opened without its key.")
    }
}

/** An entry and its place in its chain. A payload removed after its retention period reads as null. */
class ChainedEntry(
    val sequence: Long,
    val entry: AuditEntry,
    /** When the chain stored the entry. An entry that waited in a stage was stored later than it happened. */
    val writtenAt: Instant,
)

/**
 * Which entries to read from a chain. A field left at its default matches every entry, and an entry must match
 * every field that is set. [from] and [until] are compared with the time the event happened, both inclusive.
 */
data class AuditFilter(
    val actor: ResourceRef? = null,
    val target: ResourceRef? = null,
    /** Matches entries whose target is any resource of this type. */
    val targetType: ResourceType? = null,
    val context: ResourceRef? = null,
    val counterparty: ResourceRef? = null,
    val entryIds: Set<UUID>? = null,
    /** Matches `Occurred` entries of this event kind. */
    val kindId: UUID? = null,
    val eventTypes: Set<EventType> = emptySet(),
    val decision: AuditDecision? = null,
    val from: Instant? = null,
    val until: Instant? = null,
    /** Matches entries recorded under this policy version or an earlier one. */
    val maxPolicyVersion: Long? = null,
)

/** What a chain stores and hashes for an entry: the entry's own fields plus its place in the chain. */
internal class StoredHeader(
    private val entryFields: Map<String, Any?>,
    private val sequence: Long,
    private val writtenAt: Long,
    private val previousHash: ByteArray,
    private val contentHash: ByteArray?,
) {
    fun hash(): ByteArray {
        val fields = entryFields.toMutableMap()
        fields["sequence"] = sequence
        fields["writtenAt"] = writtenAt
        fields["previousHash"] = previousHash.toHexString()
        if (contentHash != null) {
            fields["contentHash"] = contentHash.toHexString()
        }
        val digest = MessageDigest.getInstance(AuditChain.HASH_ALGORITHM)
        return digest.digest(CanonicalJson.encode(JsonObject(fields)))
    }
}

sealed class AuditVerification {
    /** Every entry matches. [headHash] is the hash of the last entry, the value a checkpoint would record. */
    class Intact(val entryCount: Long, val headHash: ByteArray) : AuditVerification()

    /** The entry at [sequence] is the first that does not match. */
    class Broken(val sequence: Long, val reason: String) : AuditVerification()
}

internal class AuditEntryTable(chain: String) : Table("${chain}_entries") {
    val sequence = long("sequence")
    val entryId = javaUUID("entry_id").uniqueIndex()
    val eventType = integer("event_type_id")
    val action = varchar("action", 255)
    val actorTypeId = javaUUID("actor_type_id")
    val actorId = varchar("actor_id", 255)
    val contextTypeId = javaUUID("context_type_id").nullable()
    val contextId = varchar("context_id", 255).nullable()
    val targetTypeId = javaUUID("target_type_id").nullable()
    val targetId = varchar("target_id", 255).nullable()
    val counterpartyTypeId = javaUUID("counterparty_type_id").nullable()
    val counterpartyId = varchar("counterparty_id", 255).nullable()
    val decision = integer("decision_id")
    val reasonCode = varchar("reason_code", 255).nullable()
    val policyVersion = long("policy_version").nullable()
    val actionId = javaUUID("action_id").nullable()
    val kindId = javaUUID("kind_id").nullable()
    val failureMode = integer("failure_mode_id").nullable()
    val retainUntil = long("retain_until").nullable()
    val occurredAt = long("occurred_at")
    val writtenAt = long("written_at")
    val contentHash = binary("content_hash").nullable()
    val previousHash = binary("previous_hash")
    val hash = binary("hash")

    override val primaryKey = PrimaryKey(sequence)

    init {
        index(false, actorTypeId, actorId)
        index(false, targetTypeId, targetId)
        index(false, contextTypeId, contextId)
        index(false, counterpartyTypeId, counterpartyId)
        index(false, kindId)
    }
}

// No foreign key to the entries table: the payload and its entry are only ever written together, and the entries
// table's delete trigger would otherwise have to reason about cascades.
internal class AuditPayloadTable(chain: String) : Table("${chain}_payloads") {
    val sequence = long("sequence")
    val salt = binary("salt")
    val content = binary("content")

    override val primaryKey = PrimaryKey(sequence)
}
