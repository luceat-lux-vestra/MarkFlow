package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.algorist.markflow.trust.NativeLocalImageArtifact
import com.algorist.markflow.trust.NativeLocalImageResult
import com.google.gson.JsonParser
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Color
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    fun testScreenReaderTransitionRevokesSameIdentityDecodeAndReleasesListener() {
        myFixture.configureByText("screen-reader-transition.md", representativeSource())
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        val source = editor.document.text
        val stamp = editor.document.modificationStamp
        val initial = ScreenReader.isActive()
        val runtime = DeferredRuntime(callbackOnCancel = true)
        val decodes = ArrayDeque<() -> Unit>()
        val screenReaderLifetime = Disposer.newDisposable("screen reader lifetime witness")
        Disposer.register(testRootDisposable, screenReaderLifetime)
        var lifetimeNotifications = 0
        var parent: NativePresentationController? = null
        try {
            ScreenReader.setActive(false)
            ScreenReader.addPropertyChangeListener(ScreenReader.SCREEN_READER_ACTIVE_PROPERTY, screenReaderLifetime) {
                lifetimeNotifications++
            }
            val derived = NativeDerivedPresentationController(
                editor = editor,
                runtime = runtime,
                settingsProvider = { runtimeSettings() },
                presentationWidthProvider = { 731 },
                executeArtifactDecode = { decodes.addLast(it) },
            )
            val owner = NativePresentationController(
                editor,
                configGeneration = { 1L },
                derivedPresentation = derived,
                screenReaderListenerLifetime = screenReaderLifetime,
            )
            parent = owner
            val originalPlan = owner.currentPlan!!.identity
            val old = runtime.rendered.toList()
            assertEquals(3, old.size)
            val oldMath = old.first { it.request.kind.wireName == "katex" }
            oldMath.callback(successWithPng(oldMath.request))
            assertEquals(1, decodes.size)

            ScreenReader.setActive(true)
            assertEquals(originalPlan, owner.currentPlan!!.identity)
            val fallback = derived.evidenceSnapshot()
            assertEquals(0, fallback.pendingRequests)
            assertEquals(0, fallback.ownedFolds)
            assertEquals(0, fallback.ownedInlays)
            assertEquals(0, fallback.decodedArtifacts)
            assertEquals(2, runtime.cancelled.size)
            assertEquals(0L, fallback.rendererFailures)

            ScreenReader.setActive(false)
            assertEquals(originalPlan, owner.currentPlan!!.identity)
            val fresh = runtime.rendered.drop(old.size)
            assertEquals(3, fresh.size)
            decodes.removeFirst().invoke() // Same document/config identity; old decode must be revoked.
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1L, derived.evidenceSnapshot().staleResultsRejected)
            assertEquals(0, derived.evidenceSnapshot().decodedArtifacts)
            assertEquals(0, derived.evidenceSnapshot().ownedInlays)

            old.filter { it !== oldMath }.forEach { it.callback(successWithPng(it.request)) }
            assertTrue(decodes.isEmpty())
            fresh.forEach { it.callback(successWithPng(it.request)) }
            assertEquals(3, decodes.size)
            while (decodes.isNotEmpty()) decodes.removeFirst().invoke()
            UIUtil.dispatchAllInvocationEvents()
            val restored = derived.evidenceSnapshot()
            assertEquals(3, restored.decodedArtifacts)
            assertEquals(3, restored.ownedInlays)
            assertEquals(3, restored.collapsedFolds)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)

            // A real platform listener sharing the exact lifetime is independent of the
            // controller's disposed guard. It must receive both active transitions and no
            // notifications after direct disposal, even though the platform is still toggled.
            assertEquals(2, lifetimeNotifications)
            owner.dispose()
            val requestCount = runtime.rendered.size
            ScreenReader.setActive(true)
            ScreenReader.setActive(false)
            assertEquals("global listener lifetime must be retired", 2, lifetimeNotifications)
            assertEquals(requestCount, runtime.rendered.size)
            Disposer.dispose(owner)
            parent = null
            assertEquals(1, runtime.disposeCalls)
        } finally {
            parent?.let(Disposer::dispose)
            ScreenReader.setActive(initial)
        }
    }

    fun testHeldValidDecodedArtifactAcknowledgesStaleRejection() =
        verifyHeldStaleDecodeProof(validPng = true)

    fun testHeldInvalidArtifactCannotAcknowledgeSuccessfulStaleDecodeRejection() =
        verifyHeldStaleDecodeProof(validPng = false)

    private fun verifyHeldStaleDecodeProof(validPng: Boolean) {
        myFixture.configureByText("held-stale-decode.md", representativeSource())
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        val source = editor.document.text
        val stamp = editor.document.modificationStamp
        val caret = editor.caretModel.offset
        val runtime = DeferredRuntime()
        val decodes = ArrayDeque<() -> Unit>()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
            presentationWidthProvider = { 731 },
            executeArtifactDecode = { decodes.addLast(it) },
        )
        val property = OwnedNativeFileEditorRuntimeProbe.OUTPUT_PROPERTY
        val previous = System.getProperty(property)
        try {
            // Exercise the existing guarded diagnostic boundary; no probe startup
            // or real filesystem output is invoked by this fixture.
            System.setProperty(property, "held-stale-decode-test-only")
            controller.applyPlan(plan(configGeneration = 1L))
            val hold = controller.armArtifactDecodeHoldForDiagnostics()
            val math = runtime.rendered.single {
                it.request.kind.wireName == "katex" && it.request.configJson.contains("\"displayMode\":false")
            }
            val valid = successWithPng(math.request)
            val result = if (validPng) valid else valid.copy(
                presentationArtifact = requireNotNull(valid.presentationArtifact).copy(
                    contentBase64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)),
                ),
            )
            math.callback(result)
            assertEquals(NativeArtifactDecodeHold.Witness("KATEX_INLINE", 1, 1), hold.witness)
            assertTrue("captured decode must not run before release", decodes.isEmpty())

            controller.revokeForSource()
            val before = controller.evidenceSnapshot()
            hold.release()
            assertTrue(hold.released)
            assertEquals(1, decodes.size)
            decodes.removeFirst().invoke()
            UIUtil.dispatchAllInvocationEvents()

            val stale = controller.evidenceSnapshot()
            assertEquals(before.staleResultsRejected + 1, stale.staleResultsRejected)
            assertEquals(before.missingArtifacts, stale.missingArtifacts)
            assertEquals("only a successfully decoded stale artifact is diagnostic proof", validPng, hold.staleRejected)
            assertEquals(0, stale.decodedArtifacts)
            assertEquals(0, stale.ownedInlays)
            assertEquals(0, stale.ownedFolds)
            assertEquals(0, stale.pendingRequests)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(caret, editor.caretModel.offset)
        } finally {
            try {
                Disposer.dispose(controller)
            } finally {
                if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
            }
        }
    }

    fun testScreenReaderLayoutFailureStillRevokesExistingOwnersAndPendingDecode() =
        verifyFailedScreenReaderTransition(failPlanning = false)

    fun testScreenReaderPlannerCancellationStillRevokesExistingOwnersAndPendingDecode() =
        verifyFailedScreenReaderTransition(failPlanning = true)

    private fun verifyFailedScreenReaderTransition(failPlanning: Boolean) {
        val source = """
            # Heading

            | name | value |
            | --- | --- |
            | alpha | beta |

            Reference[^note].

            [^note]: Footnote body.

            ![ready](ready.png)

            ![held](held.png)

            Before <span>safe</span> after.

            Before <span>held</span> after.

        """.trimIndent() + "\n" + representativeSource()
        myFixture.configureByText("screen-reader-failed-transition.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf("Plain body") + 2)
        val stamp = editor.document.modificationStamp
        val initial = ScreenReader.isActive()
        val runtime = DeferredRuntime(callbackOnCancel = true)
        val decodes = ArrayDeque<() -> Unit>()
        val imageEntered = CountDownLatch(1)
        val imageRelease = CountDownLatch(1)
        val htmlCallbacks = mutableListOf<(NativeRawHtmlRenderResult) -> Unit>()
        val cancelled = ProcessCanceledException()
        var failTransition = false
        var layoutFailures = 0
        var enabled = true
        var parent: NativePresentationController? = null
        try {
            ScreenReader.setActive(false)
            val lease = OwnedScreenReaderFoldingLease(
                readEnabled = { enabled },
                writeEnabled = { enabled = it },
                refreshGeometry = {
                    if (failTransition && !failPlanning && !enabled) {
                        layoutFailures++
                        error("synthetic folding layout failure")
                    }
                },
            )
            val derived = NativeDerivedPresentationController(
                editor = editor,
                runtime = runtime,
                settingsProvider = { runtimeSettings() },
                presentationWidthProvider = { 731 },
                executeArtifactDecode = { decodes.addLast(it) },
            )
            // Both host images are inert in-memory fixtures. One is held until
            // the failure-path revocation; no real filesystem or navigation.
            val host = NativeHostResourcePresentationController(
                editor = editor,
                documentPathProvider = { Path.of("fixture.md") },
                imageResolver = { _, target ->
                    if (target == "held.png") {
                        imageEntered.countDown()
                        check(imageRelease.await(15, TimeUnit.SECONDS))
                    }
                    NativeLocalImageResult.Success(
                        NativeLocalImageArtifact(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "image/png"),
                    )
                },
                externalNavigator = { error("unexpected navigation") },
            )
            val raw = NativeRawHtmlPresentationController(
                editor = editor,
                renderer = NativeRawHtmlRenderer { _, callback -> htmlCallbacks += callback },
            )
            val owner = NativePresentationController(
                editor = editor,
                planner = { snapshot ->
                    if (failTransition && failPlanning) throw cancelled
                    NativeMarkdownProjectionPlanner.plan(snapshot)
                },
                derivedPresentation = derived,
                hostResources = host,
                rawHtmlPresentation = raw,
                screenReaderFoldingLease = lease,
            )
            parent = owner
            assertTrue(owner.evidenceSnapshot().headingFolds > 0)
            assertTrue(owner.tableEvidenceSnapshot().ownedInlays > 0)
            assertTrue(owner.footnoteEvidenceSnapshot().ownedInlays > 0)
            assertTrue(imageEntered.await(5, TimeUnit.SECONDS))
            awaitCleanupFixtureCondition { host.evidenceSnapshot().ownedImageInlays == 1 }
            assertEquals(1, host.evidenceSnapshot().pendingImageLoads)
            assertEquals(2, htmlCallbacks.size)
            htmlCallbacks.first()(NativeRawHtmlRenderResult.Success(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)))
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, raw.evidenceSnapshot().ownedInlays)
            assertEquals(1, raw.evidenceSnapshot().pendingRequests)
            val old = runtime.rendered.toList()
            assertEquals(3, old.size)
            old.first { it.request.kind.wireName == "katex" }.let { it.callback(successWithPng(it.request)) }
            assertEquals(1, decodes.size)

            failTransition = true
            val failure = runCatching { ScreenReader.setActive(true) }.exceptionOrNull()
            if (failPlanning) assertSame(cancelled, failure) else assertNull(failure)
            assertNull(owner.currentPlan)
            assertEquals(0, owner.evidenceSnapshot().headingFolds)
            assertEquals(0, owner.tableEvidenceSnapshot().ownedInlays)
            assertEquals(0, owner.footnoteEvidenceSnapshot().ownedInlays)
            assertEquals(0, owner.footnoteEvidenceSnapshot().ownedFolds)
            assertEquals(0, host.evidenceSnapshot().ownedImageInlays)
            assertEquals(0, host.evidenceSnapshot().ownedImageFolds)
            assertEquals(0, host.evidenceSnapshot().pendingImageLoads)
            assertEquals(0, raw.evidenceSnapshot().ownedInlays)
            assertEquals(0, raw.evidenceSnapshot().ownedFolds)
            assertEquals(0, raw.evidenceSnapshot().pendingRequests)
            imageRelease.countDown()
            awaitCleanupFixtureCondition { host.evidenceSnapshot().staleImageResultsRejected == 1L }
            val htmlStaleAfterRevocation = raw.evidenceSnapshot().staleResultsRejected
            htmlCallbacks.last()(NativeRawHtmlRenderResult.Success(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)))
            UIUtil.dispatchAllInvocationEvents()
            // Raw HTML's existing protocol discards removed request IDs without
            // incrementing the stale-delivery counter; the late callback owns nothing.
            assertEquals(htmlStaleAfterRevocation, raw.evidenceSnapshot().staleResultsRejected)
            assertEquals(0, raw.evidenceSnapshot().decodedArtifacts)
            assertEquals(0, host.evidenceSnapshot().ownedImageInlays)
            assertEquals(0, raw.evidenceSnapshot().ownedInlays)
            val fallback = derived.evidenceSnapshot()
            assertEquals(0, fallback.pendingRequests)
            assertEquals(0, fallback.ownedFolds)
            assertEquals(0, fallback.ownedInlays)
            assertEquals(2, runtime.cancelled.size)
            decodes.removeFirst().invoke()
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1L, derived.evidenceSnapshot().staleResultsRejected)
            assertEquals(0, derived.evidenceSnapshot().ownedInlays)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(source.indexOf("Plain body") + 2, editor.caretModel.offset)

            if (!failPlanning) {
                // Keep the injected layout failure persistent across two separate
                // ordinary caret activities. Each settled activity allows one
                // bounded geometry repair within its attempted ON acquisition,
                // not another planner, renderer request or self-scheduled loop.
                assertEquals(2, layoutFailures)
                repeat(2) {
                    val expectedFailures = layoutFailures + 2
                    val offset = editor.caretModel.offset + 1
                    editor.caretModel.moveToOffset(offset)
                    awaitCleanupFixtureCondition { layoutFailures >= expectedFailures }
                    UIUtil.dispatchAllInvocationEvents()
                    assertEquals("one bounded geometry repair per settled activity, not a self-scheduled loop",
                        expectedFailures, layoutFailures)
                    assertTrue(ScreenReader.isActive())
                    assertTrue(enabled)
                    assertTrue(lease.restorationDeferred)
                    assertFalse(lease.sourceVisibilityRequired)
                    assertNull(owner.currentPlan)
                    assertEquals(0, owner.evidenceSnapshot().headingFolds)
                    assertEquals(0, owner.tableEvidenceSnapshot().ownedInlays)
                    assertEquals(0, owner.footnoteEvidenceSnapshot().ownedInlays)
                    assertEquals(0, host.evidenceSnapshot().ownedImageInlays)
                    assertEquals(0, raw.evidenceSnapshot().ownedInlays)
                    assertEquals(0, derived.evidenceSnapshot().ownedInlays)
                    assertEquals(3, runtime.rendered.size)
                    assertEquals(offset, editor.caretModel.offset)
                    assertEquals(source, editor.document.text)
                    assertEquals(stamp, editor.document.modificationStamp)
                }

                // Only the next ordinary activity after the layout repair may
                // recover the ON lease, without a source edit or mode toggle.
                failTransition = false
                val retryOffset = editor.caretModel.offset + 1
                editor.caretModel.moveToOffset(retryOffset)
                awaitCleanupFixtureCondition { !enabled && owner.currentPlan != null }
                assertTrue(ScreenReader.isActive())
                assertTrue(lease.sourceVisibilityRequired)
                assertFalse(lease.restorationDeferred)
                assertEquals(retryOffset, editor.caretModel.offset)
                assertEquals(source, editor.document.text)
                assertEquals(stamp, editor.document.modificationStamp)
                assertEquals(0, owner.evidenceSnapshot().headingFolds)
                assertEquals(0, owner.tableEvidenceSnapshot().ownedInlays)
                assertEquals(0, owner.footnoteEvidenceSnapshot().ownedInlays)
                assertEquals(0, host.evidenceSnapshot().ownedImageInlays)
                assertEquals(0, raw.evidenceSnapshot().ownedInlays)
                assertEquals(0, derived.evidenceSnapshot().ownedInlays)
                assertEquals(3, runtime.rendered.size)
            }
            failTransition = false
            ScreenReader.setActive(false)
            assertTrue(owner.evidenceSnapshot().headingFolds > 0)
            assertTrue(owner.tableEvidenceSnapshot().ownedInlays > 0)
            assertTrue(owner.footnoteEvidenceSnapshot().ownedInlays > 0)
            awaitCleanupFixtureCondition { host.evidenceSnapshot().ownedImageInlays == 2 }
            assertEquals(4, htmlCallbacks.size)
            htmlCallbacks.takeLast(2).forEach {
                it(NativeRawHtmlRenderResult.Success(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)))
            }
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(2, raw.evidenceSnapshot().ownedInlays)
            assertEquals(6, runtime.rendered.size)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
        } finally {
            imageRelease.countDown()
            failTransition = false
            parent?.let(Disposer::dispose)
            ScreenReader.setActive(initial)
        }
    }

    private fun awaitCleanupFixtureCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            Thread.sleep(10)
        }
        assertTrue("fixture callback did not reach the required evidence before its deadline", condition())
    }

    fun testDeferredAccessibilityRecoveryDoesNotRelabelPlannerFailureAsLayout() {
        val source = "# Heading\n\nplain source\n"
        myFixture.configureByText("deferred-planner-failure.md", source)
        val editor = myFixture.editor
        val caret = source.indexOf("plain source") + 2
        editor.caretModel.moveToOffset(caret)
        val stamp = editor.document.modificationStamp
        val initial = ScreenReader.isActive()
        val plannerFailure = IllegalStateException("synthetic unexpected planner failure")
        var failLayout = false
        var failPlanner = false
        var enabled = true
        var parent: NativePresentationController? = null
        try {
            ScreenReader.setActive(false)
            val lease = OwnedScreenReaderFoldingLease(
                readEnabled = { enabled },
                writeEnabled = { enabled = it },
                refreshGeometry = { if (failLayout && !enabled) error("synthetic invalid layout") },
            )
            val owner = NativePresentationController(
                editor = editor,
                planner = { snapshot ->
                    if (failPlanner) throw plannerFailure
                    NativeMarkdownProjectionPlanner.plan(snapshot)
                },
                screenReaderFoldingLease = lease,
            )
            parent = owner
            assertTrue(owner.evidenceSnapshot().headingFolds > 0)
            failLayout = true
            ScreenReader.setActive(true)
            assertTrue(lease.restorationDeferred)
            assertTrue(enabled)
            assertNull(owner.currentPlan)

            // The same deferred callback path used by settled caret activity must
            // propagate a planner failure after the lease itself has recovered.
            failLayout = false
            failPlanner = true
            val actual = runCatching { owner.refreshDeferredAccessibility() }.exceptionOrNull()
            assertSame(plannerFailure, actual)
            assertFalse(enabled)
            assertTrue(lease.sourceVisibilityRequired)
            assertFalse(lease.restorationDeferred)
            assertNull(owner.currentPlan)
            assertEquals(0, owner.evidenceSnapshot().headingFolds)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(caret, editor.caretModel.offset)

            failPlanner = false
            editor.caretModel.moveToOffset(caret + 1)
            awaitCleanupFixtureCondition { owner.currentPlan != null }
            assertTrue(ScreenReader.isActive())
            assertEquals(0, owner.evidenceSnapshot().headingFolds)
            ScreenReader.setActive(false)
            assertTrue(owner.evidenceSnapshot().headingFolds > 0)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)

            // The synchronous transition uses the same phase-specific boundary:
            // an ordinary planner ISE is unexpected, not a layout warning.
            failPlanner = true
            assertSame(plannerFailure, runCatching { ScreenReader.setActive(true) }.exceptionOrNull())
            assertTrue(ScreenReader.isActive())
            assertNull(owner.currentPlan)
            assertEquals(0, owner.evidenceSnapshot().headingFolds)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
        } finally {
            failLayout = false
            failPlanner = false
            parent?.let(Disposer::dispose)
            ScreenReader.setActive(initial)
        }
    }

    fun testNestedScreenReaderModeDoesNotStartRendererForObsoletePlan() {
        val source = representativeSource()
        myFixture.configureByText("screen-reader-obsolete-plan.md", source)
        val editor = myFixture.editor
        val caret = source.indexOf("Plain body") + 2
        editor.caretModel.moveToOffset(caret)
        val stamp = editor.document.modificationStamp
        val initial = ScreenReader.isActive()
        val runtime = DeferredRuntime(callbackOnCancel = true)
        var nestedMode = false
        var parent: NativePresentationController? = null
        try {
            ScreenReader.setActive(false)
            val derived = NativeDerivedPresentationController(
                editor = editor,
                runtime = runtime,
                settingsProvider = { runtimeSettings() },
                presentationWidthProvider = { 731 },
            )
            val owner = NativePresentationController(
                editor = editor,
                planner = { snapshot ->
                    if (nestedMode) {
                        nestedMode = false
                        ScreenReader.setActive(false)
                    }
                    NativeMarkdownProjectionPlanner.plan(snapshot)
                },
                derivedPresentation = derived,
            )
            parent = owner
            val before = runtime.rendered.toList()
            val appliedBefore = owner.evidenceSnapshot().refreshesApplied
            assertEquals(3, before.size)
            assertEquals(3, derived.evidenceSnapshot().pendingRequests)

            nestedMode = true
            ScreenReader.setActive(true)
            assertFalse(ScreenReader.isActive())
            assertNull(owner.currentPlan)
            assertEquals(appliedBefore, owner.evidenceSnapshot().refreshesApplied)
            assertEquals(before.size, runtime.rendered.size)
            assertEquals(before.map { it.request.requestId }, runtime.cancelled)
            assertEquals(0, derived.evidenceSnapshot().pendingRequests)
            assertEquals(0, derived.evidenceSnapshot().ownedFolds)
            assertEquals(0, derived.evidenceSnapshot().ownedInlays)

            editor.caretModel.moveToOffset(caret + 1)
            awaitCleanupFixtureCondition { derived.evidenceSnapshot().pendingRequests == 3 }
            assertEquals(before.size + 3, runtime.rendered.size)
            assertTrue(owner.evidenceSnapshot().refreshesApplied > appliedBefore)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(caret + 1, editor.caretModel.offset)
        } finally {
            nestedMode = false
            parent?.let(Disposer::dispose)
            ScreenReader.setActive(initial)
        }
    }

    fun testFailingBackendCancellationRevokesAllRequestsAndVisualsBeforePropagating() =
        verifyBackendCleanupFailure(ProcessCanceledException(), terminal = false, disposeFailure = false)

    fun testFatalBackendCancellationStillDisposesExactRuntimeAndClearsVisualsOnce() =
        verifyBackendCleanupFailure(LinkageError("synthetic fatal cancel"), terminal = true, disposeFailure = false)

    fun testBackendDisposalCancellationPropagatesAfterOrdinaryCancelFailuresAndCleanup() =
        verifyBackendCleanupFailure(ProcessCanceledException(), terminal = true, disposeFailure = true)

    private fun verifyBackendCleanupFailure(expected: Throwable, terminal: Boolean, disposeFailure: Boolean) {
        val source = representativeSource().replace("Plain body", "Another \$x+y\$.\n\nPlain body")
        myFixture.configureByText("derived-cleanup-failure.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf("Plain body") + 2)
        val stamp = editor.document.modificationStamp
        val runtime = DeferredRuntime(callbackOnCancel = true)
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
            presentationWidthProvider = { 731 },
            executeArtifactDecode = { it() },
        )
        try {
            controller.applyPlan(plan(configGeneration = 1L))
            val original = runtime.rendered.toList()
            assertEquals(4, original.size)
            val mermaid = original.first { it.request.kind.wireName == "mermaid" }
            mermaid.callback(
                DerivedRendererRuntimeResult(
                    requestId = mermaid.request.requestId,
                    status = "failure",
                    kind = mermaid.request.kind.wireName,
                    identity = mermaid.request.identity,
                    code = "RENDER_FAILED",
                    retryable = false,
                    message = "synthetic renderer failure",
                )
            )
            val math = original.first { it.request.kind.wireName == "katex" }
            math.callback(successWithPng(math.request))
            UIUtil.dispatchAllInvocationEvents()
            val remaining = original.filter { it !== mermaid && it !== math }
            val ids = remaining.map { it.request.requestId }
            assertEquals(2, ids.size)
            val before = controller.evidenceSnapshot()
            assertEquals(2, before.pendingRequests)
            assertEquals(1, before.ownedInlays)
            assertEquals(1, before.ownedErrorInlays)

            runtime.cancelHook = { requestId ->
                // Simulate a synchronous backend callback for a different selected
                // request before this cancel throws. Both must already be revoked.
                if (requestId == ids.first()) {
                    remaining.last().let { it.callback(successWithPng(it.request)) }
                }
            }
            if (disposeFailure) {
                // Ordinary optional backend cleanup failures must not mask the
                // later cancellation/fatal outcome or skip remaining requests.
                runtime.cancelFailure = { IllegalStateException("synthetic optional cancel") }
                runtime.terminalFailure = expected
            } else {
                runtime.cancelFailure = { requestId -> if (requestId == ids.first()) expected else null }
            }

            val actual = runCatching {
                if (terminal) controller.dispose() else controller.revokeForSource()
            }.exceptionOrNull()
            assertSame(expected, actual)
            assertEquals(ids, runtime.cancelled)
            remaining.forEach { it.callback(successWithPng(it.request)) }
            UIUtil.dispatchAllInvocationEvents()
            val after = controller.evidenceSnapshot()
            assertEquals(0, after.pendingRequests)
            assertEquals(0, after.ownedFolds)
            assertEquals(0, after.ownedInlays)
            assertEquals(0, after.ownedErrorInlays)
            assertEquals(0, after.decodedArtifacts)
            assertEquals(before.rendererFailures, after.rendererFailures)
            assertNull(after.planIdentity)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(source.indexOf("Plain body") + 2, editor.caretModel.offset)

            if (terminal) {
                assertEquals(1, runtime.disposeCalls)
                controller.dispose()
                assertEquals(1, runtime.disposeCalls)
                assertEquals(ids, runtime.cancelled)
                val rejected = runCatching { controller.applyPlan(plan(1L)) }.exceptionOrNull()
                assertEquals("native derived presentation controller is disposed", rejected?.message)
            } else {
                assertEquals(0, runtime.disposeCalls)
                runtime.cancelFailure = { null }
                runtime.cancelHook = {}
                controller.applyPlan(plan(1L))
                assertEquals(4, controller.evidenceSnapshot().pendingRequests)
            }
        } finally {
            runtime.cancelHook = {}
            runtime.cancelFailure = { null }
            runtime.terminalFailure = null
            controller.dispose()
        }
        assertEquals(1, runtime.disposeCalls)
    }

    fun testActiveModeRejectsRendererResultBeforeOwnerRefreshCanRun() {
        myFixture.configureByText("screen-reader-callback.md", representativeSource())
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        val source = editor.document.text
        val stamp = editor.document.modificationStamp
        val runtime = DeferredRuntime()
        val decodes = ArrayDeque<() -> Unit>()
        var enabled = true
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { enabled },
            executeArtifactDecode = { decodes.addLast(it) },
        )
        Disposer.register(testRootDisposable, controller)
        val current = plan(1L)
        controller.applyPlan(current)
        enabled = false
        val rendered = runtime.rendered.first()
        rendered.callback(successWithPng(rendered.request))
        assertTrue(decodes.isEmpty())
        assertEquals(1L, controller.evidenceSnapshot().staleResultsRejected)
        assertEquals(0, controller.evidenceSnapshot().collapsedFolds)
        controller.applyPlan(current)
        assertEquals(0, controller.evidenceSnapshot().ownedFolds)
        assertEquals(0, controller.evidenceSnapshot().ownedInlays)
        assertEquals(source, editor.document.text)
        assertEquals(stamp, editor.document.modificationStamp)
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

    fun testKatexRequestPropagatesBaseFontSizeAndKeepsIdeForegroundIndependentOfMermaidTheme() {
        myFixture.configureByText("katex-settings-scope.md", representativeSource())
        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("Plain body") + 2)
        val runtime = DeferredRuntime()
        var currentBaseFontSizePx = 16
        var currentThemeSource = "LIGHT"
        var currentForeground = "#112233"
        val controller = NativeDerivedPresentationController(
            editor = myFixture.editor,
            runtime = runtime,
            settingsProvider = {
                runtimeSettings(
                    themeSource = currentThemeSource,
                    baseFontSizePx = currentBaseFontSizePx,
                    ideColorScheme = mapOf("foreground" to currentForeground),
                )
            },
            richPresentationEnabled = { true },
        )

        controller.applyPlan(plan(configGeneration = 1L))
        val firstKatex = runtime.rendered
            .filter { it.request.kind.wireName == "katex" }
        assertEquals(2, firstKatex.size)
        firstKatex.forEach { rendered ->
            val config = JsonParser.parseString(rendered.request.configJson).asJsonObject
            assertEquals(16, config.get("baseFontSizePx").asInt)
            assertEquals("#112233", config.get("foreground").asString)
        }

        currentBaseFontSizePx = 22
        currentThemeSource = "DARK"
        currentForeground = "#abcdef"
        controller.applyPlan(plan(configGeneration = 2L))

        val secondKatex = runtime.rendered
            .drop(3)
            .filter { it.request.kind.wireName == "katex" }
        assertEquals(2, secondKatex.size)
        secondKatex.forEach { rendered ->
            val config = JsonParser.parseString(rendered.request.configJson).asJsonObject
            assertEquals(22, config.get("baseFontSizePx").asInt)
            assertEquals("#abcdef", config.get("foreground").asString)
            assertFalse(config.has("themeSource"))
        }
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

    fun testGanttRequestUsesMeasuredCardContentWidthWithoutInjectedProvider() {
        val source = "Plain body\n\n```mermaid\ngantt\n    title Schedule\n" +
            "    dateFormat YYYY-MM-DD\n    Task : 2026-01-01, 1d\n```\n"
        myFixture.configureByText("gantt-card-width.md", source)
        val editor = myFixture.editor as EditorEx
        editor.scrollPane.viewport.setSize(900, 300)
        editor.caretModel.moveToOffset(2)
        val viewport = editor.scrollingModel.visibleArea.width
        assertEquals("test must exercise a measured production viewport", 900, viewport)
        val policy = mermaidLayoutPolicy(editor)
        val expectedWidth = viewport - 2 * policy.blockViewportInset() - 2 * mermaidChromeInset(policy)
        val runtime = DeferredRuntime()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
        )
        Disposer.register(testRootDisposable, controller)

        controller.applyPlan(plan(configGeneration = 1L))

        val req = runtime.rendered.single { it.request.kind.wireName == "mermaid" }.request
        assertTrue(
            "Gantt must receive the card content width, not the outer viewport: ${req.configJson}",
            req.configJson.contains("\"presentationWidthPx\":$expectedWidth"),
        )
        assertEquals(source, editor.document.text)

        val zoomableEditor = editor as com.intellij.openapi.editor.impl.EditorImpl
        val originalFontSize = editor.colorsScheme.editorFontSize2D
        try {
            zoomableEditor.setFontSize(originalFontSize + 12f)
            assertEquals("font-only change must preserve the measured viewport", viewport,
                editor.scrollingModel.visibleArea.width)
            val resizedPolicy = mermaidLayoutPolicy(editor)
            val resizedWidth = viewport - 2 * resizedPolicy.blockViewportInset() - 2 * mermaidChromeInset(resizedPolicy)
            assertTrue("fixture must change the card content width", resizedWidth < expectedWidth)

            UIUtil.dispatchAllInvocationEvents()

            assertEquals(2, runtime.rendered.size)
            assertTrue("the old-width request must be cancelled", req.requestId in runtime.cancelled)
            val refreshed = runtime.rendered.last().request
            assertEquals("mermaid", refreshed.kind.wireName)
            assertTrue(
                "Font refresh must use the new chrome width: ${refreshed.configJson}",
                refreshed.configJson.contains("\"presentationWidthPx\":$resizedWidth"),
            )
            assertEquals(source, editor.document.text)
        } finally {
            zoomableEditor.setFontSize(originalFontSize)
        }
    }

    fun testMermaidContentFontEventRefreshesFamilyMetricsAtSameFontSize() {
        myFixture.configureByText("family-viewport.md", representativeSource())
        val editor = myFixture.editor as EditorEx
        editor.scrollPane.viewport.setSize(900, 300)
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        val originalScheme = editor.colorsScheme
        val scheme = com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.clone()
            as com.intellij.openapi.editor.colors.EditorColorsScheme
        scheme.editorFontName = "Monospaced"
        scheme.editorFontSize = 32
        editor.setColorsScheme(scheme)

        val runtime = DeferredRuntime()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
        )
        Disposer.register(testRootDisposable, controller)
        try {
            val viewport = editor.scrollingModel.visibleArea.width
            val fontSize = editor.colorsScheme.editorFontSize2D
            controller.applyPlan(plan(configGeneration = 1L))
            val first = runtime.rendered.single { it.request.kind.wireName == "mermaid" }
            val originalWidth = mermaidPresentationAvailableWidth(editor)
            val families = listOf("Dialog", "SansSerif", "Serif", "Liberation Sans", "DejaVu Sans")
            val newWidth = families.firstNotNullOfOrNull { family ->
                editor.colorsScheme.editorFontName = family
                mermaidPresentationAvailableWidth(editor)?.takeIf { it != originalWidth }
            }
            assertNotNull("fixture needs two distinct font-family gutters", newWidth)
            assertEquals(fontSize, editor.colorsScheme.editorFontSize2D)
            assertEquals(viewport, editor.scrollingModel.visibleArea.width)
            editor.contentComponent.font = editor.colorsScheme.getFont(
                com.intellij.openapi.editor.colors.EditorFontType.PLAIN,
            )

            UIUtil.dispatchAllInvocationEvents()

            val requests = runtime.rendered.filter { it.request.kind.wireName == "mermaid" }
            assertEquals("same-size font change must trigger a width refresh", 2, requests.size)
            assertTrue(first.request.requestId in runtime.cancelled)
            assertTrue(requests.last().request.configJson.contains("\"presentationWidthPx\":$newWidth"))
        } finally {
            Disposer.dispose(controller)
            editor.setColorsScheme(originalScheme)
        }
    }

    fun testMermaidDecodeFromOlderWidthGenerationCannotRestoreStaleInlay() {
        myFixture.configureByText("stale-decode.md", representativeSource())
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        val runtime = DeferredRuntime()
        val decodeTasks = ArrayDeque<() -> Unit>()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
            presentationWidthProvider = { 731 },
            executeArtifactDecode = { decodeTasks.addLast(it) },
        )
        Disposer.register(testRootDisposable, controller)

        controller.applyPlan(plan(configGeneration = 1L))
        val first = runtime.rendered.single { it.request.kind.wireName == "mermaid" }
        first.callback(successWithPng(first.request))
        assertEquals(1, decodeTasks.size)

        // The superseded width can become current again; equality of widths is not ownership.
        controller.refreshMermaidPresentationWidth(1043)
        controller.refreshMermaidPresentationWidth(731)
        val current = runtime.rendered.last()
        assertTrue(first.request.requestId != current.request.requestId)

        decodeTasks.removeFirst().invoke()
        UIUtil.dispatchAllInvocationEvents()
        val stale = controller.evidenceSnapshot()
        assertEquals("old decode must not publish into the current width generation", 0, stale.decodedArtifacts)
        assertEquals(0, stale.ownedInlays)
        assertEquals(1L, stale.staleResultsRejected)

        current.callback(successWithPng(current.request))
        decodeTasks.removeFirst().invoke()
        UIUtil.dispatchAllInvocationEvents()
        assertEquals(1, controller.evidenceSnapshot().decodedArtifacts)
        assertEquals(1, controller.evidenceSnapshot().ownedInlays)
    }

    fun testRasterBudgetRejectionKeepsExactSourceAndReleasesDerivedFolds() {
        myFixture.configureByText("raster-budget-fallback.md", representativeSource())
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("Plain body") + 2)
        val original = editor.document.text
        val originalStamp = editor.document.modificationStamp
        val runtime = DeferredRuntime()
        val decodeTasks = ArrayDeque<() -> Unit>()
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { runtimeSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { decodeTasks.addLast(it) },
        )
        Disposer.register(testRootDisposable, controller)

        // Match actual PNG dimensions to the metadata. Otherwise a rejected
        // result could merely be the independent PNG/metadata mismatch guard.
        fun png(width: Int, height: Int): DerivedRendererPresentationArtifact {
            val output = ByteArrayOutputStream()
            check(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY), "png", output))
            return DerivedRendererPresentationArtifact(
                mediaType = "image/png",
                contentBase64 = Base64.getEncoder().encodeToString(output.toByteArray()),
                width = width,
                height = height,
            )
        }
        val rejected = listOf(png(2897, 2897), png(4097, 1), png(1, 4097))
        controller.applyPlan(plan(configGeneration = 1L))
        assertEquals(3, runtime.rendered.size)
        assertEquals(3, controller.evidenceSnapshot().ownedFolds)
        for ((rendered, artifact) in runtime.rendered.zip(rejected)) {
            rendered.callback(successWithPng(rendered.request).copy(presentationArtifact = artifact))
        }
        assertEquals(3, decodeTasks.size)
        while (decodeTasks.isNotEmpty()) decodeTasks.removeFirst().invoke()
        UIUtil.dispatchAllInvocationEvents()
        val evidence = controller.evidenceSnapshot()
        assertEquals(0, evidence.pendingRequests)
        assertEquals(3L, evidence.missingArtifacts)
        assertEquals(0L, evidence.rendererFailures)
        assertEquals(0, evidence.decodedArtifacts)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(0, evidence.ownedFolds)
        assertEquals(0, evidence.collapsedFolds)
        assertEquals(original, editor.document.text)
        assertEquals(originalStamp, editor.document.modificationStamp)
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

    fun testMermaidSurfacePaletteHandlesLightDarkAndIdeSyncThemes() {
        val lightOnDarkEditor = resolveMermaidSurfacePalette(
            themeSource = "LIGHT",
            editorBackground = Color(0x1E, 0x1F, 0x22),
            editorForeground = Color(0xBC, 0xBE, 0xC4),
        )
        assertEquals(Color(0xFF, 0xFF, 0xFF), lightOnDarkEditor.background)
        assertEquals(255, lightOnDarkEditor.background.alpha)
        assertTrue(lightOnDarkEditor.border.alpha > 0)

        val darkOnLightEditor = resolveMermaidSurfacePalette(
            themeSource = "DARK",
            editorBackground = Color(0xFF, 0xFF, 0xFF),
            editorForeground = Color(0x1E, 0x1E, 0x1E),
        )
        assertEquals(Color(0x11, 0x18, 0x27), darkOnLightEditor.background)
        assertEquals(255, darkOnLightEditor.background.alpha)
        assertTrue(darkOnLightEditor.border.alpha > 0)

        val ideSyncLight = resolveMermaidSurfacePalette(
            themeSource = "IDE_SYNC",
            editorBackground = Color(0xFF, 0xFF, 0xFF),
            editorForeground = Color(0x1E, 0x1E, 0x1E),
            ideBorderHex = "#d4d4d4",
        )
        assertEquals(255, ideSyncLight.background.alpha)
        assertTrue(
            "IDE_SYNC Light surface must subtly distinguish diagram card from pure-white editor",
            ideSyncLight.background != Color(0xFF, 0xFF, 0xFF),
        )
        assertEquals(Color(0xD4, 0xD4, 0xD4), ideSyncLight.border)

        val ideSyncShortHex = resolveMermaidSurfacePalette(
            themeSource = "IDE_SYNC",
            editorBackground = Color(0xFF, 0xFF, 0xFF),
            editorForeground = Color(0x1E, 0x1E, 0x1E),
            ideBorderHex = " #abc ",
        )
        assertEquals(Color(0xAA, 0xBB, 0xCC), ideSyncShortHex.border)

        val ideSyncDark = resolveMermaidSurfacePalette(
            themeSource = "IDE_SYNC",
            editorBackground = Color(0x1E, 0x1F, 0x22),
            editorForeground = Color(0xBC, 0xBE, 0xC4),
            ideBorderHex = "invalid",
        )
        assertEquals(255, ideSyncDark.background.alpha)
        assertTrue(ideSyncDark.background != Color(0x1E, 0x1F, 0x22))
        assertEquals(Color(0xBC, 0xBE, 0xC4, 36), ideSyncDark.border)
    }

    fun testMermaidInlayLayoutReservesCardChromeAndMatchesPresentationWidth() {
        val viewportInset = 12
        val chromeInset = 18
        val visibleAreaWidth = 900
        val requestedWidth = mermaidPresentationAvailableWidth(visibleAreaWidth, viewportInset, chromeInset)
        // 900 - 24 (viewport inset * 2) - 36 (chrome * 2) = 840
        assertEquals(840, requestedWidth)
        assertNull(mermaidPresentationAvailableWidth(0, viewportInset, chromeInset))

        val layout = calculateNativeDerivedInlayLayout(
            kind = NativeDerivedProjectionKind.MERMAID,
            imageWidth = 1000,
            imageHeight = 400,
            availableWidth = visibleAreaWidth - viewportInset * 2,
            lineHeight = 20,
            compactInset = 6,
            mermaidChromeInset = chromeInset,
            mermaidSizeMode = "FIT_TO_VIEWPORT",
            mermaidZoomPercent = 100,
        )
        assertEquals(840, layout.drawWidth)
        assertEquals(840 + chromeInset * 2, layout.inlayWidth)
        assertEquals(layout.drawHeight + chromeInset * 2, layout.inlayHeight)
        assertEquals(chromeInset, layout.drawXOffset)
        assertEquals(chromeInset, layout.drawYOffset)
    }

    fun testDetachedMermaidRasterUsesIntrinsicWidthWithoutViewportCollapse() {
        myFixture.configureByText("detached-mermaid.md", "```mermaid\ngraph TD\n  A --> B\n```\n")
        val editor = myFixture.editor
        editor.contentComponent.setSize(0, 0)
        assertEquals(0, editor.scrollingModel.visibleArea.width)
        assertEquals(0, editor.contentComponent.width)
        val projection = NativeDerivedProjectionPlanner.plan(plan(1L))
            .single { it.kind == NativeDerivedProjectionKind.MERMAID }
        val diagram = BufferedImage(320, 120, BufferedImage.TYPE_INT_ARGB)
        val chromeInset = mermaidChromeInset(mermaidLayoutPolicy(editor))
        val renderer = NativeRasterInlayRenderer(
            editor = editor,
            projection = projection,
            image = diagram,
            settingsProvider = { runtimeSettings() },
        )
        val inlay = editor.inlayModel.addBlockElement(
            projection.sourceRange.endOffset,
            true,
            true,
            0,
            renderer,
        )
        try {
            editor.contentComponent.setSize(0, 0)
            assertEquals(diagram.width + chromeInset * 2, renderer.calcWidthInPixels(inlay!!))
            assertEquals(diagram.height + chromeInset * 2, renderer.calcHeightInPixels(inlay))
        } finally {
            inlay?.dispose()
        }
    }

    fun testDerivedErrorInlayUsesSharedChromeAndUpdatesOnFontChange() {
        val source = representativeSource()
        myFixture.configureByText("mermaid-error-chrome.md", source)
        val editor = myFixture.editor as com.intellij.openapi.editor.impl.EditorImpl
        editor.caretModel.moveToOffset(source.indexOf("Plain body") + 2)
        val stamp = editor.document.modificationStamp
        val originalFontSize = editor.colorsScheme.editorFontSize2D
        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = FailingRuntime(),
            settingsProvider = { runtimeSettings(mermaidErrorDisplay = "INLINE_ERROR_BOX") },
            richPresentationEnabled = { true },
        )
        Disposer.register(testRootDisposable, controller)
        try {
            fun activeErrorInlay() = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                .single { it.renderer.javaClass.name.endsWith(".NativeDerivedErrorInlayRenderer") }

            editor.scrollPane.viewport.setSize(1200, 300)
            controller.applyPlan(plan(configGeneration = 1L))
            val initialInlay = activeErrorInlay()
            val initialPolicy = editorSchemeLayoutPolicy(editor)
            val initialChrome = initialPolicy.errorBannerChrome()
            val expectedText = "Mermaid: Diagram syntax error"
            val initialMetrics = editor.contentComponent.getFontMetrics(
                editor.colorsScheme.getFont(com.intellij.openapi.editor.colors.EditorFontType.PLAIN),
            )
            val initialIntrinsic = initialChrome.intrinsicWidth(initialMetrics.stringWidth(expectedText))
            assertEquals(initialIntrinsic, initialInlay.widthInPixels)
            assertEquals(initialChrome.height, initialInlay.heightInPixels)

            editor.scrollPane.viewport.setSize(120, 300)
            UIUtil.dispatchAllInvocationEvents()
            val narrowAvailable = initialPolicy.availableContentWidth(initialChrome.viewportInset) { initialIntrinsic }
            assertTrue("narrow viewport fixture must bound error banner", narrowAvailable < initialIntrinsic)
            assertEquals(narrowAvailable, activeErrorInlay().widthInPixels)

            editor.scrollPane.viewport.setSize(1200, 300)
            editor.setFontSize(originalFontSize + 10f)
            UIUtil.dispatchAllInvocationEvents()
            val enlargedChrome = editorSchemeLayoutPolicy(editor).errorBannerChrome()
            assertTrue(enlargedChrome.height > initialChrome.height)
            assertEquals(enlargedChrome.height, activeErrorInlay().heightInPixels)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
        } finally {
            editor.setFontSize(originalFontSize)
            Disposer.dispose(controller)
        }
    }

    fun testMermaidInlayPaintDrawsOpaqueCardAndPreservesCallerGraphicsHints() {
        myFixture.configureByText("mermaid-card.md", "```mermaid\ngraph TD\n  A --> B\n```\n")
        val projection = NativeDerivedProjectionPlanner.plan(plan(1L))
            .single { it.kind == NativeDerivedProjectionKind.MERMAID }
        val diagram = BufferedImage(40, 24, BufferedImage.TYPE_INT_ARGB).apply {
            val g = createGraphics()
            try {
                // Transparent background with opaque center pixel.
                g.color = Color(0x10, 0x20, 0x30, 0xFF)
                g.fillRect(10, 6, 20, 12)
            } finally {
                g.dispose()
            }
        }
        val renderer = NativeRasterInlayRenderer(
            editor = myFixture.editor,
            projection = projection,
            image = diagram,
            settingsProvider = { runtimeSettings(mermaidSizeMode = "ACTUAL_SIZE_SCROLL") },
        )
        val inlay = myFixture.editor.inlayModel.addBlockElement(0, false, true, 0, renderer)
        try {
            val width = renderer.calcWidthInPixels(inlay!!)
            val height = renderer.calcHeightInPixels(inlay)
            assertTrue(width > diagram.width)
            assertTrue(height > diagram.height)

            val canvas = BufferedImage(width + 20, height + 20, BufferedImage.TYPE_INT_ARGB)
            val graphics = canvas.createGraphics()
            try {
                graphics.setRenderingHint(
                    RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_OFF,
                )
                graphics.color = Color.RED
                val targetRegion = Rectangle(10, 10, width, height)
                renderer.paint(inlay, graphics as java.awt.Graphics, targetRegion, TextAttributes())

                // Caller Graphics2D state must remain untouched.
                assertEquals(
                    RenderingHints.VALUE_ANTIALIAS_OFF,
                    graphics.getRenderingHint(RenderingHints.KEY_ANTIALIASING),
                )
                assertEquals(Color.RED, graphics.color)

                val painted = requireNotNull(renderer.lastPaintedRasterBounds())
                assertEquals(diagram.width, painted.width)
                assertEquals(diagram.height, painted.height)
                // Card interior behind transparent corner of diagram must be opaque white (LIGHT theme).
                assertEquals(Color(0xFF, 0xFF, 0xFF).rgb, canvas.getRGB(painted.x + 1, painted.y + 1))
            } finally {
                graphics.dispose()
            }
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
        mermaidSizeMode: String = "FIT_TO_VIEWPORT",
        themeSource: String = "LIGHT",
        baseFontSizePx: Int = 16,
        ideColorScheme: Map<String, String> = mapOf("foreground" to "#112233"),
    ) = MarkFlowRuntimeSettings(
        mermaidSizeMode = mermaidSizeMode,
        mermaidZoomPercent = 100,
        themeSource = themeSource,
        mermaidErrorDisplay = mermaidErrorDisplay,
        katexDisplayDensity = "COMFORTABLE",
        mermaidSyntaxErrorMessage = "Diagram syntax error",
        fontFamily = "",
        baseFontSizePx = baseFontSizePx,
        ideColorScheme = ideColorScheme,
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
        var cancelHook: (String) -> Unit = {}
        var cancelFailure: (String) -> Throwable? = { null }
        var terminalFailure: Throwable? = null

        override fun render(request: DerivedRendererRuntimeRequest, callback: (DerivedRendererRuntimeResult) -> Unit) {
            rendered += Rendered(request, callback)
        }

        override fun cancel(requestId: String) {
            cancelled += requestId
            if (callbackOnCancel) {
                rendered.lastOrNull { it.request.requestId == requestId }?.let { renderedRequest ->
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
            }
            cancelHook(requestId)
            cancelFailure(requestId)?.let { throw it }
        }

        override fun dispose() {
            disposeCalls += 1
            terminalFailure?.let { throw it }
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
