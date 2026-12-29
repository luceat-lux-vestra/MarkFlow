package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.view.IterationState
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Color
import java.awt.Font

class NativeComposedInlinePresentationTest : BasePlatformTestCase() {
    private companion object {
        const val TRIPLE_TOKEN = "tripleWord"
        const val LINKED_TOKEN = "linkedWord"
        const val OUTER_ITALIC_TOKEN = "italicLeft"
        const val INNER_BOLD_TOKEN = "insideItalic"
        const val TAIL_TOKEN = "Tail scratch"
        const val COMBINED = Font.BOLD or Font.ITALIC
    }

    fun testComposedInactiveNativeFontLayoutAndSourceReveal() {
        val source =
            """
            Plain plainWord end.

            Italic *italicWord* end.

            Bold **boldWord** end.

            Combined ***$TRIPLE_TOKEN*** end.

            Outer **strongLeft *insideStrong* strongRight** end.

            Outer *$OUTER_ITALIC_TOKEN **$INNER_BOLD_TOKEN** italicRight* end.

            Link [***$LINKED_TOKEN***](https://example.invalid/737) end.

            $TAIL_TOKEN.
            """.trimIndent() + "\n"
        myFixture.configureByText("composed-inline.md", source)
        val editor = myFixture.editor
        val document = editor.document
        val tail = source.indexOf(TAIL_TOKEN) + 2
        editor.caretModel.moveToOffset(tail)
        val stamp = document.modificationStamp
        val foreign =
            editor.markupModel.addRangeHighlighter(
                tail,
                tail + 1,
                HighlighterLayer.ADDITIONAL_SYNTAX,
                TextAttributes().apply { foregroundColor = Color.MAGENTA },
                HighlighterTargetArea.EXACT_RANGE,
            )
        val controller = NativePresentationController(editor = editor, richPresentationEnabled = { true })
        val listenerTreeWitness = Disposer.newCheckedDisposable()
        val observedOverlays = mutableSetOf<RangeHighlighter>()
        try {
            Disposer.register(controller, listenerTreeWitness)
            val plan = requireNotNull(controller.currentPlan)
            assertInactiveStyles(editor, source, observedOverlays)
            val expectedLink = assertLinkAuthority(editor, source, plan)
            repeat(2) {
                assertRevealCycle(editor, source, plan, tail, TRIPLE_TOKEN, observedOverlays, null)
                assertRevealCycle(editor, source, plan, tail, LINKED_TOKEN, observedOverlays, expectedLink)
            }
            assertActiveOuterSourceSemantics(editor, source, plan, tail, observedOverlays)
            assertEquals(tail, editor.caretModel.offset)
            assertTrue(foreign.isValid)
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
        } finally {
            controller.disposeAndRetireTree()
            assertTrue("disposal must retire registered listener children", listenerTreeWitness.isDisposed)
            assertTrue("disposal must not retire foreign markup", foreign.isValid)
            assertTrue("disposal must retire all observed composed presentation handles", observedOverlays.none { it.isValid })
            if (foreign.isValid) editor.markupModel.removeHighlighter(foreign)
        }
        assertEquals(source, document.text)
        assertEquals(stamp, document.modificationStamp)
    }

    fun testComposedLinkRevealsOwnedSyntaxWithoutChangingForeignDestinationFold() {
        val url = "https://example.invalid/737"
        val source = "Link [***$LINKED_TOKEN***]($url) end.\n\n$TAIL_TOKEN.\n"
        // Use an ordinary editor fixture and explicitly install the independent folding witness.
        // The product must not alter a foreign fold just to claim all syntax offsets visible.
        myFixture.configureByText("composed-foreign-link.txt", source)
        val editor = myFixture.editor
        val document = editor.document
        val stamp = document.modificationStamp
        val tail = source.indexOf(TAIL_TOKEN) + 2
        editor.caretModel.moveToOffset(tail)
        val foreignStart = source.indexOf(url)
        val foreignEnd = foreignStart + url.length
        var witness: FoldRegion? = null
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            witness = editor.foldingModel.addFoldRegion(foreignStart, foreignEnd, "independent URL fold")
            requireNotNull(witness).isExpanded = false
        }
        val foreign = requireNotNull(witness)
        val preexisting = editor.foldingModel.allFoldRegions.toList()
        val installedHandles = mutableListOf<FoldRegion>()
        val controller = NativePresentationController(editor = editor, richPresentationEnabled = { true })
        val listenerTreeWitness = Disposer.newCheckedDisposable()
        try {
            Disposer.register(controller, listenerTreeWitness)
            val plan = requireNotNull(controller.currentPlan)
            val start = source.indexOf(LINKED_TOKEN)
            val end = start + LINKED_TOKEN.length
            val syntaxRanges = enclosingInlineSyntaxRanges(plan, start, end)
            val offsets = syntaxOffsets(syntaxRanges).sorted()
            // LINK syntax includes the destination, not only the visible label's nested delimiters.
            assertTrue(
                "parser-proven link syntax includes the URL destination",
                offsets.containsAll((foreignStart until foreignEnd).toList()),
            )
            val ownedHandles =
                syntaxRanges.map { range ->
                    requireNotNull(editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset))
                }
            assertTrue(ownedHandles.none { it === foreign })
            assertTrue(ownedHandles.none { installed -> preexisting.any { it === installed } })
            installedHandles += ownedHandles
            assertTrue(ownedHandles.all { it.isValid && !it.isExpanded })
            assertTrue(offsets.all(editor.foldingModel::isOffsetCollapsed))
            repeat(2) {
                assertTrue(layoutAttributes(editor, start, end).all { it.fontType == COMBINED })
                editor.caretModel.moveToOffset(start + 2)
                assertEquals(start + 2, editor.caretModel.offset)
                assertTrue(ownedHandles.all { it.isValid && it.isExpanded })
                assertTrue(overlays(editor, start, end).isEmpty())
                assertForeignDestinationStillCollapsed(editor, foreign, foreignStart, foreignEnd, offsets)
                editor.caretModel.moveToOffset(tail)
                assertTrue(ownedHandles.all { it.isValid && !it.isExpanded })
                assertTrue(offsets.all(editor.foldingModel::isOffsetCollapsed))
                assertTrue(foreign.isValid && !foreign.isExpanded)
                assertSame(foreign, editor.foldingModel.getFoldRegion(foreignStart, foreignEnd))
            }
            assertEquals(tail, editor.caretModel.offset)
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
        } finally {
            controller.disposeAndRetireTree()
            assertTrue("disposal must retire registered listener children", listenerTreeWitness.isDisposed)
            assertTrue("disposal must retire all observed MarkFlow-owned syntax handles", installedHandles.none { it.isValid })
            assertTrue("foreign URL fold must survive MarkFlow disposal", foreign.isValid && !foreign.isExpanded)
            assertSame(foreign, editor.foldingModel.getFoldRegion(foreignStart, foreignEnd))
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                editor.foldingModel.removeFoldRegion(foreign)
            }
        }
        assertEquals(source, document.text)
        assertEquals(stamp, document.modificationStamp)
    }

    private fun assertForeignDestinationStillCollapsed(
        editor: Editor,
        foreign: FoldRegion,
        start: Int,
        end: Int,
        offsets: List<Int>,
    ) {
        assertTrue(foreign.isValid && !foreign.isExpanded)
        assertSame(foreign, editor.foldingModel.getFoldRegion(start, end))
        val residual = offsets.filter(editor.foldingModel::isOffsetCollapsed)
        assertEquals((start until end).toList(), residual)
        for (offset in residual) {
            assertSame(
                "only the preexisting foreign fold may conceal syntax",
                foreign,
                editor.foldingModel.getCollapsedRegionAtOffset(offset),
            )
        }
    }

    private fun overlays(
        editor: Editor,
        start: Int,
        end: Int,
    ) = editor.markupModel.allHighlighters.filter {
        it.isValid && it.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 2 &&
            it.startOffset <= start && it.endOffset >= end &&
            it.getTextAttributes(editor.colorsScheme)?.let { attrs ->
                attrs.fontType == COMBINED && attrs.foregroundColor == null && attrs.backgroundColor == null &&
                    attrs.effectColor == null
            } == true
    }

    private fun assertInactiveStyles(
        editor: Editor,
        source: String,
        observedOverlays: MutableSet<RangeHighlighter>,
    ) {
        val cases =
            linkedMapOf(
                "plainWord" to Font.PLAIN,
                "italicWord" to Font.ITALIC,
                "boldWord" to Font.BOLD,
                TRIPLE_TOKEN to COMBINED,
                "strongLeft" to Font.BOLD,
                "insideStrong" to COMBINED,
                "strongRight" to Font.BOLD,
                OUTER_ITALIC_TOKEN to Font.ITALIC,
                INNER_BOLD_TOKEN to COMBINED,
                "italicRight" to Font.ITALIC,
                LINKED_TOKEN to COMBINED,
            )
        for ((token, font) in cases) {
            val start = source.indexOf(token)
            val end = start + token.length
            assertTrue("fixture token $token must be visible", (start until end).none(editor.foldingModel::isOffsetCollapsed))
            val attributes = layoutAttributes(editor, start, end)
            assertTrue("missing layout attributes for $token", attributes.isNotEmpty())
            assertTrue(
                "native layout did not compose $token: ${attributes.map { it.fontType }}",
                attributes.all { it.fontType == font },
            )
            val owned = overlays(editor, start, end)
            assertEquals("only the composed font interval has an overlay: $token", if (font == COMBINED) 1 else 0, owned.size)
            observedOverlays += owned
        }
    }

    private fun assertLinkAuthority(
        editor: Editor,
        source: String,
        plan: NativeProjectionPlan,
    ): TextAttributes {
        val link = plan.projections.single { it.kind == NativeProjectionKind.LINK }
        val linkRange = link.contentRanges.single()
        val expected = requireNotNull(editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR))
        val highlighter =
            editor.markupModel.allHighlighters.single {
                it.isValid && it.textAttributesKey == EditorColors.REFERENCE_HYPERLINK_COLOR &&
                    it.startOffset == linkRange.startOffset && it.endOffset == linkRange.endOffset
            }
        assertEquals(HighlighterLayer.ADDITIONAL_SYNTAX + 1, highlighter.layer)
        assertEquals(HighlighterTargetArea.EXACT_RANGE, highlighter.targetArea)
        val start = source.indexOf(LINKED_TOKEN)
        val attrs = layoutAttributes(editor, start, start + LINKED_TOKEN.length)
        assertMergedLinkAppearance(attrs, expected)
        assertEquals(expected.effectColor, highlighter.getTextAttributes(editor.colorsScheme)?.effectColor)
        assertEquals(expected.effectType, highlighter.getTextAttributes(editor.colorsScheme)?.effectType)
        return expected
    }

    private fun assertMergedLinkAppearance(
        attributes: List<TextAttributes>,
        expected: TextAttributes,
    ) {
        assertTrue("actual native link layout must have attributes", attributes.isNotEmpty())
        assertTrue("composed font must retain native link foreground", attributes.all { it.foregroundColor == expected.foregroundColor })
        // When the scheme defines a link effect, the composed overlay must preserve that
        // effective effect as well. If no effect is declared, independently owned platform
        // effects need not be absent; the prior raw link-key assertion still applies.
        if (expected.effectColor != null) {
            assertTrue(
                "composed font must retain the actual merged native link effect",
                attributes.all { it.effectColor == expected.effectColor && it.effectType == expected.effectType },
            )
        }
    }

    private fun enclosingInlineSyntaxRanges(
        plan: NativeProjectionPlan,
        start: Int,
        end: Int,
    ): List<ProjectionRange> =
        plan.projections
            .filter {
                it.kind in setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG, NativeProjectionKind.LINK) &&
                    it.sourceRange.contains(start) && it.sourceRange.contains(end - 1)
            }.flatMap { it.syntaxRanges }
            .distinct()

    private fun syntaxOffsets(ranges: List<ProjectionRange>): List<Int> =
        ranges.flatMap { (it.startOffset until it.endOffset).toList() }.distinct()

    private fun assertRevealCycle(
        editor: Editor,
        source: String,
        plan: NativeProjectionPlan,
        tail: Int,
        token: String,
        observedOverlays: MutableSet<RangeHighlighter>,
        expectedLink: TextAttributes?,
    ) {
        val start = source.indexOf(token)
        val end = start + token.length
        val offsets = syntaxOffsets(enclosingInlineSyntaxRanges(plan, start, end))
        assertTrue(offsets.isNotEmpty())
        assertTrue("every inactive syntax offset must be concealed", offsets.all(editor.foldingModel::isOffsetCollapsed))
        val before = overlays(editor, start, end).single()
        observedOverlays += before
        editor.caretModel.moveToOffset(start + 2)
        assertEquals(start + 2, editor.caretModel.offset)
        assertFalse(editor.selectionModel.hasSelection())
        assertTrue(
            "active caret reveals all original syntax offsets: $token",
            offsets.none(editor.foldingModel::isOffsetCollapsed),
        )
        assertFalse("active syntax must retire its old overlay", before.isValid)
        assertTrue("active syntax must not receive a composed overlay", overlays(editor, start, end).isEmpty())
        editor.caretModel.moveToOffset(tail)
        assertTrue("all inactive syntax offsets reconcealed", offsets.all(editor.foldingModel::isOffsetCollapsed))
        val restored = layoutAttributes(editor, start, end)
        assertTrue(restored.all { it.fontType == COMBINED })
        if (expectedLink != null) assertMergedLinkAppearance(restored, expectedLink)
        observedOverlays += overlays(editor, start, end).single()
    }

    private fun assertActiveOuterSourceSemantics(
        editor: Editor,
        source: String,
        plan: NativeProjectionPlan,
        tail: Int,
        observedOverlays: MutableSet<RangeHighlighter>,
    ) {
        // Caret entering the outer emphasis intentionally reveals source and retires its
        // semantic markup. Do not invent a composed font from the now-active projection.
        val inner = source.indexOf(INNER_BOLD_TOKEN)
        val end = inner + INNER_BOLD_TOKEN.length
        val before = overlays(editor, inner, end).single()
        observedOverlays += before
        val caret = source.indexOf(OUTER_ITALIC_TOKEN) + 2
        editor.caretModel.moveToOffset(caret)
        assertEquals(caret, editor.caretModel.offset)
        assertFalse(before.isValid)
        assertTrue("active outer markup must not supply an inactive composed font", overlays(editor, inner, end).isEmpty())
        val innerStrong =
            plan.projections
                .single {
                    it.kind == NativeProjectionKind.STRONG &&
                        it.sourceRange.contains(inner) && it.sourceRange.contains(end - 1)
                }.sourceRange
        val retained =
            editor.markupModel.allHighlighters.filter {
                it.isValid && it.startOffset == innerStrong.startOffset && it.endOffset == innerStrong.endOffset &&
                    it.layer == HighlighterLayer.ADDITIONAL_SYNTAX && it.targetArea == HighlighterTargetArea.EXACT_RANGE &&
                    it.getTextAttributes(editor.colorsScheme)?.let { attrs ->
                        attrs.fontType == Font.BOLD && attrs.foregroundColor == null &&
                            attrs.backgroundColor == null && attrs.effectColor == null
                    } == true
            }
        // Assert the exact inactive semantic range, not the final active-source glyph style;
        // bundled platform syntax may independently color/style the visible Markdown source.
        assertEquals("inactive inner strong retains its exact font-only range", 1, retained.size)
        editor.caretModel.moveToOffset(tail)
        assertTrue(layoutAttributes(editor, inner, end).all { it.fontType == COMBINED })
        observedOverlays += overlays(editor, inner, end).single()
    }

    // Research/test-only use of the pinned 2026.3 IterationState constructor with the flags used by LineChunk.layout.
    // Inspect actual merged attributes, rather than merely the existence of independent highlighters.
    private fun layoutAttributes(
        editor: Editor,
        start: Int,
        end: Int,
    ): List<TextAttributes> {
        val line = editor.document.getLineNumber(start)
        val iterator =
            IterationState(
                editor as EditorEx,
                editor.document.getLineStartOffset(line),
                editor.document.getLineEndOffset(line),
                null,
                false,
                true,
                false,
                false,
            )
        val attributes = mutableListOf<TextAttributes>()
        var covered = start
        while (!iterator.atEnd()) {
            val a = maxOf(start, iterator.startOffset)
            val b = minOf(end, iterator.endOffset)
            if (a < b) {
                assertEquals(covered, a)
                attributes += iterator.mergedAttributes.clone()
                covered = b
            }
            if (iterator.endOffset >= end) break
            val before = iterator.endOffset
            iterator.advance()
            assertTrue(iterator.atEnd() || iterator.endOffset > before)
        }
        assertEquals("actual native layout must cover the entire token", end, covered)
        return attributes
    }
}
