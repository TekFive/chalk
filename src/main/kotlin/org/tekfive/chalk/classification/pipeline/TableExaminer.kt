package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.ack.Ack
import java.util.UUID

/**
 * Decides what each column of a table holds from the column's name and its cells.
 *
 * The cells of a column are alike, so a column of short values is decided from a sample spread evenly over its
 * rows. A column of free text is where a single sensitive value hides among thousands of harmless ones, so every
 * cell of one is examined.
 */
internal class TableExaminer(private val classifier: PipelineClassifier) {
    fun inspect(table: TableContent): TableInspection {
        val examination = classifier.begin()
        val columns = mutableListOf<ColumnInspection>()
        for (column in table.columns) {
            columns += inspect(table, column, examination)
        }
        val inspection = examination.finish()
        return TableInspection(inspection.classified, columns, inspection.coverage)
    }

    private fun inspect(table: TableContent, column: TableColumn, examination: Examination): ColumnInspection {
        val path = "${table.path}.${column.name}"
        val filled = column.cells.filterNotNull().filter { it.isNotBlank() }
        val chosen = chosenCells(filled)

        val cellsByDataType = LinkedHashMap<UUID, Int>()
        val wholeCellsByDataType = HashMap<UUID, Int>()
        for (batch in chosen.chunked(batchCells())) {
            val parts = batch.map { ContentPart(path, it, ContentKind.TABLE_CELL) }
            val examined = classifier.examine(parts)
            examination.keep(examined)
            for (cell in examined) {
                val found = cell.findings.places.map { it.dataTypeId } + cell.findings.names.map { it.dataTypeId }
                for (dataTypeId in found.toSet()) {
                    cellsByDataType[dataTypeId] = (cellsByDataType[dataTypeId] ?: 0) + 1
                }
                for (dataTypeId in wholeValueTypes(cell)) {
                    wholeCellsByDataType[dataTypeId] = (wholeCellsByDataType[dataTypeId] ?: 0) + 1
                }
            }
        }
        val findings = cellsByDataType.map { ColumnFinding(it.key, it.value, wholeCellsByDataType[it.key] ?: 0) }
        return ColumnInspection(column.name, path, filled.size, chosen.size, findings)
    }

    /** The data types that are all of the cell's value: the column's name says so, or a match fills the cell. */
    private fun wholeValueTypes(cell: ExaminedPart): Set<UUID> {
        val whole = HashSet<UUID>()
        for (name in cell.findings.names) {
            whole += name.dataTypeId
        }
        for (place in cell.findings.places) {
            if (place.isAllOf(cell.part.text)) {
                whole += place.dataTypeId
            }
        }
        return whole
    }

    /** Every cell of a short column or a column of free text, and otherwise a sample spread over the rows. */
    private fun chosenCells(filled: List<String>): List<String> {
        val sampleSize = sampleCells()
        if (filled.size <= sampleSize) {
            return filled
        }
        val sample = mutableListOf<String>()
        for (index in 0..<sampleSize) {
            sample += filled[(index.toLong() * filled.size / sampleSize).toInt()]
        }
        val isFreeText = sample.sumOf { it.length } >= freeTextLength().toLong() * sample.size
        if (isFreeText) {
            return filled
        }
        return sample
    }

    private companion object {
        val sampleCells = Ack.int(
            "CLASSIFICATION_TABLE_SAMPLE_CELLS",
            200,
            min = 1,
            description = "Cells of a table column examined to decide what the column holds. A column with no " +
                "more cells than this, or a column of free text, is examined whole.",
        )

        val freeTextLength = Ack.int(
            "CLASSIFICATION_TABLE_FREE_TEXT_LENGTH",
            40,
            min = 1,
            description = "Average length, in characters, of a table column's sampled cells from which the " +
                "column counts as free text and every cell is examined.",
        )

        val batchCells = Ack.int(
            "CLASSIFICATION_TABLE_BATCH_CELLS",
            500,
            min = 1,
            description = "Cells of a table column examined together.",
        )
    }
}
