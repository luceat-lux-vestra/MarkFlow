package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure parser/model controls; real fold, inlay and user editing are separate IDE qualification. */
class NativeTableCellSemanticsTest {
    @Test
    fun emptyMiddleCellKeepsBothItsOrdinalAndUnrelatedRichMarkdown() {
        val source = """# Heading

A *rich* paragraph.

| A | B | C |
|---|---|---|
| left || right |

**Tail**
"""
        val plan = plan(source)
        val model = NativeTableProjectionPlanner.plan(plan).single()
        assertEquals(listOf("left", "", "right"), model.rows[1].cells.map { it.displayText })
        assertNull(model.rows[1].cells[1].sourceRange)
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.HEADING })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.EMPHASIS })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.STRONG })
    }

    @Test
    fun headersWithEmptySlotsRetainEveryColumnAtDocumentStartAndAfterText() {
        val headers = linkedMapOf(
            "||B|C|" to listOf("", "B", "C"),
            "|A||C|" to listOf("A", "", "C"),
            "|A|B||" to listOf("A", "B", ""),
            "||||" to listOf("", "", ""),
            "A||C" to listOf("A", "", "C"),
        )
        for (prefix in listOf("", "# Prefix\n\n")) {
            for ((header, expected) in headers) {
                val source = "$prefix$header\n|:---|:---:|---:|\n|one|two|three|\n"
                val model = NativeTableProjectionPlanner.plan(plan(source)).single()
                assertEquals(header, expected, model.rows.first().cells.map { it.displayText })
                assertEquals(
                    listOf(NativeTableAlignment.LEFT, NativeTableAlignment.CENTER, NativeTableAlignment.RIGHT),
                    model.alignments,
                )
                assertEquals(listOf("one", "two", "three"), model.rows[1].cells.map { it.displayText })
                if (expected.first().isEmpty()) {
                    assertEquals(prefix.length + 1, model.firstContentOffset)
                }
                expected.forEachIndexed { index, text ->
                    if (text.isEmpty()) assertNull(model.rows.first().cells[index].sourceRange)
                }
                // Keep the deliberate half-open table activity contract at the exact end.
                assertTrue(model.sourceRange.contains(model.firstContentOffset))
                assertFalse(model.sourceRange.contains(model.sourceRange.endOffset))
            }
        }
    }

    @Test
    fun emptyLeadingTrailingAndAllBodyCellsRemainDistinctSlots() {
        val source = """|A|B|C|
|---|---|---|
||center|right|
|left|center||
||||
"""
        val model = NativeTableProjectionPlanner.plan(plan(source)).single()
        val body = model.rows.drop(1)
        assertEquals(
            listOf(listOf("", "center", "right"), listOf("left", "center", ""), listOf("", "", "")),
            body.map { row -> row.cells.map { it.displayText } },
        )
        assertNull(body[0].cells[0].sourceRange)
        assertNull(body[1].cells[2].sourceRange)
        body[2].cells.forEach { assertNull(it.sourceRange) }
    }

    @Test
    fun shortRowsArePaddedAndParserDiscardedOverflowDoesNotBecomeAColumn() {
        val source = """|A|B|C|
|:---|:---:|---:|
|one|two|
|one|two|three|overflow|
|one||
"""
        val model = NativeTableProjectionPlanner.plan(plan(source)).single()
        assertEquals(3, model.alignments.size)
        val rows = model.rows.drop(1)
        assertEquals(
            listOf(listOf("one", "two", ""), listOf("one", "two", "three"), listOf("one", "", "")),
            rows.map { row -> row.cells.map { it.displayText } },
        )
        assertNull(rows[0].cells[2].sourceRange)
        assertTrue(raw(source, rows[1].sourceRange).contains("overflow"))
        assertNull(rows[2].cells[1].sourceRange)
        assertNull(rows[2].cells[2].sourceRange)
    }

    @Test
    fun raggedOnlyRowIsPaddedWithoutAnyEmptyCellSentinel() {
        val source = "|A|B|C|\n|---|---|---|\n|one|two|\n"
        val model = NativeTableProjectionPlanner.plan(plan(source)).single()
        assertEquals(listOf("one", "two", ""), model.rows[1].cells.map { it.displayText })
        assertNull(model.rows[1].cells[2].sourceRange)
    }

    @Test
    fun malformedDelimiterDoesNotAcquireATableProjection() {
        val source = "# Heading\n\n|A|B|\n|---|not-delimiter|\n\n**Tail**\n"
        val plan = plan(source)
        assertTrue(NativeTableProjectionPlanner.plan(plan).isEmpty())
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.HEADING })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.STRONG })
    }

    @Test
    fun whitespaceCellEscapedPipesAndRichInlineContentRemainParserOwned() {
        val source = """|A|  |C|
|---|---|---|
|a\|b||**strong**|
|left| |`c\|d`|
"""
        val model = NativeTableProjectionPlanner.plan(plan(source)).single()
        assertEquals("", model.rows[0].cells[1].displayText)
        assertNotNull(model.rows[0].cells[1].sourceRange)
        assertEquals(listOf("a|b", "", "strong"), model.rows[1].cells.map { it.displayText })
        assertEquals(NativeTableInlineStyle.STRONG, model.rows[1].cells[2].displayRuns.single().style)
        assertEquals(listOf("left", "", "c|d"), model.rows[2].cells.map { it.displayText })
        assertEquals(NativeTableInlineStyle.INLINE_CODE, model.rows[2].cells[2].displayRuns.single().style)
        assertNotNull(model.rows[2].cells[1].sourceRange)
    }

    @Test
    fun nestedTableWithExplicitEmptyCellsKeepsParserBoundaries() {
        val source = """> |A||C|
> |---|---|---|
> |1||3|

Tail.
"""
        val model = NativeTableProjectionPlanner.plan(plan(source)).single()
        assertEquals(listOf("A", "", "C"), model.rows[0].cells.map { it.displayText })
        assertEquals(listOf("1", "", "3"), model.rows[1].cells.map { it.displayText })
        assertEquals(source.indexOf("|A"), model.sourceRange.startOffset)
    }

    @Test
    fun malformedOrMissingRowCannotHidePartOfTheTable() {
        val source = """|A|B|
|---|---|
|one|two|
|three|four|

A *rich* paragraph.

|X|Y|
|---|---|
|five|six|
"""
        val plan = plan(source)
        val validModels = NativeTableProjectionPlanner.plan(plan)
        assertEquals(2, validModels.size)
        val firstRow = plan.projections.first { it.kind == NativeProjectionKind.TABLE_ROW }
        val malformed = plan.copy(projections = plan.projections.map { row ->
            if (row == firstRow) row.copy(contentRanges = emptyList()) else row
        })
        val missing = plan.copy(projections = plan.projections.filterNot { it == firstRow })
        for (invalid in listOf(malformed, missing)) {
            assertEquals(listOf(validModels[1]), NativeTableProjectionPlanner.plan(invalid))
            assertTrue(invalid.projections.any { it.kind == NativeProjectionKind.EMPHASIS })
            assertEquals(source, invalid.identity.source)
        }
    }

    @Test
    fun parserDoesNotProveARowForBareDelimiterSoTableRemainsSource() {
        val source = """# Heading

|A|B|C|
|---|---|---|
|

**Tail**
"""
        val plan = plan(source)
        assertTrue(NativeTableProjectionPlanner.plan(plan).isEmpty())
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.HEADING })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.STRONG })
    }

    @Test
    fun parserAcceptedDelimiterWhitespaceRetainsAlignment() {
        val source = "|A|B|C|\n|: ---|: \t--- :|--- :|\n|one|two|three|\n"
        val model = NativeTableProjectionPlanner.plan(plan(source)).single()
        assertEquals(
            listOf(NativeTableAlignment.LEFT, NativeTableAlignment.CENTER, NativeTableAlignment.RIGHT),
            model.alignments,
        )
        assertEquals(listOf("one", "two", "three"), model.rows[1].cells.map { it.displayText })
    }

    @Test
    fun rawCrLfWithoutParserProvenTableRetainsSource() {
        // The pinned raw parser does not expose a TABLE for this unnormalized CRLF input.
        // Actual IDE Document line-ending handling remains a separate save/reopen qualification.
        val source = "|A|B|C|\r\n|:---|:---:|---:|\r\n|one|two|three|\r\n"
        val plan = plan(source)
        assertTrue(plan.projections.none { it.kind == NativeProjectionKind.TABLE })
        assertTrue(NativeTableProjectionPlanner.plan(plan).isEmpty())
    }

    @Test
    fun headerOnlyTableRetainsSourceAndColumnAlignment() {
        val source = "|A|B|C|\n|:---|:---:|---:|\n"
        val model = NativeTableProjectionPlanner.plan(plan(source)).single()
        assertEquals(1, model.rows.size)
        assertEquals(3, model.rows.first().cells.size)
        assertEquals(
            listOf(NativeTableAlignment.LEFT, NativeTableAlignment.CENTER, NativeTableAlignment.RIGHT),
            model.alignments,
        )
    }

    private fun plan(source: String): NativeProjectionPlan =
        NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L)),
        ).also { plan ->
            assertEquals(ProjectionPlanStatus.READY, plan.status)
            assertEquals(source, plan.identity.source)
        }

    private fun raw(source: String, range: ProjectionRange): String =
        source.substring(range.startOffset, range.endOffset)
}
