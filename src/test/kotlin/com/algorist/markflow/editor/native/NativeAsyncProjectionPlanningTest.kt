package com.algorist.markflow.editor.native

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val ASYNC_HEADING_ONE = "# Heading One"
private const val ASYNC_HEADING_TWO = "## Heading Two"
private const val ASYNC_EDIT_TWO_PREFIX = "$ASYNC_HEADING_TWO\n\n"
private const val ASYNC_TAIL = "Tail paragraph."
private const val BASE_ASYNC_SOURCE = "$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
private const val CONCEALED_SOURCE = "**concealed bold**\n\n$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
private const val SYNTHETIC_PLANNER_ERROR = "synthetic async planner failure"
private const val SYNTHETIC_DEGRADED_CLASS = "SyntheticDegraded"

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
