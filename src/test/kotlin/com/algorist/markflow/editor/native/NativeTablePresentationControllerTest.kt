package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.impl.EditorImpl
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JPanel

class NativeTablePresentationControllerTest : BasePlatformTestCase() {
    fun testParserProvenRowsBecomeStructuredTableModelWithoutSourceReconstruction() {
        val source = """Before

| Name | Value |
| --- | ---: |
| alpha | 1 |
| beta | `2\|3` |

After
"""
        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(
                ProjectionSourceIdentity(
                    modificationStamp = 1L,
                    source = source,
                    configGeneration = 0L,
                )
            )
        )

        val model = NativeTableProjectionPlanner.plan(plan).single()

        assertEquals(source.indexOf("| Name"), model.sourceRange.startOffset)
        assertEquals(model.sourceRange.startOffset + 1, model.firstContentOffset)
        assertEquals(3, model.rows.size)
        assertTrue(model.rows.first().header)
        assertEquals(listOf("Name", "Value"), model.rows.first().cells.map(NativeTableCellModel::sourceText))
        assertEquals(listOf("alpha", "1"), model.rows[1].cells.map(NativeTableCellModel::sourceText))
        assertFalse(model.rows[2].header)
        assertEquals(listOf("beta", "`2\\|3`"), model.rows[2].cells.map(NativeTableCellModel::sourceText))
        assertEquals("| Name | Value |", source.substring(model.rows.first().sourceRange.startOffset, model.rows.first().sourceRange.endOffset))
    }

    fun testParserOwnedSeparatorProducesLeftCenterRightColumnAlignment() {
        val source = """| left | center | right |
| :--- | :----: | ---: |
| plain | centered | 100 |
"""
        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L))
        )
        val tableProjection = plan.projections.single { it.kind == NativeProjectionKind.TABLE }
        assertEquals(1, tableProjection.syntaxRanges.size)
        assertEquals(
            ":--- | :----: | ---:",
            source.substring(
                tableProjection.syntaxRanges.single().startOffset,
                tableProjection.syntaxRanges.single().endOffset,
            ).trim('|', ' ', '\n', '\r'),
        )

        val model = NativeTableProjectionPlanner.plan(plan).single()
        assertEquals(
            listOf(
                NativeTableAlignment.LEFT,
                NativeTableAlignment.CENTER,
                NativeTableAlignment.RIGHT,
            ),
            model.alignments,
        )
        assertEquals(source, plan.identity.source)
    }

    fun testTableRendererComputesAlignmentSpecificTextOriginsWithinCellPadding() {
        myFixture.configureByText("alignment.md", "plain\n")
        val renderer = NativeTableInlayRenderer(
            myFixture.editor,
            NativeTableModel(
                sourceRange = ProjectionRange(0, 1),
                rows = emptyList(),
                alignments = emptyList(),
            ),
        )

        val chrome = NativePresentationLayoutPolicy(myFixture.editor).tableChrome()
        val cellWidth = chrome.minimumColumnWidth * 2
        val textWidth = chrome.minimumColumnWidth / 2
        assertEquals(100 + chrome.cellPadding, renderer.alignedTextStartX(100, cellWidth, textWidth, NativeTableAlignment.LEFT))
        assertEquals(100 + (cellWidth - textWidth) / 2, renderer.alignedTextStartX(100, cellWidth, textWidth, NativeTableAlignment.CENTER))
        assertEquals(100 + cellWidth - chrome.cellPadding - textWidth, renderer.alignedTextStartX(100, cellWidth, textWidth, NativeTableAlignment.RIGHT))
        assertEquals(
            "clipped text must consume the full padded width rather than drift outside the cell",
            100 + chrome.cellPadding,
            renderer.alignedTextStartX(100, cellWidth, cellWidth * 2, NativeTableAlignment.CENTER),
        )
    }

    fun testSharedTableChromeFitsColumnsWithoutLosingReadabilityFloorOrGridEdge() {
        myFixture.configureByText("table-chrome.md", "plain")
        val policy = NativePresentationLayoutPolicy(myFixture.editor)
        val chrome = policy.tableChrome()
        val floor = chrome.minimumColumnWidth
        val ceiling = chrome.maximumColumnWidth
        assertEquals(policy.typographicGutter(), chrome.cellPadding)
        assertEquals(policy.typographicGutter(), chrome.viewportInset)
        assertEquals(policy.compactInset(), chrome.baselineInset)
        assertTrue(chrome.rowHeight > myFixture.editor.lineHeight)
        assertTrue(ceiling > floor)
        val preferred = listOf(floor, ceiling, ceiling)
        val intrinsic = chrome.gridWidth(preferred)
        assertEquals(preferred, chrome.fitColumns(preferred, intrinsic))
        val budget = chrome.gridWidth(listOf(floor, floor, floor)) + (ceiling - floor) / 2
        val fitted = chrome.fitColumns(preferred, budget)
        assertEquals(budget, chrome.gridWidth(fitted))
        assertTrue(fitted.zip(preferred).all { (actual, desired) -> actual in floor..desired })
        assertEquals(floor, fitted.first())
        val narrow = chrome.fitColumns(preferred, 1)
        assertEquals(listOf(floor, floor, floor), narrow)
        assertEquals(floor * 3 + 1, chrome.gridWidth(narrow))
        assertEquals(chrome.rowHeight * 3 + 1, chrome.gridHeight(3))
        assertEquals(intrinsic, resolveNativePresentationWidth(0, 0, chrome.viewportInset) { intrinsic })
        val monotonicPreferred = listOf(floor + 2, floor + 1, floor + 2)
        var previousFitted: List<Int>? = null
        for (available in (floor * 3)..monotonicPreferred.sum()) {
            val current = fitNativeTableColumns(monotonicPreferred, floor, available)
            assertEquals(available, current.sum())
            assertTrue(current.zip(monotonicPreferred).all { (actual, desired) -> actual in floor..desired })
            previousFitted?.let { previous ->
                assertTrue(
                    "Column widths must not shrink as available width grows ($previous -> $current at $available)",
                    current.zip(previous).all { (after, before) -> after >= before },
                )
            }
            previousFitted = current
        }
    }

    fun testShowingTableRelayoutPreservesSourceAndReportsPaintedGridWidth() {
        val source = """Before

| Short | Longer header |
| :--- | ---: |
| alpha | A long descriptive cell for viewport geometry |

After
"""
        myFixture.configureByText("table-viewport.md", source)
        val editor = myFixture.editor as EditorImpl
        val originalFontSize = editor.colorsScheme.editorFontSize2D
        val document = editor.document
        val stamp = document.modificationStamp
        editor.caretModel.moveToOffset(document.textLength)
        val originalParent = editor.component.parent
        val window = JFrame("MarkFlow table viewport relayout")
        val reserve = JPanel().apply { preferredSize = Dimension(0, 0) }
        var controller: NativePresentationController? = null
        try {
            window.contentPane.add(editor.component, BorderLayout.CENTER)
            window.contentPane.add(reserve, BorderLayout.EAST)
            val chrome = NativePresentationLayoutPolicy(editor).tableChrome()
            val expandedViewportTarget = chrome.maximumColumnWidth * 2 + chrome.viewportInset * 2 + 1
            val naturalSize = editor.component.preferredSize
            // Pack one broad, showing frame. Resize the real editor viewport through its
            // sibling layout reserve rather than depending on a second native peer resize
            // acknowledgement (the Xvfb fixture can retain the preceding narrow frame).
            window.contentPane.preferredSize = Dimension(
                expandedViewportTarget + naturalSize.width.coerceAtLeast(1), naturalSize.height.coerceAtLeast(1),
            )
            window.pack()
            window.isVisible = true
            val fixedFrameWidth = window.width
            awaitTableViewport(window, editor, reserve, "packed broad", fixedFrameWidth, 0) {
                it >= expandedViewportTarget
            }
            assertTrue(editor.contentComponent.isShowing)
            val packedViewport = editor.scrollingModel.visibleArea.width
            val reservedWidth = packedViewport - chrome.minimumColumnWidth
            assertTrue(reservedWidth > 0)
            val narrowViewportLimit = chrome.gridWidth(listOf(chrome.minimumColumnWidth, chrome.minimumColumnWidth)) +
                chrome.viewportInset * 2
            reserve.preferredSize = Dimension(reservedWidth, 0)
            window.contentPane.invalidate()
            window.validate()
            awaitTableViewport(window, editor, reserve, "narrow (below $narrowViewportLimit)", fixedFrameWidth, reservedWidth) {
                it in 1 until narrowViewportLimit
            }
            controller = NativePresentationController(editor = editor, richPresentationEnabled = { true })
            val inlay = editor.inlayModel.getBlockElementsInRange(0, document.textLength)
                .single { it.renderer is NativeTableInlayRenderer }
            val renderer = inlay.renderer as NativeTableInlayRenderer
            inlay.update()
            val narrowWidth = inlay.widthInPixels
            assertEquals(chrome.gridWidth(renderer.columnWidths()), narrowWidth)
            val narrowViewport = editor.scrollingModel.visibleArea.width
            assertTrue(
                "Table inlay creation must retain the narrow viewport: actual=$narrowViewport, limit=$narrowViewportLimit",
                narrowViewport in 1 until narrowViewportLimit,
            )
            // Negative control: the actual narrow geometry must not satisfy the broad oracle.
            assertTrue(narrowViewport < expandedViewportTarget)
            assertEquals(reservedWidth, reserve.width)
            reserve.preferredSize = Dimension(0, 0)
            window.contentPane.invalidate()
            window.validate()
            awaitTableViewport(window, editor, reserve, "expanded (above $narrowViewport)", fixedFrameWidth, 0) {
                it > narrowViewport && it >= expandedViewportTarget
            }
            assertTrue(editor.scrollingModel.visibleArea.width > narrowViewport)
            assertTrue(inlay.isValid)
            assertTrue(inlay.widthInPixels > narrowWidth)
            val currentChrome = NativePresentationLayoutPolicy(editor).tableChrome()
            assertEquals(currentChrome.gridWidth(renderer.columnWidths()), inlay.widthInPixels)
            assertEquals(renderer.columnWidths(), renderer.columnWidths(currentChrome, inlay.widthInPixels))
            assertEquals(currentChrome.gridHeight(2), inlay.heightInPixels)
            val stableWindowWidth = window.width
            val heightBeforeFontChange = inlay.heightInPixels
            editor.setFontSize(originalFontSize + 6f)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(stableWindowWidth, window.width)
            val enlargedChrome = NativePresentationLayoutPolicy(editor).tableChrome()
            assertTrue(inlay.isValid)
            assertTrue(inlay.heightInPixels > heightBeforeFontChange)
            assertEquals(enlargedChrome.gridHeight(2), inlay.heightInPixels)
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
        } finally {
            controller?.dispose()
            editor.setFontSize(originalFontSize)
            window.contentPane.remove(editor.component)
            window.dispose()
            originalParent?.add(editor.component)
            originalParent?.revalidate()
        }
        assertEquals(source, document.text)
        assertEquals(stamp, document.modificationStamp)
    }

    // Observe actual showing editor and sibling geometry in the fixed frame.
    // Wait for fixture viewport geometry only, never for a renderer/inlay assertion.
    private fun awaitTableViewport(
        window: JFrame,
        editor: EditorImpl,
        reserve: JPanel,
        stage: String,
        expectedFrameWidth: Int,
        expectedReserveWidth: Int,
        acceptsWidth: (Int) -> Boolean,
    ) {
        fun geometry(): String =
            "Table viewport $stage: expectedFrame=$expectedFrameWidth, actualFrame=${window.width}, " +
                "expectedReserve=$expectedReserveWidth, actualReserve=${reserve.width}, " +
                "contentPane=${window.contentPane.width}, editor=${editor.component.width}, " +
                "visibleArea=${editor.scrollingModel.visibleArea.width}, showing=${editor.contentComponent.isShowing}"

        fun isReady(): Boolean =
            window.width == expectedFrameWidth && reserve.width == expectedReserveWidth &&
                editor.contentComponent.isShowing && acceptsWidth(editor.scrollingModel.visibleArea.width)

        PlatformTestUtil.waitWithEventsDispatching({ geometry() }, { isReady() }, 5)
        // Preserve the normal event drain after resize before checking the production inlays.
        val drained = PlatformTestUtil.dispatchAllEventsInIdeEventQueue(System.nanoTime() + TimeUnit.SECONDS.toNanos(5))
        assertTrue("Table viewport event drain timed out: ${geometry()}", drained)
        assertTrue(geometry(), isReady())
        println(geometry())
    }

    fun testTableRendererPaintedInclusiveEdgesSurviveAllocatedClip() {
        val source = """Before

| Short | Longer header |
| :--- | ---: |
| alpha | A long descriptive cell that exceeds minimum column width |

After
"""
        myFixture.configureByText("table-painted-edges.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.textLength)
        val controller = NativePresentationController(editor = editor, richPresentationEnabled = { true })
        try {
            val inlay = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                .single { it.renderer is NativeTableInlayRenderer }
            val renderer = inlay.renderer as NativeTableInlayRenderer
            val chrome = NativePresentationLayoutPolicy(editor).tableChrome()
            val height = chrome.gridHeight(2)
            val intrinsicWidth = chrome.gridWidth(renderer.columnWidths(chrome, Int.MAX_VALUE))
            val overflowWidth = chrome.gridWidth(renderer.columnWidths(chrome, 1))
            assertTrue(intrinsicWidth > overflowWidth)
            val attributes = TextAttributes().apply {
                foregroundColor = Color.BLACK
                backgroundColor = Color.WHITE
            }
            for (width in listOf(intrinsicWidth, overflowWidth)) {
                val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
                val g2 = image.createGraphics()
                try {
                    g2.setClip(0, 0, width, height)
                    renderer.paint(inlay, g2 as Graphics, Rectangle(0, 0, width, height), attributes)
                } finally {
                    g2.dispose()
                }
                assertEquals("Right outer border must survive allocated clip ($width x $height)", Color.BLACK.rgb, image.getRGB(width - 1, height / 2))
                assertEquals("Bottom outer border must survive allocated clip ($width x $height)", Color.BLACK.rgb, image.getRGB(width / 2, height - 1))
                assertEquals("Bottom-right corner must survive allocated clip ($width x $height)", Color.BLACK.rgb, image.getRGB(width - 1, height - 1))
            }
        } finally {
            controller.dispose()
        }
    }

    fun testWideTablePaintsFullEscapedPipeRunsWhenRoundedGlyphWidthsOverstateAdvance() {
        val source = """| left | right |
| :--- | ---: |
| escaped \| pipe | `code \| literal` |

After
"""
        myFixture.configureByText("table-fractional-glyphs.md", source)
        val editor = myFixture.editor
        val component = editor.contentComponent
        val font = component.font
        val texts = listOf("escaped | pipe", "code | literal")
        // Simulate overeager isolated-glyph rounding on the FontMetrics itself,
        // including the direct measurement path used by the old clipping loop.
        val measuredEditor = editorWithRoundedGlyphMetrics(editor) { width -> width + maxOf(4, width) }
        val (document, stamp) = editor.document.let { it to it.modificationStamp }
        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(document, 0L))
        val model = NativeTableProjectionPlanner.plan(plan).single()
        editor.caretModel.moveToOffset(document.textLength)
        val controller = NativePresentationController(editor = editor, richPresentationEnabled = { true })
        try {
            val inlay = editor.inlayModel.getBlockElementsInRange(0, document.textLength)
                .single { it.renderer is NativeTableInlayRenderer }
            val renderer = NativeTableInlayRenderer(measuredEditor, model)
            val chrome = NativePresentationLayoutPolicy(measuredEditor).tableChrome()
            val columns = renderer.columnWidths(chrome, Int.MAX_VALUE)
            val width = chrome.gridWidth(columns)
            val height = chrome.gridHeight(2)
            val actual = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            val actualGraphics = actual.createGraphics()
            val expected = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            val expectedGraphics = expected.createGraphics()
            listOf(actualGraphics, expectedGraphics).forEach { graphics ->
                graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF)
            }
            val attributes = TextAttributes().apply {
                foregroundColor = Color.BLACK
                backgroundColor = Color.WHITE
            }
            val metrics = measuredEditor.contentComponent.getFontMetrics(font)
            val baseline = chrome.rowHeight + maxOf(
                metrics.ascent + chrome.baselineInset,
                (chrome.rowHeight + metrics.ascent - metrics.descent) / 2,
            )
            try {
                renderer.paint(inlay, actualGraphics as Graphics, Rectangle(0, 0, width, height), attributes)
                expectedGraphics.color = Color.BLACK
                expectedGraphics.font = font
                var x = 0
                texts.forEachIndexed { index, text ->
                    val whole = metrics.stringWidth(text)
                    assertEquals(component.getFontMetrics(font).stringWidth(text), whole)
                    val isolated = text.sumOf { metrics.stringWidth(it.toString()) }
                    val available = chrome.contentWidth(columns[index])
                    assertTrue("fixture must fit the full run but not its separately rounded glyphs: $text",
                        whole <= available && isolated > available)
                    val alignment = if (index == 0) NativeTableAlignment.LEFT else NativeTableAlignment.RIGHT
                    expectedGraphics.drawString(
                        text, renderer.alignedTextStartX(x, columns[index], whole, alignment, chrome), baseline,
                    )
                    val inkBounds = Rectangle(x + 1, chrome.rowHeight + 1, columns[index] - 1, chrome.rowHeight - 1)
                    val expectedInk = blackPixels(expected, inkBounds)
                    val actualInk = blackPixels(actual, inkBounds)
                    assertTrue("empty reference glyphs for '$text'", expectedInk.isNotEmpty())
                    assertTrue(
                        "incomplete '$text': whole=$whole glyphs=$isolated available=$available " +
                            "expected ink=${expectedInk.size} actual ink=${actualInk.size}",
                        expectedInk == actualInk,
                    )
                    x += columns[index]
                }
            } finally {
                expectedGraphics.dispose()
                actualGraphics.dispose()
            }
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
        } finally {
            controller.dispose()
        }
    }

    fun testOverflowingInlineCodePaintsEllipsisWhenIsolatedGlyphAdvancesUndercount() {
        val text = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen tail"
        val source = "| left | right |\n| :--- | ---: |\n|" +
            " first second third fourth fifth sixth seventh eighth ninth tenth eleventh twelfth | `$text` |\n\nAfter"
        myFixture.configureByText("table-overflow-rounding.md", source)
        val editor = myFixture.editor
        val document = editor.document
        val stamp = document.modificationStamp
        editor.caretModel.moveToOffset(document.textLength)
        val model = NativeTableProjectionPlanner.plan(
            NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(document, 0L)),
        ).single()
        val controller = NativePresentationController(editor = editor, richPresentationEnabled = { true })
        try {
            val inlay = editor.inlayModel.getBlockElementsInRange(0, document.textLength)
                .single { it.renderer is NativeTableInlayRenderer }
            val font = editor.contentComponent.font
            // Model the opposite rounding direction: isolated advances undercount,
            // whereas complete prefix measurement and ellipsis retain actual widths.
            val measuredEditor = editorWithRoundedGlyphMetrics(editor) { width -> width / 2 }
            val metrics = measuredEditor.contentComponent.getFontMetrics(font)
            val realMetrics = editor.contentComponent.getFontMetrics(font)
            val ellipsis = "…"
            val ellipsisWidth = metrics.stringWidth(ellipsis)
            assertEquals(realMetrics.stringWidth(ellipsis), ellipsisWidth)
            val renderer = NativeTableInlayRenderer(measuredEditor, model)
            val chrome = NativePresentationLayoutPolicy(measuredEditor).tableChrome()
            val height = chrome.gridHeight(2)
            val attrs = TextAttributes().apply {
                foregroundColor = Color.BLACK
                backgroundColor = Color.WHITE
            }
            val y = chrome.rowHeight + maxOf(
                metrics.ascent + chrome.baselineInset,
                (chrome.rowHeight + metrics.ascent - metrics.descent) / 2,
            )
            for (width in listOf(433, 664, 720)) {
                val cols = renderer.columnWidths(chrome, width)
                val capacity = chrome.contentWidth(cols[1])
                assertEquals(realMetrics.stringWidth(text), metrics.stringWidth(text))
                assertTrue("fixture must overflow at width $width", realMetrics.stringWidth(text) > capacity)
                val textBudget = capacity - ellipsisWidth
                var isolatedWidth = 0
                val isolatedPrefix = text.takeWhile { glyph ->
                    isolatedWidth += metrics.stringWidth(glyph.toString())
                    isolatedWidth <= textBudget
                }
                assertTrue("fixture must overrun the ellipsis budget with isolated advances at width $width",
                    realMetrics.stringWidth(isolatedPrefix) > textBudget)
                val prefix = (0..text.length).takeWhile { realMetrics.stringWidth(text.substring(0, it)) <= textBudget }
                    .last().let { text.substring(0, it) }
                val x = cols[0] + chrome.cellPadding
                val actual = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
                val expected = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
                val ga = actual.createGraphics()
                val ge = expected.createGraphics()
                try {
                    for (g in listOf(ga, ge)) {
                        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF)
                    }
                    ga.clipRect(0, 0, width, height)
                    renderer.paint(inlay, ga as Graphics, Rectangle(0, 0, width, height), attrs)
                    ge.color = Color.BLACK
                    ge.font = font
                    ge.drawString(prefix, x, y)
                    ge.drawString(ellipsis, x + realMetrics.stringWidth(prefix), y)
                } finally {
                    ga.dispose()
                    ge.dispose()
                }
                val area = Rectangle(cols[0] + 1, chrome.rowHeight + 1, cols[1] - 1, chrome.rowHeight - 1)
                val want = blackPixels(expected, area)
                assertTrue(want.isNotEmpty())
                assertTrue("Expected a fitted prefix and visible ellipsis at $width px", want == blackPixels(actual, area))
            }
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
        } finally {
            controller.dispose()
        }
    }

    fun testOverflowPrefixRespectsShapingBudgetAndGraphemeBoundaries() {
        val text = "A\u0301😀B"
        val fits = fitNativeTablePrefix(text, 1) { it.codePointCount(0, it.length) }
        assertEquals("", fits)
        val measures = mapOf("A\u0301" to 2, "A\u0301😀" to 6, text to 5)
        val prefix = fitNativeTablePrefix(text, 4) { measures.getValue(it) }
        assertEquals("A\u0301", prefix)
        assertTrue(measures.getValue(prefix) <= 4)
        val emojiBudget = fitNativeTablePrefix("😀Z", 1) { it.codePointCount(0, it.length) }
        assertEquals("😀", emojiBudget)
    }

    fun testOverflowPrefixBoundsMeasurementsForVeryLongCells() {
        val text = "x".repeat(131_072)
        var measures = 0
        var measuredCodeUnits = 0
        val prefix = fitNativeTablePrefix(text, 40) {
            measures++
            measuredCodeUnits += it.length
            it.length
        }
        assertEquals("x".repeat(40), prefix)
        assertTrue("Expected logarithmic width probes, got $measures", measures <= 19)
        assertTrue("A narrow repaint measured $measuredCodeUnits code units", measuredCodeUnits < 512)
    }

    fun testOverflowDoesNotSplitGraphemeAcrossMarkdownStyleRuns() {
        val source = "| label |\n| --- |\n| A*👩*‍💻ZZ |"
        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L)),
        )
        val cell = NativeTableProjectionPlanner.plan(plan).single().rows[1].cells.single()
        val runs = cell.displayRuns
        assertEquals(listOf("A", "👩", "‍💻ZZ"), runs.map { it.text })
        assertEquals(NativeTableInlineStyle.EMPHASIS, runs[1].style)
        val text = runs.joinToString("") { it.text }
        val width: (NativeTableTextRun, String) -> Int = { _, part -> part.codePointCount(0, part.length) }
        assertEquals("A", text.take(fitNativeTableRuns(cell, 2, width)))
        assertEquals("A👩‍💻", text.take(fitNativeTableRuns(cell, 4, width)))
    }

    fun testOverflowAcrossManyRunsMeasuresOnlyTheVisibleBracket() {
        val runs = List(4096) { index ->
            NativeTableTextRun("abcdefgh", if (index % 2 == 0) NativeTableInlineStyle.PLAIN else NativeTableInlineStyle.EMPHASIS)
        }
        val cell = NativeTableCellModel(ProjectionRange(0, 32768), "", runs)
        val display = cell.displayText
        var measured = 0
        repeat(5) {
            assertEquals(40, fitNativeTableRuns(cell, 40) { _, slice ->
                measured += slice.length
                slice.length
            })
            assertSame(display, cell.displayText)
        }
        assertTrue("Measured outside the clipping bracket: $measured", measured < 5 * 512)
    }

    /** Keep the real editor/inlay and Graphics2D drawing; only the renderer's isolated glyph measurements vary. */
    private fun editorWithRoundedGlyphMetrics(editor: Editor, adjustGlyphWidth: (Int) -> Int): Editor {
        val original = editor.contentComponent
        val component = object : JComponent() {
            override fun getFontMetrics(font: Font): FontMetrics {
                val measured = original.getFontMetrics(font)
                return object : FontMetrics(font) {
                    override fun getFontRenderContext() = measured.fontRenderContext
                    override fun getAscent() = measured.ascent
                    override fun getDescent() = measured.descent
                    override fun getLeading() = measured.leading
                    override fun getHeight() = measured.height
                    override fun charWidth(ch: Char) = measured.charWidth(ch)
                    override fun charWidth(codePoint: Int) = measured.charWidth(codePoint)
                    override fun stringWidth(str: String): Int {
                        val width = measured.stringWidth(str)
                        return if (str.length == 1 && str != "…") adjustGlyphWidth(width) else width
                    }
                }
            }
        }.apply {
            font = original.font
            size = original.size
        }
        return object : Editor by editor {
            override fun getContentComponent() = component
        }
    }

    private fun blackPixels(image: BufferedImage, bounds: Rectangle): Set<Pair<Int, Int>> = buildSet {
        for (y in bounds.y until bounds.y + bounds.height) {
            for (x in bounds.x until bounds.x + bounds.width) {
                if (image.getRGB(x, y) == Color.BLACK.rgb) add(x to y)
            }
        }
    }

    fun testParserOwnedEmphasisStrongInlineCodeAndSimpleLinkBecomeSemanticCellRuns() {
        val source = """| kind | emphasis | strong | link | code |
| --- | --- | --- | --- | --- |
| plain | *emphasis* | **strong** | [link](https://example.com) | `code` |
"""
        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L))
        )
        val model = NativeTableProjectionPlanner.plan(plan).single()
        val body = model.rows[1]

        assertEquals(
            listOf("plain", "*emphasis*", "**strong**", "[link](https://example.com)", "`code`"),
            body.cells.map(NativeTableCellModel::sourceText),
        )
        assertEquals(
            listOf("plain", "emphasis", "strong", "link", "code"),
            body.cells.map(NativeTableCellModel::displayText),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.EMPHASIS),
            body.cells[1].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.STRONG),
            body.cells[2].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.LINK),
            body.cells[3].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.INLINE_CODE),
            body.cells[4].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(source, plan.identity.source)
    }

    fun testReleaseFixtureSimpleTableLinkUsesVisibleParserLabelAndKeepsExactSource() {
        val source = """| left | center | right |
| --- | --- | --- |
| [link](https://example.com/table) | value | final |
"""
        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L))
        )
        val model = NativeTableProjectionPlanner.plan(plan).single()
        val cell = model.rows[1].cells[0]

        assertEquals("[link](https://example.com/table)", cell.sourceText)
        assertEquals("link", cell.displayText)
        assertEquals(
            listOf(NativeTableInlineStyle.LINK),
            cell.displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(source, plan.identity.source)
    }

    fun testCompositeLinkLabelFailsClosedToExactCellSource() {
        val source = """| kind | value |
| --- | --- |
| link | [**strong label**](https://example.com/table) |
"""
        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L))
        )
        val model = NativeTableProjectionPlanner.plan(plan).single()
        val cell = model.rows[1].cells[1]

        assertEquals("[**strong label**](https://example.com/table)", cell.sourceText)
        assertEquals(cell.sourceText, cell.displayText)
        assertEquals(
            listOf(NativeTableInlineStyle.PLAIN),
            cell.displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(source, plan.identity.source)
    }

    fun testEscapedPipeIsDisplayNormalizedWithoutChangingExactCellSourceOrInlineStyle() {
        val source = """| plain | emphasis | link | code |
| --- | --- | --- | --- |
| escaped \| pipe | *em \| phasis* | [left\|right](https://example.com/table) | `code \| literal` |
"""
        val plan = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L))
        )
        val model = NativeTableProjectionPlanner.plan(plan).single()
        val cells = model.rows[1].cells

        assertEquals(
            listOf(
                "escaped \\| pipe",
                "*em \\| phasis*",
                "[left\\|right](https://example.com/table)",
                "`code \\| literal`",
            ),
            cells.map(NativeTableCellModel::sourceText),
        )
        assertEquals(
            listOf("escaped | pipe", "em | phasis", "left|right", "code | literal"),
            cells.map(NativeTableCellModel::displayText),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.PLAIN),
            cells[0].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.EMPHASIS),
            cells[1].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.LINK),
            cells[2].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(
            listOf(NativeTableInlineStyle.INLINE_CODE),
            cells[3].displayRuns.map(NativeTableTextRun::style).distinct(),
        )
        assertEquals(source, plan.identity.source)
    }

    fun testInactiveTableUsesNativeFoldsAndInlayAndCaretRevealsExactSource() {
        val source = """Before

| Name | Value |
| --- | ---: |
| alpha | 1 |
| beta | 2 |

After
"""
        myFixture.configureByText("table.md", source)
        val editor = myFixture.editor
        val document = editor.document
        val sourceBefore = document.text
        val stampBefore = document.modificationStamp
        val bodyOffset = source.indexOf("After")
        val firstCellOffset = source.indexOf("Name")
        editor.caretModel.moveToOffset(bodyOffset)

        val controller = NativePresentationController(editor)
        try {
            val inactive = controller.tableEvidenceSnapshot()
            assertEquals(1, inactive.tableModels)
            assertEquals(1, inactive.ownedInlays)
            assertEquals(2, inactive.ownedFolds)
            assertEquals(sourceBefore, document.text)
            assertEquals(stampBefore, document.modificationStamp)

            editor.caretModel.moveToOffset(firstCellOffset)
            val active = controller.tableEvidenceSnapshot()
            assertEquals(1, active.tableModels)
            assertEquals(0, active.ownedInlays)
            assertEquals(0, active.ownedFolds)
            assertEquals(sourceBefore, document.text)
            assertEquals(stampBefore, document.modificationStamp)

            editor.caretModel.moveToOffset(bodyOffset)
            val restored = controller.tableEvidenceSnapshot()
            assertEquals(1, restored.ownedInlays)
            assertEquals(2, restored.ownedFolds)
            assertEquals(sourceBefore, document.text)
            assertEquals(stampBefore, document.modificationStamp)
        } finally {
            controller.dispose()
        }
    }

    fun testTablePresentationCoexistsWithForeignWholeTableFoldWithoutChangingItsOwnership() {
        val tableSource = """| Name | Value |
| --- | --- |
| alpha | 😀"""
        val source = """Before

$tableSource

After
"""
        myFixture.configureByText("platform-fold-table.md", source)
        val editor = myFixture.editor
        val document = editor.document
        val sourceBefore = document.text
        val stampBefore = document.modificationStamp
        val tableStart = source.indexOf(tableSource)
        val tableEnd = tableStart + tableSource.length
        val firstCellOffset = source.indexOf("Name", tableStart)
        val bodyOffset = source.indexOf("After")
        editor.caretModel.moveToOffset(bodyOffset)

        lateinit var foreignFold: FoldRegion
        editor.foldingModel.runBatchFoldingOperation {
            foreignFold = checkNotNull(
                editor.foldingModel.addFoldRegion(tableStart, tableEnd, "platform table")
            )
            foreignFold.isExpanded = true
        }
        assertTrue(foreignFold.isValid)
        assertTrue(foreignFold.isExpanded)

        val controller = NativePresentationController(editor)
        try {
            val inactive = controller.tableEvidenceSnapshot()
            assertEquals(1, inactive.tableModels)
            assertEquals(1, inactive.ownedInlays)
            assertEquals(2, inactive.ownedFolds)
            assertTrue(foreignFold.isValid)
            assertTrue(foreignFold.isExpanded)
            assertEquals(sourceBefore, document.text)
            assertEquals(stampBefore, document.modificationStamp)

            editor.caretModel.moveToOffset(firstCellOffset)
            val revealed = controller.tableEvidenceSnapshot()
            assertEquals(0, revealed.ownedInlays)
            assertEquals(0, revealed.ownedFolds)
            assertTrue(foreignFold.isValid)
            assertTrue(foreignFold.isExpanded)
            assertEquals(sourceBefore, document.text)
            assertEquals(stampBefore, document.modificationStamp)

            editor.caretModel.moveToOffset(bodyOffset)
            val restored = controller.tableEvidenceSnapshot()
            assertEquals(1, restored.ownedInlays)
            assertEquals(2, restored.ownedFolds)
            assertTrue(foreignFold.isValid)
            assertTrue(foreignFold.isExpanded)
            assertEquals(sourceBefore, document.text)
            assertEquals(stampBefore, document.modificationStamp)
        } finally {
            controller.dispose()
        }

        assertTrue(foreignFold.isValid)
        assertTrue(foreignFold.isExpanded)
        editor.foldingModel.runBatchFoldingOperation {
            if (foreignFold.isValid) editor.foldingModel.removeFoldRegion(foreignFold)
        }
    }

    fun testScreenReaderDispositionKeepsAuthoritativeTableSourceVisible() {
        val source = """| A | B |
| --- | --- |
| 1 | 2 |

After
"""
        myFixture.configureByText("accessible-table.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf("After"))
        val table = NativeTablePresentationController(editor, richPresentationEnabled = { false })
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 0L))
            table.applyPlan(plan)
            val evidence = table.evidenceSnapshot()
            assertEquals(1, evidence.tableModels)
            assertEquals(0, evidence.ownedInlays)
            assertEquals(0, evidence.ownedFolds)
            assertEquals(1L, evidence.accessibilityFallbacks)
            assertEquals(source, editor.document.text)
        } finally {
            table.dispose()
        }
    }

    fun testTableInlayRowVerticalBoundsAccountsForBottomBorderAndFailsClosed() {
        val source = """| Column A | Column B | Column C |
|----------|----------|----------|
| A1       | B1       | C1       |
| A2       | B2       | C2       |
| A3       | B3       | C3       |

After
"""
        myFixture.configureByText("table-row-bounds.md", source)
        val editor = myFixture.editor
        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 0L))
        val model = NativeTableProjectionPlanner.plan(plan).single()
        assertEquals(4, model.rows.size)

        val renderer = NativeTableInlayRenderer(editor, model)
        val chrome = NativePresentationLayoutPolicy(editor).tableChrome()
        val height = chrome.gridHeight(4)
        val bounds = Rectangle(0, 100, 300, height)

        assertEquals(100 until (100 + chrome.rowHeight), renderer.rowVerticalBounds(0, bounds))
        assertEquals(
            (100 + 2 * chrome.rowHeight) until (100 + 3 * chrome.rowHeight),
            renderer.rowVerticalBounds(2, bounds),
        )
        assertEquals(
            (100 + 3 * chrome.rowHeight) until (100 + height),
            renderer.rowVerticalBounds(3, bounds),
        )
        assertNull(renderer.rowVerticalBounds(0, Rectangle(0, 100, 300, height - 1)))
        assertNull(renderer.rowVerticalBounds(0, Rectangle(0, 100, 300, height + 1)))
        assertNull(renderer.rowVerticalBounds(0, Rectangle(0, 100, 0, height)))
        assertNull(renderer.rowVerticalBounds(-1, bounds))
        assertNull(renderer.rowVerticalBounds(4, bounds))

        val singleRowModel = model.copy(rows = model.rows.take(1))
        val singleRowRenderer = NativeTableInlayRenderer(editor, singleRowModel)
        val singleRowHeight = chrome.gridHeight(1)
        assertEquals(
            100 until (100 + singleRowHeight),
            singleRowRenderer.rowVerticalBounds(0, Rectangle(0, 100, 300, singleRowHeight)),
        )
        assertNull(
            singleRowRenderer.rowVerticalBounds(0, Rectangle(0, 100, 300, singleRowHeight - 1)),
        )
    }

    fun testDifferentialBridgeResolvesTableAnchorRowOnExamplesEg2() {
        val source = Files.readString(Path.of("examples", "eg2.md").toAbsolutePath().normalize())
        myFixture.configureByText("eg2.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(0)
        assertTrue(NativeMarkFlowProductionLifecycle.attachOwned(editor))
        try {
            val report = NativeDifferentialPreviewE2EBridge.nativeSourceAnchorViewport(editor, 63)
            assertTrue("expected collapsed line start:\n$report", report.contains("line_start_collapsed=true"))
            assertTrue("expected table_inlay_row:\n$report", report.contains("anchor_kind=table_inlay_row"))
            assertTrue("expected row 0:\n$report", report.contains("anchor_row_index=0"))
            assertTrue("expected 4 rows:\n$report", report.contains("anchor_row_count=4"))
            assertFalse("expected non-empty source range:\n$report", report.contains("anchor_source_range=none"))
        } finally {
            assertTrue(NativeMarkFlowProductionLifecycle.releaseOwned(editor))
        }
    }
}
