package org.tekfive.chalk.audit.data

import org.tekfive.chalk.resource.ResourceRef
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.time.Instant
import java.util.UUID

/** A subject as the dictionary holds it: its number, and the fingerprint of its reference. */
internal class SubjectEntry(
    val number: Long,
    val fingerprint: Fingerprint,
)

/** One row's subject reference, with its fingerprint under every key version still in the keyset. */
internal class RowReference(
    val reference: String,
    val candidates: List<Fingerprint>,
    primaryVersion: Int,
) {
    val primary: Fingerprint = candidates.first { it.keyVersion == primaryVersion }
}

/**
 * Every subject the audit history knows, each stored once however often its data arrives. A subject is named by
 * its kind, the system its reference belongs to, and the fingerprint of the reference. The reference itself is
 * kept encrypted, and nothing else about the subject is kept.
 *
 * A row of data points at its subject by the subject's number, which is what keeps a repeated load small.
 */
internal object SubjectDictionary : Table("data_subjects") {
    val number = long("number").autoIncrement()
    val kindId = javaUUID("kind_id")
    val systemTypeId = javaUUID("system_type_id")
    val systemId = varchar("system_id", REFERENCE_MAX_SIZE)
    val dataTypeId = javaUUID("data_type_id")
    val keyVersion = integer("key_version")
    val hash = binary("hash", Fingerprinter.HASH_BYTES)

    /** The reference, encrypted by a [ReferenceCipher]. */
    val reference = binary("reference")
    val addedAt = timestamp("added_at")

    override val primaryKey = PrimaryKey(number)

    init {
        uniqueIndex("data_subjects_identity_ix", kindId, systemTypeId, systemId, keyVersion, hash)
    }

    /**
     * Finds the subject of each reference and adds the ones not known yet. The result is keyed by
     * [Fingerprint.key] of each reference's primary fingerprint.
     *
     * A subject is looked up under every key version, so a subject added before a key rotation is found again and
     * not added twice.
     */
    fun resolve(
        definition: SubjectDefinition,
        dataTypeId: UUID,
        references: Collection<RowReference>,
        cipher: ReferenceCipher,
        at: Instant,
    ): Map<String, SubjectEntry> {
        val distinct = LinkedHashMap<String, RowReference>()
        val hashesByVersion = mutableMapOf<Int, MutableList<ByteArray>>()
        for (reference in references) {
            if (distinct.putIfAbsent(reference.primary.key, reference) != null) {
                continue
            }
            for (candidate in reference.candidates) {
                hashesByVersion.getOrPut(candidate.keyVersion) { mutableListOf() }.add(candidate.hash)
            }
        }

        val known = mutableMapOf<String, SubjectEntry>()
        for ((version, hashes) in hashesByVersion) {
            known.putAll(find(definition.kind.id, definition.system, version, hashes))
        }

        val resolved = mutableMapOf<String, SubjectEntry>()
        val unknown = mutableListOf<RowReference>()
        for ((key, reference) in distinct) {
            val entry = reference.candidates.firstNotNullOfOrNull { known[it.key] }
            if (entry == null) {
                unknown.add(reference)
            } else {
                resolved[key] = entry
            }
        }
        if (unknown.isEmpty()) {
            return resolved
        }

        // Another transaction may add the same subject at the same moment. The insert then leaves its row alone,
        // and the read that follows returns it.
        batchInsert(unknown, ignore = true, shouldReturnGeneratedValues = false) { item ->
            this[kindId] = definition.kind.id
            this[systemTypeId] = definition.system.typeId
            this[systemId] = definition.system.id
            this[SubjectDictionary.dataTypeId] = dataTypeId
            this[keyVersion] = item.primary.keyVersion
            this[hash] = item.primary.hash
            val tiedTo = identity(definition.kind.id, definition.system, item.primary)
            this[reference] = cipher.seal(item.reference, tiedTo)
            this[addedAt] = at
        }
        val addedVersion = unknown.first().primary.keyVersion
        val added = find(definition.kind.id, definition.system, addedVersion, unknown.map { it.primary.hash })
        for (reference in unknown) {
            val entry = added[reference.primary.key]
            resolved[reference.primary.key] = checkNotNull(entry) { "A subject that was just added is missing." }
        }
        return resolved
    }

    /** The fingerprint of each subject's reference, by subject number. */
    fun findFingerprints(numbers: Collection<Long>): Map<Long, Fingerprint> {
        val found = mutableMapOf<Long, Fingerprint>()
        for (chunk in numbers.distinct().chunked(LOOKUP_CHUNK)) {
            for (row in selectAll().where { number inList chunk }) {
                found[row[number]] = fingerprintOf(row)
            }
        }
        return found
    }

    /** The kind of each subject, by subject number. */
    fun findKinds(numbers: Collection<Long>): Map<Long, UUID> {
        val found = mutableMapOf<Long, UUID>()
        for (chunk in numbers.distinct().chunked(LOOKUP_CHUNK)) {
            for (row in select(number, kindId).where { number inList chunk }) {
                found[row[number]] = row[kindId]
            }
        }
        return found
    }

    /**
     * The number of each subject of kind [subjectKindId] in [system] whose reference has one of [candidates] as
     * its fingerprint, by [Fingerprint.key].
     */
    fun findNumbers(subjectKindId: UUID, system: ResourceRef, candidates: Collection<Fingerprint>): Map<String, Long> {
        val hashesByVersion = mutableMapOf<Int, MutableList<ByteArray>>()
        for (candidate in candidates) {
            hashesByVersion.getOrPut(candidate.keyVersion) { mutableListOf() }.add(candidate.hash)
        }

        val numbers = mutableMapOf<String, Long>()
        for ((version, hashes) in hashesByVersion) {
            for ((key, entry) in find(subjectKindId, system, version, hashes)) {
                numbers[key] = entry.number
            }
        }
        return numbers
    }

    /** Opens the reference of each of [numbers], in number order. A number with no subject is left out. */
    fun readReferences(numbers: Collection<Long>, cipher: ReferenceCipher): List<SubjectReference> {
        val opened = mutableListOf<SubjectReference>()
        for (chunk in numbers.distinct().sorted().chunked(LOOKUP_CHUNK)) {
            for (row in selectAll().where { number inList chunk }.orderBy(number)) {
                val system = ResourceRef(row[systemTypeId], row[systemId])
                val text = cipher.open(row[reference], identity(row[kindId], system, fingerprintOf(row)))
                opened.add(SubjectReference(row[number], row[kindId], system, row[dataTypeId], text))
            }
        }
        return opened
    }

    private fun find(
        subjectKindId: UUID,
        system: ResourceRef,
        version: Int,
        hashes: List<ByteArray>,
    ): Map<String, SubjectEntry> {
        val found = mutableMapOf<String, SubjectEntry>()
        for (chunk in hashes.chunked(LOOKUP_CHUNK)) {
            val rows = selectAll().where {
                (kindId eq subjectKindId) and
                    (systemTypeId eq system.typeId) and
                    (systemId eq system.id) and
                    (keyVersion eq version) and
                    (hash inList chunk)
            }
            for (row in rows) {
                val fingerprint = fingerprintOf(row)
                found[fingerprint.key] = SubjectEntry(row[number], fingerprint)
            }
        }
        return found
    }

    private fun fingerprintOf(row: ResultRow): Fingerprint {
        return Fingerprint(row[keyVersion], row[hash])
    }

    // What a stored reference is tied to. Each part is written with its length, so no two subjects give the same
    // bytes.
    private fun identity(kindId: UUID, system: ResourceRef, fingerprint: Fingerprint): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        for (part in listOf(kindId.toString(), system.typeId.toString(), system.id)) {
            val encoded = part.toByteArray(Charsets.UTF_8)
            out.writeInt(encoded.size)
            out.write(encoded)
        }
        out.writeInt(fingerprint.keyVersion)
        out.write(fingerprint.hash)
        return bytes.toByteArray()
    }
}

/** The database driver caps how many values one query can carry, so a long list is looked up in parts. */
internal const val LOOKUP_CHUNK = 10_000
