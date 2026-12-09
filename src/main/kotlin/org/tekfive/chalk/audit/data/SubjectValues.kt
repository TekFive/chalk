package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.util.UUID

/** One searchable value of a subject, with its fingerprint under every key version still in the keyset. */
internal class SubjectValue(
    val subjectNumber: Long,
    val candidates: List<Fingerprint>,
    primaryVersion: Int,
) {
    val primary: Fingerprint = candidates.first { it.keyVersion == primaryVersion }
}

/**
 * The fingerprints of the searchable values a subject has had, such as a Social Security number. Each value is
 * stored once for its subject, however many times the subject's data arrives.
 *
 * A subject with two values of one data type had the value corrected or changed. Both lead to the subject, and
 * nothing says which of them a given row held.
 */
internal object SubjectValues : Table("data_subject_values") {
    val subjectNumber = long("subject_number").references(SubjectDictionary.number)
    val dataTypeId = javaUUID("data_type_id")
    val keyVersion = integer("key_version")
    val hash = binary("hash", Fingerprinter.HASH_BYTES)
    val firstSeenAt = timestamp("first_seen_at")

    init {
        uniqueIndex("data_subject_values_value_ix", subjectNumber, dataTypeId, keyVersion, hash)
        index(false, dataTypeId, keyVersion, hash)
    }

    /**
     * Stores the values a subject does not have yet. A value already stored under an older key version is left
     * as it is, so a key rotation does not make one value look like two.
     */
    fun addMissing(dataTypeId: UUID, values: List<SubjectValue>, at: Instant) {
        val stored = mutableSetOf<String>()
        val subjectNumbers = values.map { it.subjectNumber }.distinct()
        for (chunk in subjectNumbers.chunked(LOOKUP_CHUNK)) {
            val rows = selectAll().where { (subjectNumber inList chunk) and (SubjectValues.dataTypeId eq dataTypeId) }
            for (row in rows) {
                stored.add(key(row[subjectNumber], Fingerprint(row[keyVersion], row[hash])))
            }
        }

        val missing = mutableListOf<SubjectValue>()
        for (value in values) {
            val isStored = value.candidates.any { key(value.subjectNumber, it) in stored }
            if (!isStored && stored.add(key(value.subjectNumber, value.primary))) {
                missing.add(value)
            }
        }
        batchInsert(missing, ignore = true, shouldReturnGeneratedValues = false) { item ->
            this[subjectNumber] = item.subjectNumber
            this[SubjectValues.dataTypeId] = dataTypeId
            this[keyVersion] = item.primary.keyVersion
            this[hash] = item.primary.hash
            this[firstSeenAt] = at
        }
    }

    /** The subjects that have had a value of [dataTypeId] with one of [candidates] as its fingerprint. */
    fun findSubjects(dataTypeId: UUID, candidates: List<Fingerprint>): Set<Long> {
        val numbers = mutableSetOf<Long>()
        for (candidate in candidates) {
            val rows = select(subjectNumber).where {
                (SubjectValues.dataTypeId eq dataTypeId) and
                    (keyVersion eq candidate.keyVersion) and
                    (hash eq candidate.hash)
            }
            for (row in rows) {
                numbers.add(row[subjectNumber])
            }
        }
        return numbers
    }

    /** How many values of [dataTypeId] each of [numbers] has had. */
    fun countValues(numbers: Set<Long>, dataTypeId: UUID): Map<Long, Int> {
        val counts = mutableMapOf<Long, Int>()
        for (chunk in numbers.chunked(LOOKUP_CHUNK)) {
            val rows = select(subjectNumber).where {
                (subjectNumber inList chunk) and (SubjectValues.dataTypeId eq dataTypeId)
            }
            for (row in rows) {
                counts[row[subjectNumber]] = counts.getOrDefault(row[subjectNumber], 0) + 1
            }
        }
        return counts
    }

    /** Every key version a value of [dataTypeId] was stored under. */
    fun findKeyVersions(dataTypeId: UUID): Set<Int> {
        val rows = select(keyVersion).where { SubjectValues.dataTypeId eq dataTypeId }.withDistinct()
        return rows.map { it[keyVersion] }.toSet()
    }

    private fun key(number: Long, fingerprint: Fingerprint): String {
        return "$number:${fingerprint.key}"
    }
}
