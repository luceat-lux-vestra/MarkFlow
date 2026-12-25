package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Candidate-specific controls for the parser's ordinal metadata; none create synthetic source ranges. */
class NativeTableCellMetadataTest {
    @Test
    fun explicitZeroWidthSlotHasARealAnchorWhileMissingBodySlotHasNone() {
        val source = "# Prefix\n\n||B|C|\n|---|---|---|\n|one||\n"
        val plan = plan(source)
        val header = plan.projections.single { it.kind == NativeProjectionKind.TABLE_HEADER }
        val row = plan.projections.single { it.kind == NativeProjectionKind.TABLE_ROW }
        val headerSlots = (header.tableMetadata as NativeTableProjectionMetadata.Row).cells
        val rowSlots = (row.tableMetadata as NativeTableProjectionMetadata.Row).cells
        val headerAnchor = source.indexOf("||B") + 1
        val rowAnchor = source.indexOf("one||") + "one|".length
        assertEquals(3, headerSlots.size)
        assertEquals(2, header.contentRanges.size)
        assertEquals(NativeTableCellSlot(null, headerAnchor), headerSlots[0])
        assertEquals(2, rowSlots.size)
        assertEquals(1, row.contentRanges.size)
        assertEquals(NativeTableCellSlot(null, rowAnchor), rowSlots[1])

        val model = NativeTableProjectionPlanner.plan(plan).single()
        assertEquals(headerAnchor, model.firstContentOffset)
        assertEquals(rowAnchor, model.rows[1].cells[1].sourceAnchorOffset)
        assertNull(model.rows[1].cells[2].sourceAnchorOffset)
        assertNull(model.rows[1].cells[2].sourceRange)
    }

    @Test
    fun unprovenEmptyAnchorAndOutOfTableDelimiterFailClosed() {
        val source = "# Prefix\n\n|A||C|\n|---|---|---|\n|one|two|three|\n\n**Tail**\n"
        val plan = plan(source)
        val header = plan.projections.single { it.kind == NativeProjectionKind.TABLE_HEADER }
        val metadata = header.tableMetadata as NativeTableProjectionMetadata.Row
        val invalidCells = metadata.cells.mapIndexed { index, cell ->
            if (index == 1) cell.copy(sourceAnchorOffset = header.sourceRange.startOffset) else cell
        }
        val invalidHeader = header.copy(tableMetadata = metadata.copy(cells = invalidCells))
        val table = plan.projections.single { it.kind == NativeProjectionKind.TABLE }
        val invalidTable = table.copy(syntaxRanges = listOf(ProjectionRange(0, 1)))
        for ((original, altered) in listOf(header to invalidHeader, table to invalidTable)) {
            val invalid = plan.copy(projections = plan.projections.map { if (it == original) altered else it })
            assertTrue(NativeTableProjectionPlanner.plan(invalid).isEmpty())
            assertTrue(invalid.projections.any { it.kind == NativeProjectionKind.HEADING })
            assertTrue(invalid.projections.any { it.kind == NativeProjectionKind.STRONG })
        }
    }

    @Test
    fun gridBudgetPreventsSparsePaddingAmplificationBeforeModelInstallation() {
        val columns = 128
        val rowsAtLimit = MAX_NATIVE_TABLE_GRID_CELLS / columns
        fun sparseTable(rows: Int): String = buildString {
            appendLine("# Prefix")
            appendLine()
            appendLine(List(columns) { "H" }.joinToString("|", prefix = "|", postfix = "|"))
            appendLine(List(columns) { "---" }.joinToString("|", prefix = "|", postfix = "|"))
            repeat(rows - 1) { appendLine("|x|") }
            appendLine()
            appendLine("**Tail**")
        }
        assertTrue(NativeTableProjectionPlanner.fitsGridBudget(rowsAtLimit, columns))
        assertTrue(!NativeTableProjectionPlanner.fitsGridBudget(rowsAtLimit + 1, columns))
        assertTrue(!NativeTableProjectionPlanner.fitsGridBudget(Int.MAX_VALUE, Int.MAX_VALUE))

        val within = NativeTableProjectionPlanner.plan(plan(sparseTable(rowsAtLimit))).single()
        assertEquals(rowsAtLimit, within.rows.size)
        assertEquals(columns, within.rows.last().cells.size)
        assertNull(within.rows.last().cells.last().sourceRange)
        assertTrue(within.rows[1].cells[1] === within.rows.last().cells.last())

        val over = plan(sparseTable(rowsAtLimit + 1))
        assertTrue(NativeTableProjectionPlanner.plan(over).isEmpty())
        assertTrue(over.projections.any { it.kind == NativeProjectionKind.HEADING })
        assertTrue(over.projections.any { it.kind == NativeProjectionKind.STRONG })
    }

    private fun plan(source: String): NativeProjectionPlan =
        NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L)),
        ).also { plan ->
            assertEquals(ProjectionPlanStatus.READY, plan.status)
            assertEquals(source, plan.identity.source)
        }
}
