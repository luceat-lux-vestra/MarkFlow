package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

private const val ASYNC_HEADING_ONE = "# Heading One"
private const val ASYNC_HEADING_TWO = "## Heading Two"
private const val ASYNC_HEADING_THREE = "### Heading Three"
private const val ASYNC_HEADING_FOUR = "#### Heading Four"
private const val ASYNC_EDIT_TWO_PREFIX = "$ASYNC_HEADING_TWO\n\n"
private const val ASYNC_TAIL = "Tail paragraph."
private const val BASE_ASYNC_SOURCE = "$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
private const val CONCEALED_SOURCE = "**concealed bold**\n\n$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
private const val DERIVED_CARRY_SOURCE = "$$\nx + y\n$$\n\n$ASYNC_TAIL\n"
private const val SYNTHETIC_PLANNER_ERROR = "synthetic async planner failure"
private const val SYNTHETIC_DEGRADED_CLASS = "SyntheticDegraded"
private const val SYNTHETIC_REJECTED_ERROR = "synthetic executor rejection"
private const val PNG_MEDIA_TYPE = "image/png"
private const val PNG_FORMAT = "png"

class NativeAsyncProjectionPlanningTest : BasePlatformTestCase() {

    fun testLargeDocumentEditPlansOffEdtAndAppliesCurrentPlan() {
        val (editor, doc) = configureAsyncEditor("async-plan-pooled.md", BASE_ASYNC_SOURCE)
        val offEdtObserved = AtomicBoolean(false)
        val plannerCalls = AtomicInteger(0)
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { snapshot ->
                if (plannerCalls.incrementAndGet() >= 2 && !ApplicationManager.getApplication().isDispatchThread) {
                    offEdtObserved.set(true)
                }
                NativeMarkdownProjectionPlanner.plan(snapshot)
            },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
        )
        try {
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            val expectedText = doc.text
            val expectedStamp = doc.modificationStamp
            awaitCondition { controller.asyncPlansApplied >= 1L }

            assertTrue("expected planner to run off EDT on edit", offEdtObserved.get())
            assertEquals(ProjectionPlanStatus.READY, controller.evidenceSnapshot().planStatus)
            assertEquals(2, controller.evidenceSnapshot().headingFolds)
            assertEquals(expectedText, doc.text)
            assertEquals(expectedStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testRapidEditBurstCancelsStaleOffEdtPlanWithoutApplyingObsoleteGeneration() {
        val (editor, doc) = configureAsyncEditor("async-plan-rapid-edits.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        val controller = createManualController(editor, executor)
        try {
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, executor.pendingCount())

            insertAtStart(doc, "### Edit 2\n\n")
            UIUtil.dispatchAllInvocationEvents()
            val expectedFinalSource = doc.text
            val expectedFinalStamp = doc.modificationStamp

            executor.runAllAndDispatch()
            assertEquals(1L, controller.asyncPlansApplied)
            assertEquals(expectedFinalSource, controller.currentPlan?.identity?.source)
            assertEquals(expectedFinalStamp, controller.currentPlan?.identity?.modificationStamp)
            assertEquals(3, controller.evidenceSnapshot().headingFolds)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testDisposeWhileOffEdtPlanInFlightDropsResultCleanly() {
        val (editor, doc) = configureAsyncEditor("async-plan-dispose.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        val controller = createManualController(editor, executor)
        insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
        UIUtil.dispatchAllInvocationEvents()
        assertEquals(1, executor.pendingCount())

        Disposer.dispose(controller)
        executor.runAllAndDispatch()

        assertEquals(0L, controller.asyncPlansApplied)
        assertEquals(0, editor.foldingModel.allFoldRegions.size)
        assertEquals(0, editor.inlayModel.getBlockElementsInRange(0, doc.textLength).size)
    }

    fun testScreenReaderOnDuringOffEdtPlanRejectsStaleRichPlanAndKeepsSource() {
        val initial = ScreenReader.isActive()
        ScreenReader.setActive(false)
        val (editor, doc) = configureAsyncEditor("async-plan-screen-reader.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            richPresentationEnabled = { !ScreenReader.isActive() },
            asyncPlanThresholdChars = 0,
            asyncPlanExecutor = executor,
        )
        try {
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, executor.pendingCount())

            ScreenReader.setActive(true)
            UIUtil.dispatchAllInvocationEvents()
            executor.runAllAndDispatch()

            val evidence = controller.evidenceSnapshot()
            assertEquals(0, evidence.headingFolds)
            assertEquals(0, evidence.ownedFolds)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
        } finally {
            Disposer.dispose(controller)
            ScreenReader.setActive(initial)
        }
    }

    fun testAsyncInitialAttachPlansLargeDocumentOffEdtWhenEnabled() {
        val (editor, doc) = configureAsyncEditor("async-plan-initial-attach.md", BASE_ASYNC_SOURCE)
        val initialStamp = doc.modificationStamp
        val offEdtObserved = AtomicBoolean(false)
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { snapshot ->
                if (!ApplicationManager.getApplication().isDispatchThread) offEdtObserved.set(true)
                NativeMarkdownProjectionPlanner.plan(snapshot)
            },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncInitialAttach = true,
        )
        try {
            awaitCondition { controller.asyncPlansApplied >= 1L }
            assertTrue("expected initial attach planner to run off EDT", offEdtObserved.get())
            assertEquals(ProjectionPlanStatus.READY, controller.evidenceSnapshot().planStatus)
            assertTrue(controller.evidenceSnapshot().headingFolds > 0)
            assertEquals(BASE_ASYNC_SOURCE, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testConfigGenerationChangeRejectsStalePlanAndReschedulesCurrentConfig() {
        val (editor, doc) = configureAsyncEditor("async-plan-config-gen.md", BASE_ASYNC_SOURCE)
        var currentConfig = 1L
        val executor = ManualExecutor()
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { currentConfig },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncPlanExecutor = executor,
        )
        try {
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, executor.pendingCount())

            currentConfig = 2L
            executor.runAllAndDispatch()

            assertTrue("expected stale config rejection", controller.asyncPlansRejectedStale >= 1L)
            assertEquals(1L, controller.asyncPlansApplied)
            assertEquals(2L, controller.currentPlan?.identity?.configGeneration)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testEditInsideConcealedRegionRevokesStalePresentationWhileAsyncPlanIsPending() {
        val (editor, doc) = configureAsyncEditor("async-plan-concealed-edit.md", CONCEALED_SOURCE)
        val executor = ManualExecutor()
        val controller = createManualController(editor, executor)
        try {
            assertEquals(1, controller.evidenceSnapshot().headingFolds)
            val headingOffset = CONCEALED_SOURCE.indexOf("Heading One")
            WriteCommandAction.runWriteCommandAction(project) { doc.insertString(headingOffset, "Updated ") }
            UIUtil.dispatchAllInvocationEvents()

            assertEquals(1, executor.pendingCount())
            assertNull(controller.currentPlan)
            assertEquals(0, controller.evidenceSnapshot().headingFolds)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)

            executor.runAllAndDispatch()
            assertEquals(1L, controller.asyncPlansApplied)
            assertEquals(1, controller.evidenceSnapshot().headingFolds)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testAsyncPlannerFailureOnEditDegradesToSourceFallbackWithoutStrandingStaleFolds() {
        val (editor, doc) = configureAsyncEditor("async-plan-edit-failure.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        val calls = AtomicInteger(0)
        val controller = createManualController(editor, executor) { snapshot ->
            if (calls.incrementAndGet() >= 2) throw IllegalStateException(SYNTHETIC_PLANNER_ERROR)
            NativeMarkdownProjectionPlanner.plan(snapshot)
        }
        try {
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            val expectedText = doc.text
            val expectedStamp = doc.modificationStamp
            UIUtil.dispatchAllInvocationEvents()
            executor.runAllAndDispatch()

            assertEquals(0L, controller.asyncPlansApplied)
            assertNull(controller.currentPlan)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
            assertEquals(expectedText, doc.text)
            assertEquals(expectedStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testAsyncInitialAttachFailureInvokesCleanupCallbackAndRetiresPartialPresentation() {
        val (editor, doc) = configureAsyncEditor("async-plan-initial-failure.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        var capturedController: NativePresentationController? = null
        var capturedFailure: Throwable? = null
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { throw IllegalStateException(SYNTHETIC_PLANNER_ERROR) },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncInitialAttach = true,
            asyncPlanExecutor = executor,
            onAsyncInitialAttachFailure = { failed, failure ->
                capturedController = failed
                capturedFailure = failure
                failed.disposeAndRetireTree()
            },
        )
        try {
            assertEquals(1, executor.pendingCount())
            executor.runAllAndDispatch()

            assertSame(controller, capturedController)
            assertTrue(capturedFailure is IllegalStateException)
            assertEquals(SYNTHETIC_PLANNER_ERROR, capturedFailure?.message)
            assertEquals(0L, controller.asyncPlansApplied)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
            assertEquals(0, editor.inlayModel.getBlockElementsInRange(0, doc.textLength).size)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testDegradedAsyncPlanDoesNotIncrementAsyncPlansApplied() {
        val (editor, doc) = configureAsyncEditor("async-plan-degraded.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        val calls = AtomicInteger(0)
        val controller = createManualController(editor, executor) { snapshot ->
            if (calls.incrementAndGet() >= 2) {
                NativeProjectionPlan(
                    identity = snapshot.identity,
                    projections = emptyList(),
                    status = ProjectionPlanStatus.DEGRADED_TO_SOURCE,
                    failureClass = SYNTHETIC_DEGRADED_CLASS,
                )
            } else {
                NativeMarkdownProjectionPlanner.plan(snapshot)
            }
        }
        try {
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            UIUtil.dispatchAllInvocationEvents()
            executor.runAllAndDispatch()

            assertEquals(0L, controller.asyncPlansApplied)
            assertEquals(ProjectionPlanStatus.DEGRADED_TO_SOURCE, controller.currentPlan?.status)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testSingleFlightCoalescingBoundsConcurrentOffEdtPlanningPerEditor() {
        val (editor, doc) = configureAsyncEditor("async-plan-single-flight.md", BASE_ASYNC_SOURCE)
        val executor = Executors.newFixedThreadPool(2)
        val firstEditEntered = CountDownLatch(1)
        val releaseFirstEdit = CountDownLatch(1)
        val activePlanners = AtomicInteger(0)
        val maxConcurrentPlanners = AtomicInteger(0)
        val observedHeadings = CopyOnWriteArrayList<Int>()
        val controller = createManualController(editor, executor) { snapshot ->
            val current = activePlanners.incrementAndGet()
            maxConcurrentPlanners.accumulateAndGet(current, ::maxOf)
            try {
                val source = snapshot.identity.source
                val headingCount = source.lineSequence().count { it.startsWith('#') }
                if (headingCount >= 2) {
                    observedHeadings.add(headingCount)
                    if (headingCount == 2) {
                        firstEditEntered.countDown()
                        assertTrue(releaseFirstEdit.await(5, TimeUnit.SECONDS))
                    }
                }
                NativeMarkdownProjectionPlanner.plan(snapshot)
            } finally {
                activePlanners.decrementAndGet()
            }
        }
        try {
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            awaitCondition { firstEditEntered.count == 0L }

            insertAtStart(doc, "$ASYNC_HEADING_THREE\n\n")
            insertAtStart(doc, "$ASYNC_HEADING_FOUR\n\n")
            UIUtil.dispatchAllInvocationEvents()
            releaseFirstEdit.countDown()

            awaitCondition { controller.asyncPlansApplied >= 1L && controller.currentPlan?.identity?.source == doc.text }
            assertEquals("at most one planner should execute per editor at a time", 1, maxConcurrentPlanners.get())
            assertFalse("superseded intermediate edit should not run planner", 3 in observedHeadings)
            assertTrue("latest edit should execute planner", 4 in observedHeadings)
            assertEquals(4, controller.evidenceSnapshot().headingFolds)
        } finally {
            releaseFirstEdit.countDown()
            Disposer.dispose(controller)
            executor.shutdownNow()
        }
    }

    fun testPlannerCancellationIsIgnoredWithoutDisposingOrInvokingInitialAttachFailure() {
        val (editor, doc) = configureAsyncEditor("async-plan-cancellation.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        val failOnPlan = AtomicBoolean(true)
        val initialFailureCallbackInvoked = AtomicBoolean(false)
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { snapshot ->
                if (failOnPlan.get()) throw ProcessCanceledException()
                NativeMarkdownProjectionPlanner.plan(snapshot)
            },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncInitialAttach = true,
            asyncPlanExecutor = executor,
            onAsyncInitialAttachFailure = { _, _ -> initialFailureCallbackInvoked.set(true) },
        )
        try {
            assertEquals(1, executor.pendingCount())
            executor.runAllAndDispatch()

            assertFalse("cancellation must not invoke initial-attach failure callback", initialFailureCallbackInvoked.get())
            assertTrue("cancellation should increment stale/rejected counter", controller.asyncPlansRejectedStale >= 1L)
            assertEquals(0L, controller.asyncPlansApplied)

            failOnPlan.set(false)
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            UIUtil.dispatchAllInvocationEvents()
            executor.runAllAndDispatch()

            assertEquals(1L, controller.asyncPlansApplied)
            assertEquals(2, controller.evidenceSnapshot().headingFolds)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testRejectedAsyncExecutorRoutesThroughFailureHandler() {
        val (editor, doc) = configureAsyncEditor("async-plan-rejected.md", BASE_ASYNC_SOURCE)
        val rejectingExecutor = Executor { throw RejectedExecutionException(SYNTHETIC_REJECTED_ERROR) }
        val controller = createManualController(editor, rejectingExecutor)
        try {
            assertEquals(1, controller.evidenceSnapshot().headingFolds)
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            val expectedText = doc.text
            val expectedStamp = doc.modificationStamp
            UIUtil.dispatchAllInvocationEvents()

            assertNull(controller.currentPlan)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
            assertEquals(1L, controller.evidenceSnapshot().sourceFallbacks)
            assertEquals(expectedText, doc.text)
            assertEquals(expectedStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testAsyncInitialAttachFailureWithoutCallbackRetiresController() {
        val (editor, doc) = configureAsyncEditor("async-plan-initial-failure-no-cb.md", BASE_ASYNC_SOURCE)
        val executor = ManualExecutor()
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { throw IllegalStateException(SYNTHETIC_PLANNER_ERROR) },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncInitialAttach = true,
            asyncPlanExecutor = executor,
            onAsyncInitialAttachFailure = null,
        )
        try {
            assertEquals(1, executor.pendingCount())
            executor.runAllAndDispatch()

            assertEquals(0L, controller.asyncPlansApplied)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
            assertEquals(0, editor.inlayModel.getBlockElementsInRange(0, doc.textLength).size)
            val submittedBefore = controller.asyncPlansSubmitted
            insertAtStart(doc, ASYNC_EDIT_TWO_PREFIX)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals("retired controller must stop responding to edits", submittedBefore, controller.asyncPlansSubmitted)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testAsyncEditPreservesCarriedDerivedArtifactWithoutRerendering() {
        val (editor, doc) = configureAsyncEditor("async-plan-carry-derived.md", DERIVED_CARRY_SOURCE)
        val executor = ManualExecutor()
        val runtime = CountingImmediatePngRuntime()
        val derived = NativeDerivedPresentationController(
            editor = editor,
            runtime = runtime,
            settingsProvider = { stubAsyncSettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
        )
        val failNextPlan = AtomicBoolean(false)
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { snapshot ->
                if (failNextPlan.get()) throw IllegalStateException(SYNTHETIC_PLANNER_ERROR)
                NativeMarkdownProjectionPlanner.plan(snapshot)
            },
            derivedPresentation = derived,
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncPlanExecutor = executor,
        )
        try {
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, runtime.renderCalls.get())
            assertEquals(1, derived.evidenceSnapshot().ownedInlays)

            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(doc.textLength, "Extra tail.\n")
            }
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, executor.pendingCount())
            assertEquals(0, derived.evidenceSnapshot().ownedInlays)
            assertTrue("folds must be expanded while async plan is pending", editor.foldingModel.allFoldRegions.all { it.isExpanded })

            executor.runAllAndDispatch()
            assertEquals(1L, controller.asyncPlansApplied)
            assertEquals(1, derived.evidenceSnapshot().lastPlanCarriedArtifacts)
            assertEquals(1, derived.evidenceSnapshot().ownedInlays)
            assertEquals(1, runtime.renderCalls.get())

            failNextPlan.set(true)
            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(doc.textLength, "Second tail.\n")
            }
            UIUtil.dispatchAllInvocationEvents()
            executor.runAllAndDispatch()

            assertNull(controller.currentPlan)
            assertEquals(0, derived.evidenceSnapshot().decodedArtifacts)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
        } finally {
            Disposer.dispose(controller)
        }
    }

    private fun stubAsyncSettings() = MarkFlowRuntimeSettings(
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

    private class CountingImmediatePngRuntime : DerivedRendererRuntime {
        val renderCalls = AtomicInteger(0)

        override fun render(
            request: DerivedRendererRuntimeRequest,
            callback: (DerivedRendererRuntimeResult) -> Unit,
        ) {
            renderCalls.incrementAndGet()
            val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
            val bytes = ByteArrayOutputStream().also { ImageIO.write(image, PNG_FORMAT, it) }.toByteArray()
            callback(
                DerivedRendererRuntimeResult(
                    requestId = request.requestId,
                    kind = request.kind.wireName,
                    status = "success",
                    identity = request.identity,
                    presentationArtifact = DerivedRendererPresentationArtifact(
                        mediaType = PNG_MEDIA_TYPE,
                        contentBase64 = Base64.getEncoder().encodeToString(bytes),
                        width = 4,
                        height = 4,
                    ),
                ),
            )
        }

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }

    private fun configureAsyncEditor(fileName: String, source: String): Pair<Editor, Document> {
        myFixture.configureByText(fileName, source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(source.indexOf(ASYNC_TAIL) + 2)
        return editor to editor.document
    }

    private fun insertAtStart(doc: Document, text: String) {
        WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, text) }
    }

    private fun createManualController(
        editor: Editor,
        executor: Executor,
        planner: (ProjectionSnapshot) -> NativeProjectionPlan = NativeMarkdownProjectionPlanner::plan,
    ) = NativePresentationController(
        editor = editor,
        configGeneration = { 1L },
        planner = planner,
        richPresentationEnabled = { true },
        asyncPlanThresholdChars = 0,
        asyncPlanExecutor = executor,
    )

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            if (condition()) return
            Thread.sleep(10L)
        }
        fail("Timed out waiting for async projection condition after ${timeoutMs}ms")
    }

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            synchronized(tasks) { tasks.addLast(command) }
        }

        fun pendingCount(): Int = synchronized(tasks) { tasks.size }

        fun runAllAndDispatch() {
            while (true) {
                val next = synchronized(tasks) { tasks.removeFirstOrNull() } ?: break
                next.run()
                UIUtil.dispatchAllInvocationEvents()
            }
            UIUtil.dispatchAllInvocationEvents()
        }
    }
}
