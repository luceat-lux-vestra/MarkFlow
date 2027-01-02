package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.algorist.markflow.trust.NativeLocalImageArtifact
import com.algorist.markflow.trust.NativeLocalImageResult
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.math.max

private const val TAIL_ANCHOR = "Tail anchor"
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

            runtime.drainAll()
            UIUtil.dispatchAllInvocationEvents()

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
        val topFormula = "$$\ntop + 1\n$$"
        val bottomFormula = "$$\nbottom + 2\n$$"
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
