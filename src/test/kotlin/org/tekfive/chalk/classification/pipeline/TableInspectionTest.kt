package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.DataTypeTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class TableInspectionTest {
    private val clock = Clock.fixed(Instant.parse("2026-03-01T12:00:00Z"), ZoneOffset.UTC)
    private val ssn = UUID(0, DataTypeTemplate.US_SSN.id.toLong())

    private fun classifier(): PipelineClassifier {
        val template = DataTypeTemplate.US_SSN
        val dataType = StageDataType(ssn, template.name, template.contextTerms, template.recognizers)
        val stage = StageDefinition("Identifiers", 0.5, listOf(dataType))
        val definition = PipelineDefinition(UUID.randomUUID(), "Test", 5, 0.35, 0.4, listOf(stage))
        return PipelineClassifier(definition, "digest-1", clock)
    }

    @Test
    fun `a long column of short values is decided from a sample and a column of free text is examined whole`() {
        val rows = 3_000
        val comments = (1..rows).map { "Row $it was reviewed by the intake desk and nothing further is needed." }
        val oneNumber = comments.toMutableList()
        oneNumber[2_776] = "The caller read out the number 536-90-4399 and asked that it be corrected today."
        val table = TableContent(
            "People",
            listOf(
                TableColumn("ssn", (1..rows).map { "on file" }),
                TableColumn("city", (1..rows).map { "Springfield" }),
                TableColumn("comments", oneNumber),
            ),
        )

        val inspection = classifier().inspectTable(table)

        val columns = inspection.columns.associateBy { it.name }
        val named = columns.getValue("ssn")
        assertEquals(listOf(true, rows), listOf(named.isSampled, named.cells))
        assertTrue(named.cellsExamined < rows)
        assertEquals(listOf(ssn to named.cellsExamined), named.findings.map { it.dataTypeId to it.cells })
        val city = columns.getValue("city")
        assertEquals(listOf(true, 0), listOf(city.isSampled, city.findings.size))
        val freeText = columns.getValue("comments")
        assertEquals(listOf(false, rows), listOf(freeText.isSampled, freeText.cellsExamined))
        assertEquals(listOf(ssn to 1), freeText.findings.map { it.dataTypeId to it.cells })
        assertEquals(setOf("People.ssn", "People.comments"), inspection.classified.paths)
        assertTrue(inspection.classified.isComplete)
    }

    @Test
    fun `a short column is examined whole and its empty cells are passed over`() {
        val cells = listOf("536-90-4399", null, "  ", "unknown", "it was 536-90-4399 before")
        val table = TableContent("Staff", listOf(TableColumn("identifier", cells)))

        val column = classifier().inspectTable(table).columns.single()

        assertEquals("Staff.identifier", column.path)
        assertEquals(listOf(3, 3, false), listOf(column.cells, column.cellsExamined, column.isSampled))
        assertEquals(listOf(ssn to 2), column.findings.map { it.dataTypeId to it.cells })
        assertEquals(listOf(1), column.findings.map { it.wholeCells })
    }
}
