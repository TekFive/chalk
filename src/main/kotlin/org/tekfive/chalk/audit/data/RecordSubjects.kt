package org.tekfive.chalk.audit.data

import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.util.UUID
import org.tekfive.ack.Ack

/** A row of a record, and the subject it is about. */
internal class SubjectRow(
    val recordId: UUID,
    /** The row's position in the record, from zero. */
    val row: Int,
    val subjectNumber: Long,
)

/** The subjects some records are about, and the records whose lists were read to find out. */
internal class SubjectUse(
    val used: Set<Long>,
    val readRecordIds: Set<UUID>,
)

/**
 * Which subject each row of a record is about, as one packed list per record. A record brought in with no
 * [SubjectDefinition] has no row here.
 *
 * There is no index from a subject to its records, because that would cost one row for every row of data ever
 * loaded. Finding a subject's records reads the lists whose range of numbers includes the subject.
 */
internal object RecordSubjects : Table("data_record_subjects") {
    val recordId = javaUUID("record_id").references(DataRecord.id)
    val path = varchar("path", PATH_MAX_SIZE)
    val kindId = javaUUID("kind_id")
    val systemTypeId = javaUUID("system_type_id")
    val systemId = varchar("system_id", REFERENCE_MAX_SIZE)
    val required = bool("required")

    /** The lowest and highest subject number in [numbers], or null when no row has a subject. */
    val lowestNumber = long("lowest_number").nullable()
    val highestNumber = long("highest_number").nullable()

    /** The subject number of every row in order, packed by [PackedNumbers]. */
    val numbers = binary("numbers")

    override val primaryKey = PrimaryKey(recordId)

    init {
        index(false, lowestNumber, highestNumber)
    }

    fun store(record: UUID, definition: SubjectDefinition, rows: List<Long?>) {
        val present = rows.filterNotNull()
        insert {
            it[recordId] = record
            it[path] = definition.path
            it[kindId] = definition.kind.id
            it[systemTypeId] = definition.system.typeId
            it[systemId] = definition.system.id
            it[required] = definition.isRequired
            it[lowestNumber] = present.minOrNull()
            it[highestNumber] = present.maxOrNull()
            it[numbers] = PackedNumbers.pack(rows)
        }
    }

    /** The subject number of every row of [record] in order, or null for a record brought in without subjects. */
    fun find(record: UUID): List<Long?>? {
        val row = select(numbers).where { recordId eq record }.firstOrNull() ?:
            return null

        return PackedNumbers.unpack(row[numbers])
    }

    /** The subject number of every row of each of [recordIds] that was brought in with subjects, in row order. */
    fun findLists(recordIds: Collection<UUID>): Map<UUID, List<Long?>> {
        val lists = mutableMapOf<UUID, List<Long?>>()
        for (chunk in recordIds.chunked(listsPerRead())) {
            for (stored in select(recordId, numbers).where { recordId inList chunk }) {
                lists[stored[recordId]] = PackedNumbers.unpack(stored[numbers])
            }
        }
        return lists
    }

    /**
     * Which of [subjectNumbers] a row of any record is about, leaving the records in [skipping] unread. It reads
     * the list of every record whose range of numbers overlaps the range of [subjectNumbers], so it takes longer
     * the more data was brought in.
     */
    fun findUsed(subjectNumbers: Set<Long>, skipping: Set<UUID>): SubjectUse {
        if (subjectNumbers.isEmpty()) {
            return SubjectUse(emptySet(), emptySet())
        }
        val inRange = (lowestNumber lessEq subjectNumbers.max()) and (highestNumber greaterEq subjectNumbers.min())
        val overlapping = select(recordId).where { inRange }.map { it[recordId] }
        val read = overlapping.filter { it !in skipping }

        val used = mutableSetOf<Long>()
        for (chunk in read.chunked(listsPerRead())) {
            for (stored in select(numbers).where { recordId inList chunk }) {
                for (number in PackedNumbers.unpack(stored[numbers])) {
                    if (number != null && number in subjectNumbers) {
                        used.add(number)
                    }
                }
            }
        }
        return SubjectUse(used, read.toSet())
    }

    /** Every row, in any record, that is about one of [subjectNumbers]. */
    fun findRows(subjectNumbers: Set<Long>): List<SubjectRow> {
        if (subjectNumbers.isEmpty()) {
            return emptyList()
        }
        var inRange: Op<Boolean> = Op.FALSE
        for (number in subjectNumbers) {
            inRange = inRange or ((lowestNumber lessEq number) and (highestNumber greaterEq number))
        }
        val candidates = select(recordId).where { inRange }.map { it[recordId] }

        // The lists are read a few at a time. One can be hundreds of kilobytes, and many can be candidates.
        val found = mutableListOf<SubjectRow>()
        for (chunk in candidates.chunked(listsPerRead())) {
            for (stored in selectAll().where { recordId inList chunk }) {
                for ((position, number) in PackedNumbers.unpack(stored[numbers]).withIndex()) {
                    if (number != null && number in subjectNumbers) {
                        found.add(SubjectRow(stored[recordId], position, number))
                    }
                }
            }
        }
        return found
    }

    private val listsPerRead = Ack.int(
        "DATA_AUDIT_SUBJECT_LISTS_PER_READ",
        50,
        min = 1,
        description = "Most records whose subject lists a search reads from the database at once.",
    )
}
