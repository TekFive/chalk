package org.tekfive.chalk.audit.data

import java.util.UUID

/**
 * Follows links from some rows and keeps, for every record on the way, the rows connected to them. Forward, it
 * finds the rows made from the starting rows. Backward, it finds the rows the starting rows were made from.
 *
 * A link with a row map carries exact rows. A link without one carries every row of the record it leads to, as
 * possible. One walk is used once, inside a transaction.
 */
internal class RowWalk(
    private val maxRecords: Int,
    private val isBackward: Boolean = false,
) {
    private val certain = LinkedHashMap<UUID, RowSet>()
    private val possible = mutableMapOf<UUID, RowSet>()
    private val rowCounts = mutableMapOf<UUID, Int>()
    private val links = LinkedHashMap<Triple<UUID, UUID, RecordLinkKind>, MutableSet<String>>()
    private var isLimitReached = false

    /** After a backward walk, the reached records that were made from another record. */
    val madeFromOthers = mutableSetOf<UUID>()

    /** [start] gives the rows to start from in each record, or null for every row of it. */
    fun walk(start: Map<UUID, RowSet?>): ReachedRecords {
        loadRowCounts(start.keys)
        for ((recordId, rows) in start) {
            val rowCount = rowCounts[recordId] ?:
                continue

            certain[recordId] = rows ?: RowSet.all(rowCount)
            possible[recordId] = NO_ROWS
        }

        // A record is walked again whenever more of its rows are reached. The reached rows only grow, so a loop
        // of links ends once it adds nothing.
        var frontier = certain.keys.toSet()
        while (frontier.isNotEmpty()) {
            frontier = step(frontier)
        }

        val reached = LinkedHashMap<UUID, RowReach>()
        for ((recordId, rows) in certain) {
            reached[recordId] = RowReach(rows, possible.getValue(recordId))
        }
        val followed = links.map { RecordLink(it.key.first, it.key.second, it.key.third, it.value) }
        return ReachedRecords(reached, followed, isLimitReached)
    }

    // Carries the rows of [frontier] over every link that leads on from them. Returns the records that gained
    // rows.
    private fun step(frontier: Set<UUID>): Set<UUID> {
        val gained = mutableSetOf<UUID>()
        for (chunk in frontier.chunked(LOOKUP_CHUNK)) {
            if (isBackward) {
                stepBack(chunk, gained)
            } else {
                stepForward(chunk, gained)
            }
        }
        return gained
    }

    private fun stepForward(recordIds: List<UUID>, gained: MutableSet<UUID>) {
        val stored = RecordLinks.findFrom(recordIds)
        val stepOutputs = DataStepInput.findOutputsOf(recordIds)
        loadRowCounts(stored.map { it.outputRecordId } + stepOutputs.map { it.outputRecordId })
        val transforms = TrackedData.transformsFrom(recordIds)

        for (link in stored) {
            val map = RowMap.read(link.kind, link.map, rowCounts.getValue(link.inputRecordId))
            val reached = outputRows(link.inputRecordId, link.outputRecordId, map)
            if (add(link.outputRecordId, reached, gained)) {
                val made = transforms[link.outputRecordId to link.inputRecordId].orEmpty()
                val key = Triple(link.outputRecordId, link.inputRecordId, link.kind)
                links.getOrPut(key) { mutableSetOf() }.addAll(made)
            }
        }
        for (step in stepOutputs) {
            val reached = outputRows(step.inputRecordId, step.outputRecordId, RowMap.Combined)
            if (add(step.outputRecordId, reached, gained)) {
                val key = Triple(step.outputRecordId, step.inputRecordId, RecordLinkKind.STEP_OUTPUT)
                links.getOrPut(key) { mutableSetOf() }
            }
        }
    }

    private fun stepBack(recordIds: List<UUID>, gained: MutableSet<UUID>) {
        val stored = RecordLinks.findInto(recordIds)
        val stepInputs = DataStepInput.findInputsOf(recordIds)
        loadRowCounts(stored.map { it.inputRecordId } + stepInputs.map { it.inputRecordId })

        for (link in stored) {
            madeFromOthers.add(link.outputRecordId)
            val map = RowMap.read(link.kind, link.map, rowCounts.getValue(link.inputRecordId))
            add(link.inputRecordId, inputRows(link.inputRecordId, link.outputRecordId, map), gained)
        }
        for (step in stepInputs) {
            madeFromOthers.add(step.outputRecordId)
            add(step.inputRecordId, inputRows(step.inputRecordId, step.outputRecordId, RowMap.Combined), gained)
        }
    }

    // The rows of [output] that [map] says were made from the reached rows of [input].
    private fun outputRows(input: UUID, output: UUID, map: RowMap): RowReach {
        val fromCertain = certain.getValue(input)
        val fromPossible = possible.getValue(input)
        val rowCount = rowCounts.getValue(output)
        if (!map.isCertain) {
            return everyRowAsPossible(rowCount)
        }

        val certainRows = mutableListOf<Int>()
        val possibleRows = mutableListOf<Int>()
        for (row in 0..<rowCount) {
            val from = map.inputRowOf(row)
            if (from == null) {
                continue
            }
            if (from in fromCertain) {
                certainRows.add(row)
            } else if (from in fromPossible) {
                possibleRows.add(row)
            }
        }
        return RowReach(RowSet.of(certainRows), RowSet.of(possibleRows))
    }

    // The rows of [input] that [map] says the reached rows of [output] were made from.
    private fun inputRows(input: UUID, output: UUID, map: RowMap): RowReach {
        if (!map.isCertain) {
            return everyRowAsPossible(rowCounts.getValue(input))
        }
        val fromCertain = parentRows(certain.getValue(output), map)
        val fromPossible = parentRows(possible.getValue(output), map)
        return RowReach(fromCertain, fromPossible.minus(fromCertain))
    }

    private fun parentRows(rows: RowSet, map: RowMap): RowSet {
        val parents = mutableListOf<Int>()
        for (range in rows.ranges) {
            for (row in range) {
                val parent = map.inputRowOf(row)
                if (parent != null) {
                    parents.add(parent)
                }
            }
        }
        return RowSet.of(parents)
    }

    private fun everyRowAsPossible(rowCount: Int): RowReach {
        return RowReach(NO_ROWS, RowSet.all(rowCount))
    }

    /**
     * Adds [reached] to the rows of [recordId]. Returns false when there is nothing to add, or the walk has no
     * room for another record.
     */
    private fun add(recordId: UUID, reached: RowReach, gained: MutableSet<UUID>): Boolean {
        if (reached.certain.isEmpty && reached.possible.isEmpty) {
            return false
        }
        val isNew = recordId !in certain
        if (isNew && certain.size >= maxRecords) {
            isLimitReached = true
            return false
        }

        val certainBefore = certain[recordId] ?: NO_ROWS
        val possibleBefore = possible[recordId] ?: NO_ROWS
        val certainNow = certainBefore.union(reached.certain)
        val possibleNow = possibleBefore.union(reached.possible).minus(certainNow)
        certain[recordId] = certainNow
        possible[recordId] = possibleNow
        if (isNew || certainNow != certainBefore || possibleNow != possibleBefore) {
            gained.add(recordId)
        }
        return true
    }

    private fun loadRowCounts(recordIds: Collection<UUID>) {
        val unknown = recordIds.filter { it !in rowCounts }.distinct()
        for (chunk in unknown.chunked(LOOKUP_CHUNK)) {
            for (record in DataRecord.findByIds(chunk)) {
                rowCounts[record.id] = record.rowCount
            }
        }
    }

    private companion object {
        val NO_ROWS = RowSet.of()
    }
}
