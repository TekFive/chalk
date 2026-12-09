package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.tekfive.ack.Ack
import java.time.Instant
import java.util.UUID

/** A fingerprint to store: where in a record its value was. */
internal class PlacedFingerprint(
    val path: String,
    /** The row of the record the value was in, from zero. */
    val row: Int,
    val dataTypeId: UUID,
    val fingerprint: Fingerprint,
)

/**
 * The fingerprints of searchable values, each pointing at the record, row, and path the value was in.
 *
 * A fingerprint is never deleted. When its value is replaced or removed it gets an end time, so a search by the
 * old value still finds the record and shows how long the record held it.
 */
internal object DataFingerprints : Table("data_fingerprints") {
    val recordId = javaUUID("record_id").references(DataRecord.id)
    val path = varchar("path", PATH_MAX_SIZE)

    /** The row of the record the value was in, from zero. Always zero for a record of one row. */
    val rowPosition = integer("row_position")
    val dataTypeId = javaUUID("data_type_id")
    val keyVersion = integer("key_version")
    val hash = binary("hash", Fingerprinter.HASH_BYTES)
    val addedAt = timestamp("added_at")
    val endedAt = timestamp("ended_at").nullable()

    init {
        index(false, dataTypeId, keyVersion, hash)
        index(false, recordId)
    }

    /** Stores the fingerprints of one record in one statement, so a record of many rows costs one round trip. */
    fun addAll(recordId: UUID, placed: List<PlacedFingerprint>, at: Instant) {
        batchInsert(placed, shouldReturnGeneratedValues = false) { item ->
            this[DataFingerprints.recordId] = recordId
            this[path] = item.path
            this[rowPosition] = item.row
            this[dataTypeId] = item.dataTypeId
            this[keyVersion] = item.fingerprint.keyVersion
            this[hash] = item.fingerprint.hash
            this[addedAt] = at
        }
    }

    /** Marks the fingerprints of the value now at [field] as ended, in every row of its record. */
    fun end(field: FieldRef, at: Instant) {
        update({ (recordId eq field.recordId) and (path eq field.path) and endedAt.isNull() }) {
            it[endedAt] = at
        }
    }

    /** Marks the fingerprints of the value now at [field] as ended, in [rows] of its record only. */
    fun end(field: FieldRef, rows: RowSet, at: Instant) {
        for (ranges in rows.ranges.chunked(rangesPerStatement())) {
            var inRows: Op<Boolean> = Op.FALSE
            for (range in ranges) {
                inRows = inRows or ((rowPosition greaterEq range.first) and (rowPosition lessEq range.last))
            }
            update({ (recordId eq field.recordId) and (path eq field.path) and endedAt.isNull() and inRows }) {
                it[endedAt] = at
            }
        }
    }

    /** Where a value of [dataTypeId] with one of [candidates] as its fingerprint was held, and when. */
    fun findMatches(dataTypeId: UUID, candidates: List<Fingerprint>): List<FingerprintMatch> {
        val matches = mutableListOf<FingerprintMatch>()
        for (candidate in candidates) {
            val rows = selectAll().where {
                (DataFingerprints.dataTypeId eq dataTypeId) and
                    (keyVersion eq candidate.keyVersion) and
                    (hash eq candidate.hash)
            }
            for (row in rows) {
                val field = FieldRef(row[recordId], row[path])
                matches.add(FingerprintMatch(field, row[addedAt], row[endedAt], row[rowPosition]))
            }
        }
        return matches
    }

    /** Every key version a fingerprint of [dataTypeId] was stored under. */
    fun findKeyVersions(dataTypeId: UUID): Set<Int> {
        val rows = select(keyVersion).where { DataFingerprints.dataTypeId eq dataTypeId }.withDistinct()
        return rows.map { it[keyVersion] }.toSet()
    }

    private val rangesPerStatement = Ack.int(
        "DATA_AUDIT_ROW_RANGES_PER_STATEMENT",
        500,
        min = 1,
        description = "Most ranges of rows one statement names when it ends the fingerprints of some rows.",
    )
}

/**
 * A field that held a searched-for value from [heldFrom] until [heldUntil], or still holds it when that is null.
 * For a row found through its subject, [heldFrom] is when the record was brought in and [heldUntil] is when the
 * field was removed from the record.
 */
class FingerprintMatch(
    val field: FieldRef,
    val heldFrom: Instant,
    val heldUntil: Instant?,
    /** The row of the record that held the value, from zero. Always zero for a record of one row. */
    val row: Int = 0,
    /**
     * False when the row was found through its subject and the subject has had more than one value of the data
     * type, such as a number that was corrected. The row held one of those values, and nothing says which.
     */
    val isValueCertain: Boolean = true,
)
