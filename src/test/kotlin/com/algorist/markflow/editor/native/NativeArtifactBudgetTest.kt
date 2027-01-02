package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.algorist.markflow.trust.NativeLocalImageArtifact
import com.algorist.markflow.trust.NativeLocalImageResult
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Transparency
import java.awt.color.ColorSpace
import java.awt.image.BufferedImage
import java.awt.image.ComponentColorModel
import java.awt.image.DataBuffer
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.math.max

private const val TAIL_ANCHOR = "Tail anchor"
private const val TOP_FORMULA = "$$\ntop + 1\n$$"
private const val BOTTOM_FORMULA = "$$\nbottom + 2\n$$"
private const val PNG_MEDIA_TYPE = "image/png"
private const val SUCCESS_STATUS = "success"
private const val DOC_PATH = "/tmp/budget-test/doc.md"

class NativeArtifactBudgetTest : BasePlatformTestCase() {

    fun testDerivedInFlightQueueCapsConcurrencyBelowJcefLimitAndDrainsAll() {
        val blocks = (0 until 80).joinToString("\n\n") { "$$\nx_$it\n$$" }
        val source = "$blocks\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-derived-queue.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val runtime = QueuedDerivedRuntime(width = 4, height = 4)
        val budget = NativePresentationArtifactBudget()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)

            assertEquals(
                "initial dispatch must cap in-flight derived requests strictly below JCEF limit",
                NativePresentationArtifactBudget.DEFAULT_MAX_IN_FLIGHT_DERIVED,
                runtime.inFlight.size,
            )
            assertTrue(runtime.maxObservedInFlight < 64)

            while (runtime.inFlight.isNotEmpty()) {
                runtime.drainAll()
                UIUtil.dispatchAllInvocationEvents()
            }

            val evidence = controller.evidenceSnapshot()
            assertEquals(0, evidence.pendingRequests)
            assertEquals(80, runtime.totalRequests)
            assertEquals(80, evidence.decodedArtifacts)
            assertEquals(80, budget.snapshot().liveArtifacts)
        } finally {
            Disposer.dispose(controller)
        }
        assertEquals(0, budget.snapshot().liveArtifacts)
        assertEquals(0L, budget.snapshot().liveBytes)
    }

    fun testUnifiedAggregateBudgetEnforcesCrossControllerByteAndCountCapsWithCleanEviction() {
        val source = buildString {
            append("$$\na + b\n$$\n\n")
            append("$$\nc + d\n$$\n\n")
            append("![one](one.png)\n\n")
            append("![two](two.png)\n\n")
            append("<div>html-one</div>\n\n")
            append("<div>html-two</div>\n\n")
            append("$TAIL_ANCHOR.\n")
        }
        myFixture.configureByText("budget-cross-controller.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        // Each 10x10 RGBA artifact is 100 px / 400 bytes. Cap allows at most 3 artifacts / 1200 bytes.
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 3,
            maxTotalPixels = 300L,
            maxTotalBytes = 1200L,
        )
        val derived = NativeDerivedPresentationController(
            editor = editor,
            runtime = ImmediatePngRuntime(width = 10, height = 10),
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        val host = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { Path.of(DOC_PATH) },
            imageResolver = { _, _ ->
                NativeLocalImageResult.Success(
                    NativeLocalImageArtifact(
                        image = BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB),
                        mediaType = PNG_MEDIA_TYPE,
                    )
                )
            },
            richPresentationEnabled = { true },
            artifactBudget = budget,
        )
        val rawHtml = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = ImmediateRawHtmlRenderer(width = 10, height = 10),
            richPresentationEnabled = { true },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            derived.applyPlan(plan)
            host.applyPlan(plan)
            rawHtml.applyPlan(plan)
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                UIUtil.dispatchAllInvocationEvents()
                if (derived.evidenceSnapshot().pendingRequests == 0 &&
                    host.evidenceSnapshot().pendingImageLoads == 0 &&
                    rawHtml.evidenceSnapshot().pendingRequests == 0
                ) {
                    break
                }
                Thread.sleep(10L)
            }
            drainAllEvents(iterations = 3)
            assertEquals(0, host.evidenceSnapshot().pendingImageLoads)

            val snap = budget.snapshot()
            assertTrue("liveArtifacts=${snap.liveArtifacts} must not exceed 3", snap.liveArtifacts <= 3)
            assertTrue("livePixels=${snap.livePixels} must not exceed 300", snap.livePixels <= 300L)
            assertTrue("liveBytes=${snap.liveBytes} must not exceed 1200", snap.liveBytes <= 1200L)
            assertTrue("expected cross-controller evictions", snap.totalEvictions >= 3L)

            val derivedEv = derived.evidenceSnapshot()
            val hostEv = host.evidenceSnapshot()
            val rawEv = rawHtml.evidenceSnapshot()
            assertEquals(derivedEv.decodedArtifacts + hostEv.decodedImages + rawEv.decodedArtifacts, snap.liveArtifacts)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(rawHtml)
            Disposer.dispose(host)
            Disposer.dispose(derived)
        }

        val finalSnap = budget.snapshot()
        assertEquals(0, finalSnap.liveArtifacts)
        assertEquals(0L, finalSnap.livePixels)
        assertEquals(0L, finalSnap.liveBytes)
    }

    fun testViewportAdmissionDefersOffscreenAndAdmitsOnScrollAndReAdmitsEvicted() {
        val topFormula = TOP_FORMULA
        val bottomFormula = BOTTOM_FORMULA
        val padding = "\n".repeat(10)
        val source = "$topFormula$padding$bottomFormula\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-viewport.md", source)
        val editor = myFixture.editor
        val topRange = ProjectionRange(0, topFormula.length)
        val bottomStart = source.indexOf(bottomFormula)
        val bottomRange = ProjectionRange(bottomStart, bottomStart + bottomFormula.length)
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        var currentWindow = NativeViewportWindow(topRange.startOffset, topRange.endOffset, unbounded = false)
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 1,
            maxTotalPixels = 100L,
            maxTotalBytes = 400L,
            viewportWindowProvider = { currentWindow },
        )
        val runtime = ImmediatePngRuntime(width = 8, height = 8)
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            drainAllEvents(iterations = 2)

            assertEquals("only top viewport formula should be requested initially", 1, runtime.totalRequests)
            assertEquals(1, controller.evidenceSnapshot().decodedArtifacts)
            assertEquals(1, budget.snapshot().liveArtifacts)

            // Scroll to bottom: top is evicted, bottom is admitted.
            currentWindow = NativeViewportWindow(bottomRange.startOffset, bottomRange.endOffset, unbounded = false)
            controller.refreshViewportAdmission()
            drainAllEvents(iterations = 2)

            assertEquals("scrolling to bottom should request bottom formula", 2, runtime.totalRequests)
            assertEquals(1, controller.evidenceSnapshot().decodedArtifacts)
            assertEquals(1L, budget.snapshot().totalEvictions)

            // Scroll back to top: evicted top formula is promoted and re-admitted.
            currentWindow = NativeViewportWindow(topRange.startOffset, topRange.endOffset, unbounded = false)
            controller.refreshViewportAdmission()
            drainAllEvents(iterations = 2)

            assertEquals("scrolling back to top should re-admit evicted top formula", 3, runtime.totalRequests)
            assertEquals(1, controller.evidenceSnapshot().decodedArtifacts)
            assertEquals(2L, budget.snapshot().totalEvictions)
        } finally {
            Disposer.dispose(controller)
        }
        assertEquals(0, budget.snapshot().liveArtifacts)
    }

    fun testSingleLargeValidArtifactAlwaysAdmitsWithoutSelfEviction() {
        val source = "$$\nlarge + matrix\n$$\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-single-large.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        // Cap is intentionally smaller than the single 16x16 (256 px / 1024 B) artifact.
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 1,
            maxTotalPixels = 16L,
            maxTotalBytes = 64L,
        )
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = ImmediatePngRuntime(width = 16, height = 16),
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            drainAllEvents(iterations = 2)

            assertEquals(1, controller.evidenceSnapshot().decodedArtifacts)
            assertEquals(1, controller.evidenceSnapshot().ownedInlays)
            assertEquals(1, budget.snapshot().liveArtifacts)
            assertEquals(0L, budget.snapshot().totalEvictions)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testDerivedCarryForwardAcrossEditSyncsBudgetKeysWithoutStaleAccounting() {
        val source = "$$\nx + y\n$$\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-carry-forward.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val budget = NativePresentationArtifactBudget()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = ImmediatePngRuntime(width = 10, height = 10),
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        try {
            val plan1 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan1)
            drainAllEvents(iterations = 2)

            assertEquals(1, budget.snapshot().liveArtifacts)
            assertEquals(400L, budget.snapshot().liveBytes)

            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(0, "Prefix text.\n\n")
            }
            val plan2 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan2)
            drainAllEvents(iterations = 2)

            assertEquals(1, controller.evidenceSnapshot().lastPlanCarriedArtifacts)
            assertEquals(1, budget.snapshot().liveArtifacts)
            assertEquals(400L, budget.snapshot().liveBytes)
            assertEquals(0L, budget.snapshot().totalEvictions)
        } finally {
            Disposer.dispose(controller)
        }
        assertEquals(0, budget.snapshot().liveArtifacts)
        assertEquals(0L, budget.snapshot().liveBytes)
    }

    fun testScrollingPlainMarkdownDoesNotInitializeDerivedRuntime() {
        val source = "# Plain Heading\n\nJust prose without any math or diagrams.\n"
        myFixture.configureByText("budget-lazy-runtime.md", source)
        val editor = myFixture.editor
        var providerCalls = 0
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = null,
            runtimeProvider = {
                providerCalls += 1
                ImmediatePngRuntime(width = 4, height = 4)
            },
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = NativePresentationArtifactBudget(),
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            controller.refreshViewportAdmission()
            assertEquals("plain Markdown scroll must not initialize JCEF runtime", 0, providerCalls)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testLateOffscreenCompletionDoesNotEvictVisiblePreview() {
        val topFormula = TOP_FORMULA
        val bottomFormula = BOTTOM_FORMULA
        val source = "$topFormula\n\n$bottomFormula\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-late-offscreen.md", source)
        val editor = myFixture.editor
        val topRange = ProjectionRange(0, topFormula.length)
        val bottomStart = source.indexOf(bottomFormula)
        val bottomRange = ProjectionRange(bottomStart, bottomStart + bottomFormula.length)
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        var currentWindow = NativeViewportWindow(topRange.startOffset, bottomRange.endOffset, unbounded = false)
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 1,
            maxTotalPixels = 100L,
            maxTotalBytes = 400L,
            viewportWindowProvider = { currentWindow },
        )
        val runtime = QueuedDerivedRuntime(width = 8, height = 8)
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            assertEquals(2, runtime.inFlight.size)

            val topReq = runtime.inFlight.entries.first { it.value.first.source.contains("top") }.value
            val bottomReq = runtime.inFlight.entries.first { it.value.first.source.contains("bottom") }.value
            runtime.inFlight.clear()

            // Complete top while both are visible.
            topReq.second(successResult(topReq.first, 8, 8))
            drainAllEvents(iterations = 2)
            assertEquals(1, controller.evidenceSnapshot().ownedInlays)

            // Scroll so only top is visible, then deliver the late bottom result.
            currentWindow = NativeViewportWindow(topRange.startOffset, topRange.endOffset, unbounded = false)
            bottomReq.second(successResult(bottomReq.first, 8, 8))
            drainAllEvents(iterations = 2)

            assertEquals(1, budget.snapshot().liveArtifacts)
            assertEquals(1, controller.evidenceSnapshot().ownedInlays)
            assertEquals(1L, budget.snapshot().totalEvictions)
            val topFold = editor.foldingModel.allFoldRegions.first { it.startOffset == topRange.startOffset }
            val bottomFold = editor.foldingModel.allFoldRegions.firstOrNull { it.startOffset == bottomRange.startOffset }
            assertFalse("visible top preview must stay collapsed", topFold.isExpanded)
            assertTrue(
                "late offscreen bottom result must be evicted cleanly without leaving a collapsed fold",
                bottomFold == null || bottomFold.isExpanded,
            )
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testBudgetAccountsFor16BitRgbaRasterStorage() {
        val colorModel = ComponentColorModel(
            ColorSpace.getInstance(ColorSpace.CS_sRGB),
            true,
            false,
            Transparency.TRANSLUCENT,
            DataBuffer.TYPE_USHORT,
        )
        val raster = colorModel.createCompatibleWritableRaster(10, 10)
        val image16 = BufferedImage(colorModel, raster, false, null)
        assertEquals(800L, estimateBufferedImageBytes(image16))

        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 10,
            maxTotalPixels = 10_000L,
            maxTotalBytes = 1_000L,
        )
        val window = NativeViewportWindow(0, 100, unbounded = false)
        var evictedCount = 0
        budget.record(NativeArtifactOwner.HOST_RESOURCE, "first", image16, ProjectionRange(0, 5), window) { _, _, _ ->
            evictedCount += 1
        }
        assertEquals(800L, budget.snapshot().liveBytes)

        budget.record(NativeArtifactOwner.HOST_RESOURCE, "second", image16, ProjectionRange(10, 15), window) { _, _, _ -> }
        assertEquals(1, evictedCount)
        assertEquals(1, budget.snapshot().liveArtifacts)
        assertEquals(800L, budget.snapshot().liveBytes)
    }

    fun testDerivedInFlightCapIncludesUnfinishedAsyncDecodes() {
        val blocks = (0 until 30).joinToString("\n\n") { "$$\nd_$it\n$$" }
        val source = "$blocks\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-async-decode-cap.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val pendingDecodes = ArrayDeque<() -> Unit>()
        val budget = NativePresentationArtifactBudget(maxInFlightDerivedRequests = 4)
        val runtime = ImmediatePngRuntime(width = 4, height = 4)
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { task -> pendingDecodes.addLast(task) },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            drainAllEvents(iterations = 2)

            assertEquals(
                "backend completions queued for decode must hold in-flight slots",
                4,
                runtime.totalRequests,
            )
            assertEquals(4, pendingDecodes.size)

            while (pendingDecodes.isNotEmpty()) {
                val batch = pendingDecodes.toList()
                pendingDecodes.clear()
                batch.forEach { it() }
                drainAllEvents(iterations = 2)
                assertTrue(
                    "unfinished decodes must not exceed cap",
                    pendingDecodes.size <= 4,
                )
            }
            assertEquals(30, runtime.totalRequests)
            assertEquals(30, controller.evidenceSnapshot().decodedArtifacts)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testRawHtmlInFlightCapSurvivesPlanReplacementAndDrainsNextGeneration() {
        val blocks1 = (0 until 6).joinToString("\n\n") { "<div>g1_$it</div>" }
        val source = "$blocks1\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-raw-html-inflight.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val callbacks = ArrayDeque<(NativeRawHtmlRenderResult) -> Unit>()
        var totalDispatched = 0
        val budget = NativePresentationArtifactBudget(maxInFlightRawHtmlRenders = 3)
        val controller = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = NativeRawHtmlRenderer { _, callback ->
                totalDispatched += 1
                callbacks.addLast(callback)
            },
            richPresentationEnabled = { true },
            artifactBudget = budget,
        )
        try {
            val plan1 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan1)
            assertEquals(3, totalDispatched)

            // Replace plan while 3 renders from generation 1 are still unfinished.
            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(doc.textLength, "\n<div>extra</div>\n")
            }
            val plan2 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan2)
            assertEquals("plan replacement must not exceed in-flight cap", 3, totalDispatched)

            // Completing stale generation-1 callbacks frees slots and drains generation 2.
            val staleBatch = callbacks.toList()
            callbacks.clear()
            staleBatch.forEach { cb ->
                cb(NativeRawHtmlRenderResult.Success(BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)))
            }
            drainAllEvents(iterations = 2)
            assertEquals(6, totalDispatched)
            assertEquals(0, controller.evidenceSnapshot().decodedArtifacts)

            while (callbacks.isNotEmpty()) {
                val batch = callbacks.toList()
                callbacks.clear()
                batch.forEach { cb ->
                    cb(NativeRawHtmlRenderResult.Success(BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)))
                }
                drainAllEvents(iterations = 2)
            }
            assertEquals(7, controller.evidenceSnapshot().decodedArtifacts)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testTwoVisibleArtifactsExceedingTightCapDoNotPingPongOnScroll() {
        val topFormula = TOP_FORMULA
        val bottomFormula = BOTTOM_FORMULA
        val source = "$topFormula\n\n$bottomFormula\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-no-pingpong.md", source)
        val editor = myFixture.editor
        val topRange = ProjectionRange(0, topFormula.length)
        val bottomStart = source.indexOf(bottomFormula)
        val bottomRange = ProjectionRange(bottomStart, bottomStart + bottomFormula.length)
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        var currentWindow = NativeViewportWindow(topRange.startOffset, bottomRange.endOffset, unbounded = false)
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 1,
            maxTotalPixels = 100L,
            maxTotalBytes = 400L,
            viewportWindowProvider = { currentWindow },
        )
        val runtime = ImmediatePngRuntime(width = 8, height = 8)
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            drainAllEvents(iterations = 2)
            assertEquals(2, runtime.totalRequests)
            assertEquals(1L, budget.snapshot().totalEvictions)

            // Repeated viewport refreshes while both remain in window must not swap/thrash.
            currentWindow = NativeViewportWindow(topRange.startOffset, bottomRange.endOffset + 1, unbounded = false)
            controller.refreshViewportAdmission()
            drainAllEvents(iterations = 2)
            assertEquals("same-window refresh must not ping-pong evicted visible artifact", 2, runtime.totalRequests)
            assertEquals(1L, budget.snapshot().totalEvictions)

            // Scrolling to isolate the evicted bottom formula cleanly re-admits it.
            // (TAIL_ANCHOR is near bottom, so bottom completed first and was evicted by top.)
            currentWindow = NativeViewportWindow(bottomRange.startOffset, bottomRange.endOffset, unbounded = false)
            controller.refreshViewportAdmission()
            drainAllEvents(iterations = 2)
            assertEquals(3, runtime.totalRequests)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testMermaidResizeBackToPreviousWidthRequeuesDeferredOffscreenDiagram() {
        val diagram = "```mermaid\ngraph TD\n  A-->B\n```"
        val source = "$diagram\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-mermaid-width.md", source)
        val editor = myFixture.editor
        val diagramRange = ProjectionRange(0, diagram.length)
        val tailOffset = source.indexOf(TAIL_ANCHOR)
        editor.caretModel.moveToOffset(tailOffset + 2)

        var currentWindow = NativeViewportWindow(diagramRange.startOffset, diagramRange.endOffset, unbounded = false)
        val requestedWidths = mutableListOf<Int>()
        val runtime = object : DerivedRendererRuntime {
            override fun render(
                request: DerivedRendererRuntimeRequest,
                callback: (DerivedRendererRuntimeResult) -> Unit,
            ) {
                val match = Regex("\"presentationWidthPx\":(\\d+)").find(request.configJson)
                match?.groupValues?.get(1)?.toIntOrNull()?.let(requestedWidths::add)
                callback(successResult(request, 8, 8))
            }

            override fun cancel(requestId: String) = Unit
            override fun dispose() = Unit
        }
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            presentationWidthProvider = { 500 },
            executeArtifactDecode = { it() },
            artifactBudget = NativePresentationArtifactBudget(viewportWindowProvider = { currentWindow }),
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            drainAllEvents(iterations = 2)
            assertEquals(listOf(500), requestedWidths)

            // Scroll off-screen, resize to 700 (deferred), then resize back to 500.
            currentWindow = NativeViewportWindow(tailOffset, source.length, unbounded = false)
            controller.refreshMermaidPresentationWidth(700)
            controller.refreshMermaidPresentationWidth(500)
            drainAllEvents(iterations = 2)
            assertEquals(listOf(500), requestedWidths)

            // Scroll back on-screen: width 500 must be dispatched cleanly.
            currentWindow = NativeViewportWindow(diagramRange.startOffset, diagramRange.endOffset, unbounded = false)
            controller.refreshViewportAdmission()
            drainAllEvents(iterations = 2)
            assertEquals(listOf(500, 500), requestedWidths)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testEvictedVisibleArtifactExceedingRemainingPixelHeadroomDoesNotReloadOnScroll() {
        val f1 = "$$\nf1 + 1\n$$"
        val f2 = "$$\nf2 + 2\n$$"
        val f3 = "$$\nf3 + 3\n$$"
        val source = "$f1\n\n$f2\n\n$f3\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-partial-headroom.md", source)
        val editor = myFixture.editor
        val f3End = source.indexOf(f3) + f3.length
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        // Each 10x10 artifact is 100 px / 400 B. 2 fit (200 px) leaving 50 px headroom < 100 px needed for the 3rd.
        var currentWindow = NativeViewportWindow(0, f3End, unbounded = false)
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 10,
            maxTotalPixels = 250L,
            maxTotalBytes = 1000L,
            viewportWindowProvider = { currentWindow },
        )
        val runtime = ImmediatePngRuntime(width = 10, height = 10)
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            controller.applyPlan(plan)
            drainAllEvents(iterations = 2)
            assertEquals(3, runtime.totalRequests)
            assertEquals(1L, budget.snapshot().totalEvictions)
            assertEquals(200L, budget.snapshot().livePixels)

            // Shifting viewport slightly while all 3 remain admitted must NOT reload the evicted 100 px item.
            currentWindow = NativeViewportWindow(0, f3End + 1, unbounded = false)
            controller.refreshViewportAdmission()
            drainAllEvents(iterations = 2)
            assertEquals(3, runtime.totalRequests)
            assertEquals(1L, budget.snapshot().totalEvictions)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testVisibleEvictedArtifactRePromotesWhenReturningToIdenticalWindowAfterHeadroomFrees() {
        val windowW = NativeViewportWindow(0, 100, unbounded = false)
        val queue = NativeViewportAdmissionQueue<String, ProjectionRange> { it }
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 1,
            maxTotalPixels = 400L,
            maxTotalBytes = 1600L,
        )
        val img = BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB)
        budget.record(NativeArtifactOwner.DERIVED, "a", img, ProjectionRange(0, 10), windowW) { win, px, bytes ->
            queue.recordEvicted("a", ProjectionRange(0, 10), win, px, bytes)
        }
        budget.record(NativeArtifactOwner.HOST_RESOURCE, "b", img, ProjectionRange(20, 30), windowW) { _, _, _ -> }
        assertTrue(queue.hasPendingWork())

        // While "b" occupies the single visible slot at windowW, "a" stays evicted.
        queue.promoteEvictedInViewport(windowW) { extraA, extraPx, extraB ->
            budget.canFitWithoutEvictingVisible(extraA, extraPx, extraB, windowW)
        }
        assertFalse(queue.hasQueued())

        // Once "b" is released (headroom freed), returning to the exact same windowW must re-promote "a".
        budget.releaseOwner(NativeArtifactOwner.HOST_RESOURCE)
        queue.promoteEvictedInViewport(windowW) { extraA, extraPx, extraB ->
            budget.canFitWithoutEvictingVisible(extraA, extraPx, extraB, windowW)
        }
        assertTrue(queue.hasQueued())
        assertEquals("a", queue.pollNextAdmitted(windowW, 0)?.first)
    }

    fun testReturningOffscreenPromotionReservesBudgetAgainstVisibleEvictedItems() {
        val windowW = NativeViewportWindow(0, 100, unbounded = false)
        val offscreenWindow = NativeViewportWindow(200, 300, unbounded = false)
        val queue = NativeViewportAdmissionQueue<String, ProjectionRange> { it }
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 4,
            maxTotalPixels = 200L,
            maxTotalBytes = 800L,
        )
        val img = BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB)
        // C (100 px) is visible in W; B (100 px) was evicted offscreen; A (100 px) was evicted while visible.
        budget.record(NativeArtifactOwner.DERIVED, "c", img, ProjectionRange(40, 50), windowW) { _, _, _ -> }
        queue.recordEvicted("a", ProjectionRange(0, 10), windowW, 100L, 400L)
        queue.recordEvicted("b", ProjectionRange(20, 30), offscreenWindow, 100L, 400L)

        queue.promoteEvictedInViewport(windowW) { extraArtifacts, extraPx, extraBytes ->
            budget.canFitWithoutEvictingVisible(extraArtifacts, extraPx, extraBytes, windowW)
        }
        // Only B should be promoted (100 visible + 100 returning off-screen = 200 px); A stays evicted.
        assertEquals("b", queue.pollNextAdmitted(windowW, 0)?.first)
        assertNull(queue.pollNextAdmitted(windowW, 0))
    }

    fun testRepeatedViewportRefreshReservesAlreadyQueuedAndInFlightFootprint() {
        val windowW = NativeViewportWindow(0, 100, unbounded = false)
        val queue = NativeViewportAdmissionQueue<String, ProjectionRange> { it }
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 2,
            maxTotalPixels = 200L,
            maxTotalBytes = 800L,
        )
        queue.recordEvicted("a", ProjectionRange(0, 10), windowW, 100L, 400L)
        queue.recordEvicted("b", ProjectionRange(20, 30), windowW, 100L, 400L)
        queue.recordEvicted("c", ProjectionRange(40, 50), windowW, 100L, 400L)

        // First call with 1 in-flight request promotes only A (1 in-flight + 1 queued = 2).
        queue.promoteEvictedInViewport(
            viewport = windowW,
            inFlightCount = 1,
        ) { extraArtifacts, extraPx, extraBytes ->
            budget.canFitWithoutEvictingVisible(extraArtifacts, extraPx, extraBytes, windowW)
        }
        // Second call before A is polled must reserve A's queued footprint + 1 in-flight and promote nothing more.
        queue.promoteEvictedInViewport(
            viewport = windowW,
            inFlightCount = 1,
        ) { extraArtifacts, extraPx, extraBytes ->
            budget.canFitWithoutEvictingVisible(extraArtifacts, extraPx, extraBytes, windowW)
        }
        assertEquals("a", queue.pollNextAdmitted(windowW, 0)?.first)
        assertNull(queue.pollNextAdmitted(windowW, 0))
    }

    fun testCoalescedDerivedDecodeAndEvictionBatchesFoldRebuildsIntoOnePassPerWave() {
        val blocks = (0 until 32).joinToString("\n\n") { "$$\nbatch_$it\n$$" }
        val source = "$blocks\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-coalesced-wave.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val pendingDecodes = ArrayDeque<() -> Unit>()
        val budget = NativePresentationArtifactBudget(
            maxTotalArtifacts = 8,
            maxTotalPixels = 8L * 16L,
            maxTotalBytes = 8L * 64L,
            maxInFlightDerivedRequests = 24,
        )
        val foldEnds = countFoldProcessingEnds(editor)
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = ImmediatePngRuntime(width = 4, height = 4),
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { task -> pendingDecodes.addLast(task) },
            artifactBudget = budget,
        )
        try {
            controller.applyPlan(NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L)))
            assertEquals(24, pendingDecodes.size)
            foldEnds.reset()
            drainDecodeWave(pendingDecodes)
            assertTrue("expected coalesced wave-1 batching (<=2 fold passes), got ${foldEnds.count}", foldEnds.count <= 2)
            while (pendingDecodes.isNotEmpty()) drainDecodeWave(pendingDecodes)

            val evidence = controller.evidenceSnapshot()
            assertEquals(8, budget.snapshot().liveArtifacts)
            assertEquals(8, evidence.decodedArtifacts)
            assertEquals(8, evidence.ownedInlays)
            assertEquals(8, evidence.collapsedFolds)
            assertEquals(8, editor.foldingModel.allFoldRegions.size)
            assertEquals(8, totalEditorInlays(editor))
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
        assertBudgetZero(budget)
        assertEditorClean(editor)
    }

    fun testCrossControllerEvictionSharesSinglePresentationBatchWithoutOrphanInlays() {
        val source = buildString {
            append("$$\nx_one\n$$\n\n$$\nx_two\n$$\n\n")
            append("![one](one.png)\n\n![two](two.png)\n\n")
            append("<div>raw-one</div>\n\n<div>raw-two</div>\n\n$TAIL_ANCHOR.\n")
        }
        myFixture.configureByText("budget-shared-batch.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val budget = NativePresentationArtifactBudget(maxTotalArtifacts = 2, maxTotalPixels = 200L, maxTotalBytes = 800L)
        assertSame(budget.batchFor(editor), budget.batchFor(editor))
        val pendingDecodes = ArrayDeque<() -> Unit>()
        val rawCallbacks = ArrayDeque<(NativeRawHtmlRenderResult) -> Unit>()
        val derived = createTestDerivedController(editor, budget, executeArtifactDecode = { pendingDecodes.addLast(it) })
        val host = createTestHostController(editor, budget)
        val rawHtml = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = NativeRawHtmlRenderer { _, callback -> rawCallbacks.addLast(callback) },
            richPresentationEnabled = { true },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            derived.applyPlan(plan)
            host.applyPlan(plan)
            rawHtml.applyPlan(plan)
            waitForHostImageLoads(host)

            drainDecodeWave(pendingDecodes, dispatch = false)
            rawCallbacks.forEach { it(NativeRawHtmlRenderResult.Success(BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB))) }
            rawCallbacks.clear()
            drainAllEvents(iterations = 3)

            assertCrossControllerParity(editor, budget, derived, host, rawHtml, maxLive = 2, minEvictions = 4L)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(rawHtml)
            Disposer.dispose(host)
            Disposer.dispose(derived)
        }
        assertBudgetZero(budget)
        assertEditorClean(editor)
    }

    fun testEvictionCallbackFailureIsolatesSiblingCompletionsInCoalescedWave() {
        val source = "$$\nfirst + 1\n$$\n\n$$\nsecond + 2\n$$\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-eviction-failure.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val budget = NativePresentationArtifactBudget(maxTotalArtifacts = 2, maxTotalPixels = 32L, maxTotalBytes = 128L)
        val seedWindow = NativeViewportWindow(0, doc.textLength, unbounded = false)
        val seedImg = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
        budget.record(NativeArtifactOwner.HOST_RESOURCE, "seed-boom", seedImg, ProjectionRange(0, 1), seedWindow) { _, _, _ ->
            throw IllegalStateException("synthetic eviction failure")
        }
        budget.record(NativeArtifactOwner.HOST_RESOURCE, "seed-ok", seedImg, ProjectionRange(0, 1), seedWindow) { _, _, _ -> }

        val pendingDecodes = ArrayDeque<() -> Unit>()
        val controller = createTestDerivedController(editor, budget, width = 4, height = 4) { pendingDecodes.addLast(it) }
        try {
            controller.applyPlan(NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L)))
            assertEquals(2, pendingDecodes.size)
            drainDecodeWave(pendingDecodes, dispatch = false)
            val failure = runCatching { UIUtil.dispatchAllInvocationEvents() }.exceptionOrNull()
            assertTrue("expected IllegalStateException, got $failure", failure is IllegalStateException)
            assertEquals("synthetic eviction failure", failure?.message)
            drainAllEvents(iterations = 2)

            val evidence = controller.evidenceSnapshot()
            assertEquals(0, evidence.pendingRequests)
            assertEquals(2, evidence.decodedArtifacts)
            assertEquals(2, evidence.ownedInlays)
            assertEquals(2, evidence.collapsedFolds)
            assertEquals(2, editor.foldingModel.allFoldRegions.size)
            assertEquals(2, totalEditorInlays(editor))
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
        assertBudgetZero(budget)
        assertEditorClean(editor)
    }

    fun testSharedBatchNotifiesSiblingControllerAdmissionWithoutSelfLoop() {
        val topFormula = TOP_FORMULA
        val htmlBlock = "<div>revealed-after-fold</div>"
        val source = "$topFormula\n\n$htmlBlock\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-sibling-notify.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val topEnd = topFormula.length
        val htmlEnd = source.indexOf(htmlBlock) + htmlBlock.length
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val budget = NativePresentationArtifactBudget(
            viewportWindowProvider = {
                val collapsed = editor.foldingModel.allFoldRegions.any { it.startOffset == 0 && !it.isExpanded }
                NativeViewportWindow(0, if (collapsed) htmlEnd else topEnd, unbounded = false)
            },
        )
        val pendingDecodes = ArrayDeque<() -> Unit>()
        val runtime = ImmediatePngRuntime(width = 8, height = 8)
        val derived = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubBudgetSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { pendingDecodes.addLast(it) },
            artifactBudget = budget,
        )
        val rawHtml = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = ImmediateRawHtmlRenderer(width = 8, height = 8),
            richPresentationEnabled = { true },
            artifactBudget = budget,
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            derived.applyPlan(plan)
            rawHtml.applyPlan(plan)
            assertEquals(0, rawHtml.evidenceSnapshot().ownedInlays)

            drainDecodeWave(pendingDecodes)
            assertEquals(1, derived.evidenceSnapshot().ownedInlays)
            assertEquals(1, rawHtml.evidenceSnapshot().ownedInlays)
            assertEquals(1, runtime.totalRequests)
        } finally {
            Disposer.dispose(rawHtml)
            Disposer.dispose(derived)
        }
        assertBudgetZero(budget)
        assertEditorClean(editor)
    }

    fun testRawHtmlEdtCallbacksOutsideBatchCoalesceIntoSingleFoldPass() {
        val blocks = (0 until 12).joinToString("\n\n") { "<div>html_$it</div>" }
        val source = "$blocks\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("budget-raw-html-coalesce.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf(TAIL_ANCHOR) + 2)

        val callbacks = ArrayDeque<(NativeRawHtmlRenderResult) -> Unit>()
        val budget = NativePresentationArtifactBudget()
        val foldEnds = countFoldProcessingEnds(editor)
        val controller = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = NativeRawHtmlRenderer { _, callback -> callbacks.addLast(callback) },
            richPresentationEnabled = { true },
            artifactBudget = budget,
        )
        try {
            controller.applyPlan(NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L)))
            assertEquals(12, callbacks.size)
            foldEnds.reset()
            callbacks.forEach { it(NativeRawHtmlRenderResult.Success(BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB))) }
            callbacks.clear()
            drainAllEvents(iterations = 2)

            assertTrue("expected coalesced raw HTML flush (<=2 fold passes), got ${foldEnds.count}", foldEnds.count <= 2)
            assertEquals(12, controller.evidenceSnapshot().ownedInlays)
            assertEquals(12, controller.evidenceSnapshot().ownedFolds)
        } finally {
            Disposer.dispose(controller)
        }
        assertBudgetZero(budget)
        assertEditorClean(editor)
    }

    private class FoldEndCounter {
        var count = 0
        fun reset() {
            count = 0
        }
    }

    private fun countFoldProcessingEnds(editor: com.intellij.openapi.editor.Editor): FoldEndCounter {
        val counter = FoldEndCounter()
        (editor.foldingModel as FoldingModelEx).addListener(
            object : FoldingListener {
                override fun onFoldProcessingEnd() {
                    counter.count += 1
                }
            },
            testRootDisposable,
        )
        return counter
    }

    private fun drainDecodeWave(pendingDecodes: ArrayDeque<() -> Unit>, dispatch: Boolean = true) {
        val wave = pendingDecodes.toList()
        pendingDecodes.clear()
        wave.forEach { it() }
        if (dispatch) drainAllEvents(iterations = 2)
    }

    private fun createTestDerivedController(
        editor: com.intellij.openapi.editor.Editor,
        budget: NativePresentationArtifactBudget,
        width: Int = 10,
        height: Int = 10,
        executeArtifactDecode: ((() -> Unit) -> Unit),
    ) = NativeDerivedPresentationController(
        editor = editor,
        runtime = ImmediatePngRuntime(width = width, height = height),
        settingsProvider = { stubBudgetSettings() },
        richPresentationEnabled = { true },
        executeArtifactDecode = executeArtifactDecode,
        artifactBudget = budget,
    )

    private fun createTestHostController(
        editor: com.intellij.openapi.editor.Editor,
        budget: NativePresentationArtifactBudget,
    ) = NativeHostResourcePresentationController(
        editor = editor,
        documentPathProvider = { Path.of(DOC_PATH) },
        imageResolver = { _, _ ->
            NativeLocalImageResult.Success(
                NativeLocalImageArtifact(
                    image = BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB),
                    mediaType = PNG_MEDIA_TYPE,
                ),
            )
        },
        richPresentationEnabled = { true },
        artifactBudget = budget,
    )

    private fun waitForHostImageLoads(host: NativeHostResourcePresentationController) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            if (host.evidenceSnapshot().pendingImageLoads == 0) break
            Thread.sleep(10L)
        }
        assertEquals(0, host.evidenceSnapshot().pendingImageLoads)
    }

    private fun assertCrossControllerParity(
        editor: com.intellij.openapi.editor.Editor,
        budget: NativePresentationArtifactBudget,
        derived: NativeDerivedPresentationController,
        host: NativeHostResourcePresentationController,
        rawHtml: NativeRawHtmlPresentationController,
        maxLive: Int,
        minEvictions: Long,
    ) {
        val snap = budget.snapshot()
        val derivedEv = derived.evidenceSnapshot()
        val hostEv = host.evidenceSnapshot()
        val rawEv = rawHtml.evidenceSnapshot()
        assertTrue("liveArtifacts=${snap.liveArtifacts} must not exceed $maxLive", snap.liveArtifacts <= maxLive)
        assertTrue("expected evictions >= $minEvictions, got ${snap.totalEvictions}", snap.totalEvictions >= minEvictions)
        assertEquals(derivedEv.decodedArtifacts + hostEv.decodedImages + rawEv.decodedArtifacts, snap.liveArtifacts)
        assertEquals(derivedEv.decodedArtifacts, derivedEv.ownedInlays)
        assertEquals(hostEv.decodedImages, hostEv.ownedImageInlays)
        assertEquals(rawEv.decodedArtifacts, rawEv.ownedInlays)
        assertEquals(derivedEv.ownedInlays, derivedEv.ownedFolds)
        assertEquals(hostEv.ownedImageInlays, hostEv.ownedImageFolds)
        assertEquals(rawEv.ownedInlays, rawEv.ownedFolds)
        assertEquals(snap.liveArtifacts, totalEditorInlays(editor))
        assertEquals(snap.liveArtifacts, editor.foldingModel.allFoldRegions.size)
    }

    private fun totalEditorInlays(editor: com.intellij.openapi.editor.Editor): Int {
        val len = editor.document.textLength
        return editor.inlayModel.getBlockElementsInRange(0, len).size +
            editor.inlayModel.getInlineElementsInRange(0, len).size
    }

    private fun assertBudgetZero(budget: NativePresentationArtifactBudget) {
        val snap = budget.snapshot()
        assertEquals(0, snap.liveArtifacts)
        assertEquals(0L, snap.livePixels)
        assertEquals(0L, snap.liveBytes)
    }

    private fun assertEditorClean(editor: com.intellij.openapi.editor.Editor) {
        assertEquals(0, editor.foldingModel.allFoldRegions.size)
        assertEquals(0, totalEditorInlays(editor))
    }

    private fun drainAllEvents(iterations: Int) {
        repeat(iterations) {
            UIUtil.dispatchAllInvocationEvents()
        }
    }

    private fun stubBudgetSettings() = MarkFlowRuntimeSettings(
        mermaidSizeMode = "FIT_TO_VIEWPORT",
        mermaidZoomPercent = 100,
        themeSource = "LIGHT",
        mermaidErrorDisplay = "INLINE_ERROR_BOX",
        katexDisplayDensity = "COMFORTABLE",
        mermaidSyntaxErrorMessage = "Diagram syntax error",
        fontFamily = "",
        baseFontSizePx = 16,
        ideColorScheme = mapOf("foreground" to "#112233"),
        ideFontFamily = "JetBrains Mono",
        ideDark = false,
        settingsRevision = 1,
    )

    private class QueuedDerivedRuntime(
        private val width: Int,
        private val height: Int,
    ) : DerivedRendererRuntime {
        val inFlight = LinkedHashMap<String, Pair<DerivedRendererRuntimeRequest, (DerivedRendererRuntimeResult) -> Unit>>()
        var maxObservedInFlight = 0
            private set
        var totalRequests = 0
            private set

        override fun render(
            request: DerivedRendererRuntimeRequest,
            callback: (DerivedRendererRuntimeResult) -> Unit,
        ) {
            totalRequests += 1
            inFlight[request.requestId] = request to callback
            maxObservedInFlight = max(maxObservedInFlight, inFlight.size)
        }

        fun drainAll() {
            while (inFlight.isNotEmpty()) {
                val batch = inFlight.entries.toList()
                inFlight.clear()
                batch.forEach { (_, pair) ->
                    val (request, callback) = pair
                    callback(successResult(request, width, height))
                }
            }
        }

        override fun cancel(requestId: String) {
            inFlight.remove(requestId)
        }

        override fun dispose() {
            inFlight.clear()
        }
    }

    private class ImmediatePngRuntime(
        private val width: Int,
        private val height: Int,
    ) : DerivedRendererRuntime {
        var totalRequests = 0
            private set

        override fun render(
            request: DerivedRendererRuntimeRequest,
            callback: (DerivedRendererRuntimeResult) -> Unit,
        ) {
            totalRequests += 1
            callback(successResult(request, width, height))
        }

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }

    private class ImmediateRawHtmlRenderer(
        private val width: Int,
        private val height: Int,
    ) : NativeRawHtmlRenderer {
        override fun render(source: String, callback: (NativeRawHtmlRenderResult) -> Unit) {
            callback(NativeRawHtmlRenderResult.Success(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)))
        }
    }
}

private fun successResult(
    request: DerivedRendererRuntimeRequest,
    width: Int,
    height: Int,
): DerivedRendererRuntimeResult {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    return DerivedRendererRuntimeResult(
        requestId = request.requestId,
        kind = request.kind.wireName,
        status = SUCCESS_STATUS,
        identity = request.identity,
        presentationArtifact = DerivedRendererPresentationArtifact(
            mediaType = PNG_MEDIA_TYPE,
            contentBase64 = Base64.getEncoder().encodeToString(bytes),
            width = width,
            height = height,
        ),
    )
}
