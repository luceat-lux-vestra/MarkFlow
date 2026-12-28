package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.view.IterationState
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Color
import java.awt.Font

class NativeComposedInlinePresentationTest : BasePlatformTestCase() {
    fun testComposedInactiveNativeFontLayoutAndSourceReveal() {
        val source =
            """
            Plain plainWord end.

            Italic *italicWord* end.

            Bold **boldWord** end.

            Combined ***tripleWord*** end.

            Outer **strongLeft *insideStrong* strongRight** end.

            Outer *italicLeft **insideItalic** italicRight* end.

            Link [***linkedWord***](https://example.invalid/737) end.

            Tail scratch.
            """.trimIndent() + "\n"
        myFixture.configureByText("composed-inline.md", source)
        val editor = myFixture.editor
        val document = editor.document
        val tail = source.indexOf("Tail scratch") + 2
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
        val controller =
            NativePresentationController(
                editor = editor,
                richPresentationEnabled = { true },
            )
        val observedOverlays = mutableSetOf<RangeHighlighter>()
        val combined = Font.BOLD or Font.ITALIC

        fun overlays(
            start: Int,
            end: Int,
        ) = editor.markupModel.allHighlighters.filter {
            it.isValid && it.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 2 &&
                it.startOffset <= start && it.endOffset >= end &&
                it.getTextAttributes(editor.colorsScheme)?.let { attrs ->
                    attrs.fontType == combined && attrs.foregroundColor == null && attrs.backgroundColor == null &&
                        attrs.effectColor == null
                } == true
        }
        try {
            val plan = requireNotNull(controller.currentPlan)
            val cases =
                linkedMapOf(
                    "plainWord" to Font.PLAIN,
                    "italicWord" to Font.ITALIC,
                    "boldWord" to Font.BOLD,
                    "tripleWord" to combined,
                    "strongLeft" to Font.BOLD,
                    "insideStrong" to combined,
                    "strongRight" to Font.BOLD,
                    "italicLeft" to Font.ITALIC,
                    "insideItalic" to combined,
                    "italicRight" to Font.ITALIC,
                    "linkedWord" to combined,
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
                val owned = overlays(start, end)
                assertEquals(
                    "only the composed font interval has an overlay: $token",
                    if (font == combined) 1 else 0,
                    owned.size,
                )
                observedOverlays += owned
            }

            val link = plan.projections.single { it.kind == NativeProjectionKind.LINK }
            val linkRange = link.contentRanges.single()
            val expectedLink = requireNotNull(editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR))
            val highlighter =
                editor.markupModel.allHighlighters.single {
                    it.isValid && it.textAttributesKey == EditorColors.REFERENCE_HYPERLINK_COLOR &&
                        it.startOffset == linkRange.startOffset && it.endOffset == linkRange.endOffset
                }
            assertEquals(HighlighterLayer.ADDITIONAL_SYNTAX + 1, highlighter.layer)
            assertEquals(HighlighterTargetArea.EXACT_RANGE, highlighter.targetArea)
            val linkStart = source.indexOf("linkedWord")
            val linkedAttributes = layoutAttributes(editor, linkStart, linkStart + "linkedWord".length)
            assertTrue(
                "composed font must retain native link foreground",
                linkedAttributes.all { it.foregroundColor == expectedLink.foregroundColor },
            )
            assertEquals(expectedLink.effectColor, highlighter.getTextAttributes(editor.colorsScheme)?.effectColor)
            assertEquals(expectedLink.effectType, highlighter.getTextAttributes(editor.colorsScheme)?.effectType)

            for (token in listOf("tripleWord", "linkedWord", "tripleWord", "linkedWord")) {
                val start = source.indexOf(token)
                val end = start + token.length
                val delimiters =
                    plan.projections
                        .filter {
                            it.kind in setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG, NativeProjectionKind.LINK) &&
                                it.sourceRange.contains(start) && it.sourceRange.contains(end - 1)
                        }.flatMap { it.syntaxRanges }
                        .distinct()
                assertTrue(delimiters.isNotEmpty())

                fun folded() = delimiters.all { editor.foldingModel.isOffsetCollapsed(it.startOffset) }
                assertTrue(folded())
                val before = overlays(start, end).single()
                observedOverlays += before
                editor.caretModel.moveToOffset(start + 2)
                assertTrue(
                    "active caret reveals original syntax: $token",
                    delimiters.none { editor.foldingModel.isOffsetCollapsed(it.startOffset) },
                )
                assertFalse("active syntax must retire its old overlay", before.isValid)
                assertTrue("active syntax must not receive a composed overlay", overlays(start, end).isEmpty())
                assertEquals(start + 2, editor.caretModel.offset)
                assertFalse(editor.selectionModel.hasSelection())
                editor.caretModel.moveToOffset(tail)
                assertTrue(folded())
                val restored = layoutAttributes(editor, start, end)
                assertTrue(restored.all { it.fontType == combined })
                if (token == "linkedWord") {
                    assertTrue(restored.all { it.foregroundColor == expectedLink.foregroundColor })
                }
                observedOverlays += overlays(start, end).single()
            }
            assertEquals(tail, editor.caretModel.offset)
            assertTrue(foreign.isValid)
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
        } finally {
            controller.dispose()
            assertTrue("disposal must not retire foreign markup", foreign.isValid)
            assertTrue("disposal must retire all observed composed presentation handles", observedOverlays.none { it.isValid })
            if (foreign.isValid) editor.markupModel.removeHighlighter(foreign)
        }
        assertEquals(source, document.text)
        assertEquals(stamp, document.modificationStamp)
    }

    // Research/test-only use of the pinned 2026.3 LineChunk.layout constructor.
    // Inspect actual merged attributes, not the existence of two independent highlighters.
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
