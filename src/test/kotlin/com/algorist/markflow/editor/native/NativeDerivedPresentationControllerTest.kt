package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Color
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO

class NativeDerivedPresentationControllerTest : BasePlatformTestCase() {
    fun testScreenReaderFallbackKeepsExactSourceAndSkipsRenderer() {
        myFixture.configureByText("accessibility.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val sourceBefore = myFixture.editor.document.text
        val runtime = DeferredRuntime()
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { false },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val evidence = controller.evidenceSnapshot()

        assertEquals(3, evidence.derivedFragments)
        assertEquals(0, evidence.pendingRequests)
        assertEquals(3L, evidence.accessibilityFallbacks)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(0, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        assertEquals(0, runtime.rendered.size)
        assertEquals(sourceBefore, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testPendingRendererReservesExpandedSourceFoldsBeforeForeignMarkdownFoldingCanClaimExactRanges() {
        myFixture.configureByText("reserved.md", representativeSource())
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        val sourceBefore = editor.document.text
        val stampBefore = editor.document.modificationStamp
        val runtime = DeferredRuntime()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
        )
        val currentPlan = plan(configGeneration = 1L)
        val projections = NativeDerivedProjectionPlanner.plan(currentPlan)

        controller.applyPlan(currentPlan)
        val evidence = controller.evidenceSnapshot()

        assertEquals(3, projections.size)
        assertEquals(3, evidence.pendingRequests)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(3, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        projections.forEach { projection ->
            val range = projection.sourceRange
            val reserved = editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset)
            assertNotNull("derived source range was not reserved: $projection", reserved)
            assertTrue("pending renderer reservation must keep exact source expanded", reserved!!.isExpanded)

            var competing: com.intellij.openapi.editor.FoldRegion? = null
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                competing = editor.foldingModel.addFoldRegion(
                    range.startOffset,
                    range.endOffset,
                    "foreign markdown fold",
                )
            }
            assertNull("foreign exact-range fold unexpectedly displaced MarkFlow reservation", competing)
        }
        assertEquals(sourceBefore, editor.document.text)
        assertEquals(stampBefore, editor.document.modificationStamp)

        Disposer.dispose(controller)
        projections.forEach { projection ->
            val range = projection.sourceRange
            assertNull(editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset))
        }
        assertEquals(sourceBefore, editor.document.text)
        assertEquals(stampBefore, editor.document.modificationStamp)
    }

    fun testRapidDocumentEditCancelsPendingGenerationAndLateSuccessCannotOverwrite() {
        myFixture.configureByText("pending.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val runtime = DeferredRuntime()
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val oldRequests = runtime.rendered.toList()
        assertEquals(3, oldRequests.size)
        assertEquals(3, controller.evidenceSnapshot().pendingRequests)

        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(myFixture.editor.document.textLength, "\nrapid edit\n")
        }
        val editedSource = myFixture.editor.document.text
        controller.applyPlan(plan(configGeneration = 1L))

        assertEquals(oldRequests.map { it.request.requestId }.toSet(), runtime.cancelled.toSet())
        assertEquals(3, controller.evidenceSnapshot().pendingRequests)
        oldRequests.forEach { rendered -> rendered.callback(successWithPng(rendered.request)) }

        val evidence = controller.evidenceSnapshot()
        assertEquals(0, evidence.decodedArtifacts)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(3, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        assertEquals(editedSource, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testConfigGenerationChangeCancelsPendingGenerationAndLateSuccessCannotOverwrite() {
        myFixture.configureByText("config-stale.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val sourceBefore = myFixture.editor.document.text
        val runtime = DeferredRuntime()
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val oldRequests = runtime.rendered.toList()
        controller.applyPlan(plan(configGeneration = 2L))

        assertEquals(oldRequests.map { it.request.requestId }.toSet(), runtime.cancelled.toSet())
        assertEquals(3, controller.evidenceSnapshot().pendingRequests)
        oldRequests.forEach { rendered -> rendered.callback(successWithPng(rendered.request)) }

        val evidence = controller.evidenceSnapshot()
        assertEquals(0, evidence.decodedArtifacts)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(3, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        assertEquals(sourceBefore, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testRepositoryMermaidFailureExampleKeepsSiblingRequestsAliveAndFailedSourceVisible() {
        val source = Files.readString(
            Path.of("examples", "derived-mermaid-failure-isolation.md").toAbsolutePath().normalize()
        )
        myFixture.configureByText("mermaid-error-example.md", source)
        myFixture.editor.caretModel.moveToOffset(0)
        val stampBefore = myFixture.editor.document.modificationStamp
        val runtime = MermaidFailureIsolationRuntime()
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings(mermaidErrorDisplay = "INLINE_ERROR_BOX") },
            richPresentationEnabled = { true },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val evidence = controller.evidenceSnapshot()

        assertEquals(3, evidence.derivedFragments)
        assertEquals(1L, evidence.rendererFailures)
        assertEquals(2, evidence.pendingRequests)
        assertEquals(2, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        assertEquals(1, evidence.ownedErrorInlays)
        assertEquals(2, runtime.successes.size)
        assertEquals(1, runtime.failures)
        assertEquals(source, myFixture.editor.document.text)
        assertEquals(stampBefore, myFixture.editor.document.modificationStamp)
        Disposer.dispose(controller)
    }

    fun testMermaidInlineErrorBoxKeepsSourceVisibleAndUsesNativeErrorInlay() {
        myFixture.configureByText("mermaid-error.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val sourceBefore = myFixture.editor.document.text
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = FailingRuntime(),
            settingsProvider = { runtimeSettings(mermaidErrorDisplay = "INLINE_ERROR_BOX") },
            richPresentationEnabled = { true },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val evidence = controller.evidenceSnapshot()

        assertEquals(3L, evidence.rendererFailures)
        assertEquals(1, evidence.ownedErrorInlays)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(0, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        assertEquals(sourceBefore, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testMermaidSilentErrorModeKeepsOnlyExactSource() {
        myFixture.configureByText("mermaid-silent.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val sourceBefore = myFixture.editor.document.text
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = FailingRuntime(),
            settingsProvider = { runtimeSettings(mermaidErrorDisplay = "SILENT_LOG_ONLY") },
            richPresentationEnabled = { true },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val evidence = controller.evidenceSnapshot()

        assertEquals(3L, evidence.rendererFailures)
        assertEquals(0, evidence.ownedErrorInlays)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(0, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        assertEquals(sourceBefore, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testDerivedRuntimeIsLazyReusedAndDisposedOnce() {
        myFixture.configureByText("lazy-runtime.md", "Plain body line.\n")
        val editor = myFixture.editor
        val runtime = DeferredRuntime()
        var creates = 0
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = null,
            runtimeProvider = {
                creates += 1
                runtime
            },
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        assertEquals("plain Markdown must not create a JCEF derived runtime", 0, creates)
        assertEquals(0, runtime.rendered.size)

        WriteCommandAction.runWriteCommandAction(project) {
            editor.document.setText(representativeSource())
        }
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        controller.applyPlan(plan(configGeneration = 1L))
        assertEquals("first derived plan must create exactly one runtime", 1, creates)
        assertEquals(3, runtime.rendered.size)

        controller.applyPlan(plan(configGeneration = 1L))
        assertEquals("subsequent derived plans must reuse the owned runtime", 1, creates)

        Disposer.dispose(controller)
        assertEquals("controller must dispose its lazily created runtime exactly once", 1, runtime.disposeCalls)
    }

    fun testMermaidRenderWidthComesFromEditorPresentationWidthAndRerendersOnlyMermaidOnChange() {
        myFixture.configureByText("gantt-width.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val sourceBefore = myFixture.editor.document.text
        val runtime = DeferredRuntime(callbackOnCancel = true)
        var presentationWidth = 731
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
            presentationWidthProvider = { presentationWidth },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val firstMermaid = runtime.rendered.single { it.request.kind.wireName == "mermaid" }
        assertTrue(firstMermaid.request.configJson.contains("\"presentationWidthPx\":731"))
        assertEquals(3, runtime.rendered.size)

        presentationWidth = 1043
        controller.refreshMermaidPresentationWidth(presentationWidth)

        assertTrue(runtime.cancelled.contains(firstMermaid.request.requestId))
        assertEquals("cancel callback must not become a renderer failure",
            0L, controller.evidenceSnapshot().rendererFailures)
        assertEquals(3, controller.evidenceSnapshot().pendingRequests)
        assertEquals(4, runtime.rendered.size)
        val secondMermaid = runtime.rendered.last()
        assertEquals("mermaid", secondMermaid.request.kind.wireName)
        assertTrue(secondMermaid.request.configJson.contains("\"presentationWidthPx\":1043"))
        assertEquals(sourceBefore, myFixture.editor.document.text)

        controller.refreshMermaidPresentationWidth(presentationWidth)
        assertEquals("unchanged viewport width must not rerender", 4, runtime.rendered.size)
        Disposer.dispose(controller)
    }

    fun testMermaidPresentationWidthUsesNativeArtifactSafetyBound() {
        assertNull(normalizeMermaidPresentationWidth(0))
        assertEquals(1, normalizeMermaidPresentationWidth(1))
        assertEquals(4096, normalizeMermaidPresentationWidth(Int.MAX_VALUE))
    }

    fun testMermaidPlanReplacementDoesNotReuseStalePresentationWidth() {
        myFixture.configureByText("gantt-width-plan-replacement.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val runtime = DeferredRuntime()
        var presentationWidth = 731
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
            presentationWidthProvider = { presentationWidth },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        assertEquals(3, runtime.rendered.size)
        assertTrue(runtime.rendered.single { it.request.kind.wireName == "mermaid" }
            .request.configJson.contains("\"presentationWidthPx\":731"))

        presentationWidth = 0
        controller.applyPlan(plan(configGeneration = 2L))
        assertEquals(6, runtime.rendered.size)
        assertFalse(runtime.rendered.last { it.request.kind.wireName == "mermaid" }
            .request.configJson.contains("presentationWidthPx"))

        controller.refreshMermaidPresentationWidth(731)
        assertEquals("new plan must not inherit the prior plan's width suppression state", 7, runtime.rendered.size)
        assertTrue(runtime.rendered.last().request.configJson.contains("\"presentationWidthPx\":731"))
        Disposer.dispose(controller)
    }

    fun testNativeRasterSizingRetainsMermaidModesZoomAndKatexInlineDisplayBounds() {
        assertEquals(
            400 to 200,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 200,
                imageHeight = 100,
                viewportWidth = 400,
                lineHeight = 20,
                mermaidSizeMode = "FIT_TO_VIEWPORT",
                mermaidZoomPercent = 100,
            )
        )
        assertEquals(
            100 to 50,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 200,
                imageHeight = 100,
                viewportWidth = 400,
                lineHeight = 20,
                mermaidSizeMode = "ACTUAL_SIZE_SCROLL",
                mermaidZoomPercent = 50,
            )
        )
        assertEquals(
            200 to 100,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 800,
                imageHeight = 400,
                viewportWidth = 400,
                lineHeight = 20,
                mermaidSizeMode = "SHRINK_TO_FIT",
                mermaidZoomPercent = 50,
            )
        )
        // #352 real large-flowchart block-02 intrinsic raster. ACTUAL_SIZE_SCROLL
        // must remain actual instead of being reduced by the generic 1024px block cap.
        assertEquals(
            1523 to 2390,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 1523,
                imageHeight = 2390,
                viewportWidth = 1176,
                lineHeight = 22,
                mermaidSizeMode = "ACTUAL_SIZE_SCROLL",
                mermaidZoomPercent = 100,
            )
        )
        assertEquals(
            40 to 20,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.KATEX_INLINE,
                imageWidth = 80,
                imageHeight = 40,
                viewportWidth = 400,
                lineHeight = 20,
            )
        )
        assertEquals(
            400 to 200,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.KATEX_DISPLAY,
                imageWidth = 800,
                imageHeight = 400,
                viewportWidth = 400,
                lineHeight = 20,
            )
        )
    }

    fun testDefaultMermaidFitDoesNotMagnifySmallRasterBeyondTwoTimes() {
        // Real #353 Gantt artifact: 284x196 intrinsic, 1176px available width.
        // Earlier FIT_TO_VIEWPORT showed a jagged 1176x812 raster (~4.14x).
        assertEquals(
            568 to 392,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 284, imageHeight = 196,
                viewportWidth = 1176, lineHeight = 22,
            )
        )
        // An explicit large zoom must not bypass the PNG density guard.
        assertEquals(
            568 to 392,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 284, imageHeight = 196,
                viewportWidth = 1176, lineHeight = 22,
                mermaidSizeMode = "FIT_TO_VIEWPORT", mermaidZoomPercent = 200,
            )
        )
        // The other modes retain their established semantics.
        assertEquals(
            284 to 196,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 284, imageHeight = 196,
                viewportWidth = 1176, lineHeight = 22,
                mermaidSizeMode = "ACTUAL_SIZE_SCROLL",
            )
        )
        assertEquals(
            284 to 196,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 284, imageHeight = 196,
                viewportWidth = 1176, lineHeight = 22,
                mermaidSizeMode = "SHRINK_TO_FIT",
            )
        )
        // Wide diagrams still fit the viewport rather than being cropped.
        assertEquals(
            900 to 90,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 2000, imageHeight = 200,
                viewportWidth = 900, lineHeight = 22,
                mermaidSizeMode = "FIT_TO_VIEWPORT",
            )
        )
        // A bounded upscale below 2x remains available when zoomed out.
        assertEquals(
            300 to 207,
            calculateNativeRasterDimensions(
                kind = NativeDerivedProjectionKind.MERMAID,
                imageWidth = 284, imageHeight = 196,
                viewportWidth = 600, lineHeight = 22,
                mermaidSizeMode = "FIT_TO_VIEWPORT", mermaidZoomPercent = 50,
            )
        )
    }

    fun testKatexDisplayLayoutCentersWithinAvailableWidthAndControlsVerticalRhythm() {
        val comfortable = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.KATEX_DISPLAY,
            imageWidth = 180,
            imageHeight = 48,
            availableWidth = 800,
            lineHeight = 22,
            compactInset = 5,
            katexDisplayDensity = "COMFORTABLE",
        )
        assertEquals(800, comfortable.inlayWidth)
        assertEquals(53, comfortable.inlayHeight)
        assertEquals(310, comfortable.drawXOffset)
        assertEquals(5, comfortable.drawYOffset)
        assertEquals(180, comfortable.drawWidth)
        assertEquals(48, comfortable.drawHeight)

        val compact = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.KATEX_DISPLAY,
            imageWidth = 180,
            imageHeight = 48,
            availableWidth = 800,
            lineHeight = 22,
            compactInset = 5,
            katexDisplayDensity = "COMPACT",
        )
        assertEquals(800, compact.inlayWidth)
        assertEquals(48, compact.inlayHeight)
        assertEquals(310, compact.drawXOffset)
        assertEquals(0, compact.drawYOffset)
        assertTrue(compact.inlayHeight < comfortable.inlayHeight)

        // Wide display math clamps to available width without negative offsets.
        val wide = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.KATEX_DISPLAY,
            imageWidth = 1000,
            imageHeight = 100,
            availableWidth = 500,
            lineHeight = 22,
            compactInset = 5,
            katexDisplayDensity = "COMFORTABLE",
        )
        assertEquals(500, wide.inlayWidth)
        assertEquals(500, wide.drawWidth)
        assertEquals(50, wide.drawHeight)
        assertEquals(55, wide.inlayHeight)
        assertEquals(0, wide.drawXOffset)
        assertEquals(5, wide.drawYOffset)

        // Inline KaTeX and Mermaid keep their tight raster boxes untouched.
        val inline = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.KATEX_INLINE,
            imageWidth = 80,
            imageHeight = 40,
            availableWidth = 800,
            lineHeight = 20,
            compactInset = 5,
        )
        assertEquals(40, inline.inlayWidth)
        assertEquals(20, inline.inlayHeight)
        assertEquals(0, inline.drawXOffset)
        assertEquals(0, inline.drawYOffset)

        val mermaid = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.MERMAID,
            imageWidth = 284,
            imageHeight = 196,
            availableWidth = 800,
            lineHeight = 22,
            compactInset = 5,
        )
        assertEquals(568, mermaid.inlayWidth)
        assertEquals(392, mermaid.inlayHeight)
        assertEquals(0, mermaid.drawXOffset)
        assertEquals(0, mermaid.drawYOffset)

        // Zero or negative compactInset clamps topPadding to 0 without negative dimensions.
        val zeroInset = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.KATEX_DISPLAY,
            imageWidth = 180,
            imageHeight = 48,
            availableWidth = 800,
            lineHeight = 22,
            compactInset = 0,
            katexDisplayDensity = "COMFORTABLE",
        )
        assertEquals(800, zeroInset.inlayWidth)
        assertEquals(48, zeroInset.inlayHeight)
        assertEquals(310, zeroInset.drawXOffset)
        assertEquals(0, zeroInset.drawYOffset)

        val negativeInset = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.KATEX_DISPLAY,
            imageWidth = 180,
            imageHeight = 48,
            availableWidth = 800,
            lineHeight = 22,
            compactInset = -4,
            katexDisplayDensity = "COMFORTABLE",
        )
        assertEquals(48, negativeInset.inlayHeight)
        assertEquals(0, negativeInset.drawYOffset)
    }

    fun testKatexDisplayRendererPaintsAtLayoutOffsetRecordsBoundsAndRestoresInterpolationHint() {
        myFixture.configureByText("katex-paint.md", "${'$'}${'$'}\\frac{1}{2}${'$'}${'$'}\n\nTail.\n")
        val editor = myFixture.editor
        editor.contentComponent.setSize(800, 300)
        val projection = NativeDerivedProjectionPlanner.plan(plan(configGeneration = 1L))
            .single { it.kind == NativeDerivedProjectionKind.KATEX_DISPLAY }
        val formulaImage = BufferedImage(120, 40, BufferedImage.TYPE_INT_ARGB).apply {
            val g = createGraphics()
            try {
                g.color = Color(0x22, 0x44, 0x88, 0xFF)
                g.fillRect(0, 0, width, height)
            } finally {
                g.dispose()
            }
        }
        val renderer = NativeRasterInlayRenderer(
            editor = editor,
            projection = projection,
            image = formulaImage,
            settingsProvider = { runtimeSettings() },
        )
        assertNull(renderer.lastPaintedRasterBounds())

        val inlay = editor.inlayModel.addBlockElement(
            projection.sourceRange.startOffset,
            false,
            true,
            0,
            renderer,
        )
        assertNotNull(inlay)
        try {
            val slotWidth = renderer.calcWidthInPixels(inlay!!)
            val slotHeight = renderer.calcHeightInPixels(inlay)
            assertTrue("Expected full-width display slot wider than formula: $slotWidth", slotWidth > formulaImage.width)
            val targetRegion = Rectangle(12, 8, slotWidth, slotHeight)
            val canvas = BufferedImage(slotWidth + 40, slotHeight + 24, BufferedImage.TYPE_INT_ARGB)
            val graphics = canvas.createGraphics()
            try {
                graphics.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR,
                )
                renderer.paint(inlay, graphics as Graphics, targetRegion, TextAttributes())
                assertEquals(
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR,
                    graphics.getRenderingHint(RenderingHints.KEY_INTERPOLATION),
                )
            } finally {
                graphics.dispose()
            }

            val painted = renderer.lastPaintedRasterBounds()
            assertNotNull(painted)
            assertEquals(renderer.rasterDrawBounds(targetRegion), painted)
            assertTrue("Expected centered x > targetRegion.x: painted=$painted target=$targetRegion", painted!!.x > targetRegion.x)
            assertEquals(formulaImage.width, painted.width)
            assertEquals(formulaImage.height, painted.height)

            // Verify pixels were actually drawn inside the centered rectangle and not at targetRegion.x.
            assertEquals(0, (canvas.getRGB(targetRegion.x + 2, painted.y + 4) ushr 24) and 0xFF)
            assertEquals(0xFF, (canvas.getRGB(painted.x + 4, painted.y + 4) ushr 24) and 0xFF)
            assertEquals(0xFF, (canvas.getRGB(painted.x + painted.width - 4, painted.y + painted.height - 4) ushr 24) and 0xFF)
            assertEquals(0, (canvas.getRGB(painted.x + painted.width + 4, painted.y + 4) ushr 24) and 0xFF)
        } finally {
            inlay?.dispose()
        }
    }

    private fun plan(configGeneration: Long): NativeProjectionPlan =
        NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot.capture(myFixture.editor.document, configGeneration)
        ).also { assertEquals(ProjectionPlanStatus.READY, it.status) }

    private fun representativeSource(): String = buildString {
        append("```mermaid\n")
        append("graph TD\n  A --> B\n")
        append("```\n\n")
        append("Inline ${'$'}a^2 + b^2 = c^2${'$'}.\n\n")
        append("${'$'}${'$'}\\frac{1}{2}${'$'}${'$'}\n\n")
        append("Plain body line.\n")
    }

    private fun runtimeSettings(
        mermaidErrorDisplay: String = "INLINE_ERROR_BOX",
    ) = MarkFlowRuntimeSettings(
        mermaidSizeMode = "FIT_TO_VIEWPORT",
        mermaidZoomPercent = 100,
        themeSource = "LIGHT",
        mermaidErrorDisplay = mermaidErrorDisplay,
        katexDisplayDensity = "COMFORTABLE",
        mermaidSyntaxErrorMessage = "Diagram syntax error",
        fontFamily = "",
        baseFontSizePx = 16,
        ideColorScheme = mapOf("foreground" to "#112233"),
        ideFontFamily = "JetBrains Mono",
        ideDark = false,
        settingsRevision = 1,
    )

    private fun successWithPng(request: DerivedRendererRuntimeRequest) = DerivedRendererRuntimeResult(
        requestId = request.requestId,
        status = "success",
        kind = request.kind.wireName,
        identity = request.identity,
        mediaType = if (request.kind.wireName == "mermaid") "image/svg+xml" else "text/html",
        content = "synthetic",
        presentationArtifact = onePixelPng(),
    )

    private fun onePixelPng(): DerivedRendererPresentationArtifact {
        val output = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "png", output)
        return DerivedRendererPresentationArtifact(
            mediaType = "image/png",
            contentBase64 = Base64.getEncoder().encodeToString(output.toByteArray()),
            width = 1,
            height = 1,
        )
    }

    private data class Rendered(
        val request: DerivedRendererRuntimeRequest,
        val callback: (DerivedRendererRuntimeResult) -> Unit,
    )

    private class DeferredRuntime(
        private val callbackOnCancel: Boolean = false,
    ) : DerivedRendererRuntime {
        val rendered = mutableListOf<Rendered>()
        val cancelled = mutableListOf<String>()
        var disposeCalls = 0

        override fun render(request: DerivedRendererRuntimeRequest, callback: (DerivedRendererRuntimeResult) -> Unit) {
            rendered += Rendered(request, callback)
        }

        override fun cancel(requestId: String) {
            cancelled += requestId
            if (!callbackOnCancel) return
            val renderedRequest = rendered.lastOrNull { it.request.requestId == requestId } ?: return
            renderedRequest.callback(
                DerivedRendererRuntimeResult(
                    requestId = requestId,
                    status = "failure",
                    kind = renderedRequest.request.kind.wireName,
                    identity = renderedRequest.request.identity,
                    code = "CANCELLED",
                    retryable = false,
                    message = "synthetic synchronous cancellation",
                )
            )
        }

        override fun dispose() {
            disposeCalls += 1
        }
    }

    private class MermaidFailureIsolationRuntime : DerivedRendererRuntime {
        val successes = mutableListOf<Rendered>()
        var failures = 0

        override fun render(request: DerivedRendererRuntimeRequest, callback: (DerivedRendererRuntimeResult) -> Unit) {
            if (request.source.contains("this is not a valid Mermaid diagram")) {
                failures += 1
                callback(
                    DerivedRendererRuntimeResult(
                        requestId = request.requestId,
                        status = "failure",
                        kind = request.kind.wireName,
                        identity = request.identity,
                        code = "RENDER_FAILED",
                        retryable = false,
                        message = "synthetic failure for repository invalid Mermaid block",
                    )
                )
            } else {
                successes += Rendered(request, callback)
            }
        }

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }

    private class FailingRuntime : DerivedRendererRuntime {
        override fun render(request: DerivedRendererRuntimeRequest, callback: (DerivedRendererRuntimeResult) -> Unit) {
            callback(
                DerivedRendererRuntimeResult(
                    requestId = request.requestId,
                    status = "failure",
                    kind = request.kind.wireName,
                    identity = request.identity,
                    code = "RENDER_FAILED",
                    retryable = false,
                    message = "synthetic failure",
                )
            )
        }

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }
}
