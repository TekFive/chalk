package org.tekfive.chalk.audit.data

import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/**
 * How one record is connected to another, and whether the connection says which rows came from which. A link that
 * does is certain: a row of one record leads to exact rows of the other. A link that does not is possible: any
 * row of one record may have come from any row of the other.
 */
enum class RecordLinkKind(
    override val id: Int,
    override val displayName: String,
    val isCertain: Boolean,
) : DataEnum {
    /** Its fields were made from fields of the other record, row for row. */
    SAME_ROWS(0, "Same rows", true),

    /** It holds some of the other record's rows, and which ones is recorded. */
    FILTERED(1, "Filtered", true),

    /** Each of its rows was made from one recorded row of the other record, or from none of them. */
    ROW_PARENTS(2, "Row parents", true),

    /** Its fields were made from fields of the other record, and nothing says from which rows. */
    COMBINED(3, "Combined", false),

    /** It came out of a step that had received fields of the other record. What it holds of them is not known. */
    STEP_OUTPUT(4, "Step output", false),
    ;

    companion object : DataEnumColumnType<RecordLinkKind>()
}

/**
 * How the rows of a derived record line up with the rows of one record it was made from. Rows are counted from
 * zero. "Output" is the derived record and "input" is the record it was made from.
 */
sealed class RowMap {
    abstract val kind: RecordLinkKind

    val isCertain: Boolean
        get() = kind.isCertain

    /**
     * The input row that output row [outputRow] was made from, or null when it was made from no row of this
     * input. Only a certain map can say: ask [isCertain] first.
     */
    abstract fun inputRowOf(outputRow: Int): Int?

    /** The output rows made from input row [inputRow], in order. Only a certain map can say. */
    abstract fun outputRowsOf(inputRow: Int): List<Int>

    /** The stored form of the map, or null when the kind alone says everything. */
    internal abstract fun pack(): ByteArray?

    /** Refuses a map that does not fit records of [inputRows] and [outputRows] rows. */
    internal abstract fun check(inputRows: Int, outputRows: Int)

    /** Output row n was made from input row n. For a step that changes values and keeps the rows. */
    object SameRows : RowMap() {
        override val kind = RecordLinkKind.SAME_ROWS

        override fun inputRowOf(outputRow: Int): Int? {
            return outputRow
        }

        override fun outputRowsOf(inputRow: Int): List<Int> {
            return listOf(inputRow)
        }

        override fun pack(): ByteArray? {
            return null
        }

        override fun check(inputRows: Int, outputRows: Int) {
            require(inputRows == outputRows) { "Records linked row for row need the same number of rows." }
        }
    }

    /**
     * The output holds the input rows marked true in [kept], in their order. For a filter, and for each output
     * of a step that routes rows to different places.
     */
    class Filter(val kept: List<Boolean>) : RowMap() {
        override val kind = RecordLinkKind.FILTERED

        private val keptRows: List<Int> by lazy { kept.indices.filter { kept[it] } }

        override fun inputRowOf(outputRow: Int): Int? {
            return keptRows[outputRow]
        }

        override fun outputRowsOf(inputRow: Int): List<Int> {
            if (!kept[inputRow]) {
                return emptyList()
            }
            return listOf(keptRows.binarySearch(inputRow))
        }

        // One bit for each input row.
        override fun pack(): ByteArray? {
            val bits = ByteArray((kept.size + Byte.SIZE_BITS - 1) / Byte.SIZE_BITS)
            for ((row, isKept) in kept.withIndex()) {
                if (isKept) {
                    val at = row / Byte.SIZE_BITS
                    bits[at] = (bits[at].toInt() or (1 shl (row % Byte.SIZE_BITS))).toByte()
                }
            }
            return bits
        }

        override fun check(inputRows: Int, outputRows: Int) {
            require(kept.size == inputRows) { "A filter needs one mark for each row of the record it filtered." }
            require(kept.count { it } == outputRows) { "A filter keeps as many rows as the derived record has." }
        }
    }

    /**
     * [parents] gives, for each output row, the input row it was made from, or null when it was made from no row
     * of this input. For a step that makes several rows from one, and for each side of a join.
     */
    class Parents(val parents: List<Int?>) : RowMap() {
        override val kind = RecordLinkKind.ROW_PARENTS

        override fun inputRowOf(outputRow: Int): Int? {
            return parents[outputRow]
        }

        override fun outputRowsOf(inputRow: Int): List<Int> {
            return parents.indices.filter { parents[it] == inputRow }
        }

        // A parent is stored one higher than its position, because the packed form keeps zero for none.
        override fun pack(): ByteArray? {
            val numbers = mutableListOf<Long?>()
            for (parent in parents) {
                numbers.add(parent?.let { it + 1L })
            }
            return PackedNumbers.pack(numbers)
        }

        override fun check(inputRows: Int, outputRows: Int) {
            require(parents.size == outputRows) { "Row parents need one entry for each row of the derived record." }
            val isInRange = parents.all { it == null || it in 0..<inputRows }
            require(isInRange) { "A row parent names a row that does not exist." }
        }
    }

    /**
     * Nothing says which input rows an output row was made from, so every input row may be behind every output
     * row. For a step that combines rows, such as a total, and for one that cannot say what it did.
     */
    object Combined : RowMap() {
        override val kind = RecordLinkKind.COMBINED

        override fun inputRowOf(outputRow: Int): Int? {
            throw IllegalStateException(NOT_CERTAIN)
        }

        override fun outputRowsOf(inputRow: Int): List<Int> {
            throw IllegalStateException(NOT_CERTAIN)
        }

        override fun pack(): ByteArray? {
            return null
        }

        override fun check(inputRows: Int, outputRows: Int) {
            return
        }
    }

    companion object {
        private const val NOT_CERTAIN = "This link does not say which rows came from which."

        /** Rebuilds a stored map. [inputRows] is the row count of the record the link leads from. */
        internal fun read(kind: RecordLinkKind, packed: ByteArray?, inputRows: Int): RowMap {
            return when (kind) {
                RecordLinkKind.SAME_ROWS -> SameRows
                RecordLinkKind.FILTERED -> readFilter(checkNotNull(packed) { "A filter link has no map." }, inputRows)
                RecordLinkKind.ROW_PARENTS -> readParents(checkNotNull(packed) { "A row parent link has no map." })
                RecordLinkKind.COMBINED, RecordLinkKind.STEP_OUTPUT -> Combined
            }
        }

        private fun readFilter(packed: ByteArray, inputRows: Int): Filter {
            val kept = mutableListOf<Boolean>()
            for (row in 0..<inputRows) {
                val bits = packed[row / Byte.SIZE_BITS].toInt()
                kept.add(bits and (1 shl (row % Byte.SIZE_BITS)) != 0)
            }
            return Filter(kept)
        }

        private fun readParents(packed: ByteArray): Parents {
            val parents = mutableListOf<Int?>()
            for (number in PackedNumbers.unpack(packed)) {
                parents.add(number?.let { (it - 1).toInt() })
            }
            return Parents(parents)
        }
    }
}
