package com.algorist.markflow.editor.native

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.intellij.markdown.ast.ASTNode

class NativeRawHtmlProjectionTest : BasePlatformTestCase() {
    fun testSafeInlineAndBlockHtmlUseExactParserBackedSourceRanges() {
        val source = """# Raw HTML

Inline <span data-kind="safe">HTML content</span> remains source text.

<div class="callout">
<p>Block HTML content remains source text too.</p>
</div>
"""
        val projections = projections(source)

        assertEquals(2, projections.size)
        val inline = projections.single { it.kind == NativeRawHtmlProjectionKind.INLINE }
        val block = projections.single { it.kind == NativeRawHtmlProjectionKind.BLOCK }
        assertEquals("<span data-kind=\"safe\">HTML content</span>", inline.source)
        assertEquals(inline.source, source.substring(inline.sourceRange.startOffset, inline.sourceRange.endOffset))
        assertFalse(inline.block)
        assertEquals(
            "<div class=\"callout\">\n<p>Block HTML content remains source text too.</p>\n</div>",
            block.source.trimEnd(),
        )
        assertEquals(block.source, source.substring(block.sourceRange.startOffset, block.sourceRange.endOffset))
        assertTrue(block.block)
    }

    fun testNestedInlineHtmlProducesOneOutermostNonOverlappingFragment() {
        val source = "before <span><strong>safe</strong></span> after\n"
        val projections = projections(source)

        assertEquals(1, projections.size)
        assertEquals("<span><strong>safe</strong></span>", projections.single().source)
    }

    fun testUnmatchedAndCrossedInlineTagsRemainExactSourceFallback() {
        val unmatched = "before <span>unclosed after\n"
        val crossed = "before <span><strong>x</span></strong> after\n"

        assertTrue(projections(unmatched).isEmpty())
        assertTrue(projections(crossed).isEmpty())
    }

    fun testStandaloneInlineBreakRemainsExactSourceInsteadOfBlankRasterProjection() {
        val source = "before<br/>after\n"

        assertTrue(projections(source).isEmpty())
    }

    fun testInlineBreakInsideBalancedFragmentRemainsPartOfOuterProjection() {
        val source = "before <span>top<br/>bottom</span> after\n"

        val projections = projections(source)

        assertEquals(1, projections.size)
        assertEquals("<span>top<br/>bottom</span>", projections.single().source)
    }

    fun testHostileHtmlIsStillParserSelectedForSeparateSanitizerDecision() {
        val source = """# Hostile

<script>window.markflowHostile = true;</script>

<img src="image.png" onerror="alert('active content')">
"""
        val projections = projections(source)

        assertTrue(projections.isNotEmpty())
        assertTrue(projections.any { it.source.contains("script", ignoreCase = true) })
        assertTrue(projections.any { it.source.contains("img", ignoreCase = true) })
    }

    fun testDegradedBasePlanProducesNoRawHtmlFragments() {
        val source = "<span>safe</span>"
        val degraded = NativeProjectionPlan(
            identity = ProjectionSourceIdentity(1L, source, 1L),
            projections = emptyList(),
            status = ProjectionPlanStatus.DEGRADED_TO_SOURCE,
            failureClass = "synthetic",
        )

        assertTrue(NativeRawHtmlProjectionPlanner.plan(degraded).isEmpty())
    }

    fun testRawHtmlPlannerReusesSharedAstPassWithoutFallbackReparse() {
        val source = "Before <span>safe</span> after.\n\n<div>\n<p>block</p>\n</div>\n"
        var parseCalls = 0
        val countingParse: (CharSequence) -> ASTNode = { text ->
            parseCalls += 1
            parseMarkdownAst(text)
        }
        val basePlan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(11L, source, 1L)),
            parseAst = countingParse,
        )
        assertEquals(ProjectionPlanStatus.READY, basePlan.status)
        assertNotNull(basePlan.rawHtmlProjections)
        assertEquals(1, parseCalls)

        val reused = NativeRawHtmlProjectionPlanner.plan(basePlan, parseAst = countingParse)
        assertSame(basePlan.rawHtmlProjections, reused)
        assertEquals(1, parseCalls)

        val synthetic = NativeProjectionPlan(
            identity = basePlan.identity,
            projections = basePlan.projections,
            status = ProjectionPlanStatus.READY,
            rawHtmlProjections = null,
        )
        val fallback = NativeRawHtmlProjectionPlanner.plan(synthetic, parseAst = countingParse)
        assertEquals(reused, fallback)
        assertEquals(2, parseCalls)
    }

    fun testRawHtmlExtractionFailurePreservesReadyOrdinaryPlanAndRethrowsCancellation() {
        val source = "# Heading\n\n**bold** and <span>inline</span>\n"
        var parseCalls = 0
        val countingParse: (CharSequence) -> ASTNode = { text ->
            parseCalls += 1
            parseMarkdownAst(text)
        }

        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(19L, source, 1L)),
            parseAst = countingParse,
            extractRawHtml = { _, _ -> throw IllegalStateException("synthetic raw-html failure") },
        )
        assertEquals(ProjectionPlanStatus.READY, plan.status)
        assertTrue(plan.projections.isNotEmpty())
        assertEquals(emptyList<NativeRawHtmlProjection>(), plan.rawHtmlProjections)
        assertTrue(NativeRawHtmlProjectionPlanner.plan(plan, parseAst = countingParse).isEmpty())
        assertEquals(1, parseCalls)

        val cancellation = runCatching {
            NativeMarkdownProjectionPlanner.plan(
                ProjectionSnapshot(ProjectionSourceIdentity(20L, source, 1L)),
                parseAst = countingParse,
                extractRawHtml = { _, _ -> throw ProcessCanceledException() },
            )
        }.exceptionOrNull()
        assertTrue(cancellation is ProcessCanceledException)
    }

    fun testDegradedBasePlanIgnoresPrecomputedRawHtmlFragments() {
        val source = "<span>safe</span>"
        val precomputed = listOf(
            NativeRawHtmlProjection(
                kind = NativeRawHtmlProjectionKind.INLINE,
                sourceRange = ProjectionRange(0, source.length),
                source = source,
            )
        )
        val degraded = NativeProjectionPlan(
            identity = ProjectionSourceIdentity(1L, source, 1L),
            projections = emptyList(),
            status = ProjectionPlanStatus.DEGRADED_TO_SOURCE,
            failureClass = "synthetic",
            rawHtmlProjections = precomputed,
        )

        assertTrue(NativeRawHtmlProjectionPlanner.plan(degraded).isEmpty())
    }

    fun testLargeDocumentSharedAstPassMatchesFallbackExactly() {
        val source = buildString {
            repeat(300) { i ->
                append("## Section $i\n\n")
                append("Paragraph $i with <span>inline $i</span> and filler text to reach large document size.\n\n")
                append("<div class=\"box\">\n<p>Block HTML payload $i repeated for sizing context and fidelity.</p>\n</div>\n\n")
                append("Extra prose padding line $i for realistic mixed markdown parsing overhead in editor buffers.\n\n")
            }
        }
        var parseCalls = 0
        val countingParse: (CharSequence) -> ASTNode = { text ->
            parseCalls += 1
            parseMarkdownAst(text)
        }
        val basePlan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(42L, source, 2L)),
            parseAst = countingParse,
        )
        assertEquals(ProjectionPlanStatus.READY, basePlan.status)
        assertEquals(1, parseCalls)

        val shared = NativeRawHtmlProjectionPlanner.plan(basePlan, parseAst = countingParse)
        assertEquals(600, shared.size)
        assertEquals(1, parseCalls)

        val fallback = NativeRawHtmlProjectionPlanner.plan(
            NativeProjectionPlan(
                identity = basePlan.identity,
                projections = basePlan.projections,
                status = ProjectionPlanStatus.READY,
                rawHtmlProjections = null,
            ),
            parseAst = countingParse,
        )
        assertEquals(fallback, shared)
        assertEquals(2, parseCalls)
    }

    private fun projections(source: String): List<NativeRawHtmlProjection> {
        val base = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(
                ProjectionSourceIdentity(
                    modificationStamp = 7L,
                    source = source,
                    configGeneration = 3L,
                )
            )
        )
        assertEquals(ProjectionPlanStatus.READY, base.status)
        return NativeRawHtmlProjectionPlanner.plan(base)
    }
}
