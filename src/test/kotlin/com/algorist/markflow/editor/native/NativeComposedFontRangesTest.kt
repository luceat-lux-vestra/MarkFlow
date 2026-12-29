package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeComposedFontRangesTest {
    @Test
    fun nestedAndPartiallyOverlappingSemanticsComposeOnlyTheirIntersection() {
        assertEquals(
            listOf(ProjectionRange(3, 7)),
            composedInlineFontRanges(listOf(emphasis(1, 9), strong(3, 7))),
        )
        assertEquals(
            listOf(ProjectionRange(3, 7)),
            composedInlineFontRanges(listOf(strong(1, 9), emphasis(3, 7))),
        )
        assertEquals(
            listOf(ProjectionRange(4, 8)),
            composedInlineFontRanges(listOf(emphasis(1, 8), strong(4, 11))),
        )
        assertEquals(
            listOf(ProjectionRange(2, 5)),
            composedInlineFontRanges(listOf(emphasis(2, 5), strong(2, 5))),
        )
    }

    @Test
    fun ordinaryTouchingDisjointAndUnrelatedProjectionKindsDoNotCompose() {
        assertEquals(
            emptyList<ProjectionRange>(),
            composedInlineFontRanges(
                listOf(
                    emphasis(0, 2),
                    strong(2, 4),
                    emphasis(8, 10),
                    projection(NativeProjectionKind.LINK, 0, 12),
                    projection(NativeProjectionKind.INLINE_CODE, 4, 8),
                    projection(NativeProjectionKind.STRIKETHROUGH, 1, 9),
                ),
            ),
        )
        assertEquals(emptyList<ProjectionRange>(), composedInlineFontRanges(emptyList()))
    }

    @Test
    fun duplicateOverlappingAndAdjacentSameStyleRangesYieldOrderedDisjointOverlays() {
        val input =
            listOf(
                emphasis(5, 10),
                strong(6, 8),
                emphasis(0, 5),
                emphasis(1, 9),
                strong(2, 6),
                emphasis(12, 15),
                strong(11, 20),
                strong(2, 6),
            )
        val expected = listOf(ProjectionRange(2, 8), ProjectionRange(12, 15))
        assertEquals(expected, composedInlineFontRanges(input))
        assertEquals(expected, composedInlineFontRanges(input.reversed()))
    }

    @Test
    fun intervalPartitionMatchesExhaustivePerOffsetReferenceForAllSmallPairs() {
        for (a in 0 until 8) {
            for (b in a + 1..8) {
                for (c in 0 until 8) {
                    for (d in c + 1..8) {
                        val fontProjections = listOf(emphasis(a, b), strong(c, d), emphasis(a, b))
                        val composed = composedInlineFontRanges(fontProjections)
                        val expected = (0 until 8).filter { it in a until b && it in c until d }
                        assertEquals(expected, composed.flatMap { it.startOffset until it.endOffset })
                        assertTrue(composed.zipWithNext().all { (left, right) -> left.endOffset < right.startOffset })
                    }
                }
            }
        }
    }

    @Test
    fun pinnedParserProducesComposedRangesOnlyForActualNestedSemantics() {
        val source =
            listOf(
                "Plain plainWord end.",
                "Italic *italicWord* end.",
                "Bold **boldWord** end.",
                "Combined ***tripleWord*** end.",
                "Outer **strongLeft *insideStrong* strongRight** end.",
                "Outer *italicLeft **insideItalic** italicRight* end.",
                "Link [***linkedWord***](https://example.invalid/737) end.",
                "Literal `***literalWord***` end.",
            ).joinToString("\n\n", postfix = "\n")
        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L)))
        assertEquals(ProjectionPlanStatus.READY, plan.status)
        val composed = composedInlineFontRanges(plan.projections)
        val covered = composed.flatMap { it.startOffset until it.endOffset }
        val expected =
            source.indices.filter { offset ->
                plan.projections.any { it.kind == NativeProjectionKind.EMPHASIS && it.sourceRange.contains(offset) } &&
                    plan.projections.any { it.kind == NativeProjectionKind.STRONG && it.sourceRange.contains(offset) }
            }
        assertEquals(expected, covered)
        for (token in listOf("tripleWord", "insideStrong", "insideItalic", "linkedWord")) {
            val start = source.indexOf(token)
            assertTrue(token, (start until start + token.length).all { it in covered })
        }
        for (token in listOf(
            "plainWord",
            "italicWord",
            "boldWord",
            "strongLeft",
            "strongRight",
            "italicLeft",
            "italicRight",
            "literalWord",
        )) {
            val start = source.indexOf(token)
            assertTrue(token, (start until start + token.length).none { it in covered })
        }
    }

    private fun emphasis(
        start: Int,
        end: Int,
    ) = projection(NativeProjectionKind.EMPHASIS, start, end)

    private fun strong(
        start: Int,
        end: Int,
    ) = projection(NativeProjectionKind.STRONG, start, end)

    private fun projection(
        kind: NativeProjectionKind,
        start: Int,
        end: Int,
    ) = NativeProjection(kind, ProjectionRange(start, end), block = false)
}
