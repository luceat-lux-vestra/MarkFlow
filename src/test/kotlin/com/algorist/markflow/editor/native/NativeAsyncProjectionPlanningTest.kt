package com.algorist.markflow.editor.native

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val ASYNC_HEADING_ONE = "# Heading One"
private const val ASYNC_HEADING_TWO = "## Heading Two"
private const val ASYNC_TAIL = "Tail paragraph."

class NativeAsyncProjectionPlanningTest : BasePlatformTestCase() {

    fun testLargeDocumentEditPlansOffEdtAndAppliesCurrentPlan() {
        val source = "$ASYNC_HEADING_ONE\n\nBody text.\n\n$ASYNC_TAIL\n"
        myFixture.configureByText("async-plan-pooled.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        editor.caretModel.moveToOffset(source.indexOf(ASYNC_TAIL) + 2)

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
            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(0, "$ASYNC_HEADING_TWO\n\n")
            }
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
        val source = "$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
        myFixture.configureByText("async-plan-rapid-edits.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        editor.caretModel.moveToOffset(source.indexOf(ASYNC_TAIL) + 2)

        val executor = ManualExecutor()
        val appliedSources = mutableListOf<String>()
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { snapshot ->
                NativeMarkdownProjectionPlanner.plan(snapshot).also {
                    synchronized(appliedSources) { appliedSources += snapshot.source }
                }
            },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncPlanExecutor = executor,
        )
        try {
            WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "## Edit 1\n\n") }
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, executor.pendingCount())

            WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "### Edit 2\n\n") }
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
        val source = "$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
        myFixture.configureByText("async-plan-dispose.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        editor.caretModel.moveToOffset(source.indexOf(ASYNC_TAIL) + 2)

        val executor = ManualExecutor()
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            richPresentationEnabled = { true },
            asyncPlanThresholdChars = 0,
            asyncPlanExecutor = executor,
        )
        WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "$ASYNC_HEADING_TWO\n\n") }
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
        val source = "$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
        myFixture.configureByText("async-plan-screen-reader.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        editor.caretModel.moveToOffset(source.indexOf(ASYNC_TAIL) + 2)

        val executor = ManualExecutor()
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            richPresentationEnabled = { !ScreenReader.isActive() },
            asyncPlanThresholdChars = 0,
            asyncPlanExecutor = executor,
        )
        try {
            WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "$ASYNC_HEADING_TWO\n\n") }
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
        val source = "$ASYNC_HEADING_ONE\n\nBody line.\n\n$ASYNC_TAIL\n"
        myFixture.configureByText("async-plan-initial-attach.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(source.indexOf(ASYNC_TAIL) + 2)

        val offEdtObserved = AtomicBoolean(false)
        val controller = NativePresentationController(
            editor = editor,
            configGeneration = { 1L },
            planner = { snapshot ->
                if (!ApplicationManager.getApplication().isDispatchThread) {
                    offEdtObserved.set(true)
                }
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
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testConfigGenerationChangeRejectsStaleOffEdtPlan() {
        val source = "$ASYNC_HEADING_ONE\n\n$ASYNC_TAIL\n"
        myFixture.configureByText("async-plan-config-gen.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        editor.caretModel.moveToOffset(source.indexOf(ASYNC_TAIL) + 2)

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
            val initialIdentity = controller.currentPlan?.identity
            WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "$ASYNC_HEADING_TWO\n\n") }
            val editedStamp = doc.modificationStamp
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, executor.pendingCount())

            currentConfig = 2L
            executor.runAllAndDispatch()

            assertTrue(
                "expected stale config-generation plan rejection",
                controller.asyncPlansRejectedStale >= 1L,
            )
            assertEquals(initialIdentity, controller.currentPlan?.identity)
            assertTrue(controller.currentPlan?.identity?.modificationStamp != editedStamp)
            assertEquals(0L, controller.asyncPlansApplied)
        } finally {
            Disposer.dispose(controller)
        }
    }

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
