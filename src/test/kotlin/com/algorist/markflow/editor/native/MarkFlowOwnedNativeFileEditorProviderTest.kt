package com.algorist.markflow.editor.native

import com.algorist.markflow.settings.MarkFlowSettingsService
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.util.concurrent.TimeUnit

class MarkFlowOwnedNativeFileEditorProviderTest : BasePlatformTestCase() {
    fun testProviderIsActiveAndPreservesCoexistencePolicy() {
        myFixture.configureByText("owned-provider.md", "# owned provider\n")
        val file = checkNotNull(myFixture.file.virtualFile)
        val provider = MarkFlowOwnedNativeFileEditorProvider()

        assertTrue(provider.accept(project, file))
        assertEquals(FileEditorPolicy.PLACE_BEFORE_DEFAULT_EDITOR, provider.policy)
        assertEquals("markflow-owned-native", provider.editorTypeId)

        myFixture.configureByText("plain.txt", "plain\n")
        assertFalse(provider.accept(project, checkNotNull(myFixture.file.virtualFile)))
    }

    fun testProjectionBridgeRequiresOwnedLifecycleRegistration() {
        val source = "# owned projection\n\nExact source stays authoritative.\n"
        myFixture.configureByText("owned-projection.md", source)
        val file = checkNotNull(myFixture.file.virtualFile)
        val generic = myFixture.editor

        assertFalse(NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(generic))
        assertNull(NativeMarkFlowProductionLifecycle.ownedController(generic))
        assertFalse(NativeProjectionE2EBridge.isAttached(generic))

        val owned = MarkFlowOwnedNativeFileEditor(project, file)
        try {
            assertNotNull(NativeMarkFlowProductionLifecycle.ownedController(owned.editor))
            assertTrue(NativeProjectionE2EBridge.isAttached(owned.editor))
            assertTrue(NativeProjectionE2EBridge.planReady(owned.editor))
            assertEquals(source, owned.editor.document.text)
        } finally {
            owned.dispose()
        }
    }

    fun testEscapingScreenReaderFailureRecoversBothRegisteredOwnersBeforePropagation() {
        val source = "# Heading\n\nplain source\n"
        myFixture.configureByText("owned-accessibility-failure.md", source)
        val file = checkNotNull(myFixture.file.virtualFile)
        val bundled = myFixture.editor
        val document = bundled.document
        val stamp = document.modificationStamp
        val originalMode = ScreenReader.isActive()
        val cancellation = ProcessCanceledException()
        var failFirstPlan = false
        var secondPlannerCalls = 0
        var first: MarkFlowOwnedNativeFileEditor? = null
        var second: MarkFlowOwnedNativeFileEditor? = null
        try {
            ScreenReader.setActive(false)
            val firstOwner = MarkFlowOwnedNativeFileEditor(project, file) { snapshot ->
                if (failFirstPlan) throw cancellation
                NativeMarkdownProjectionPlanner.plan(snapshot)
            }
            first = firstOwner
            val secondOwner = MarkFlowOwnedNativeFileEditor(project, file) { snapshot ->
                secondPlannerCalls++
                NativeMarkdownProjectionPlanner.plan(snapshot)
            }
            second = secondOwner
            val firstEditor = firstOwner.editor as EditorEx
            val secondEditor = secondOwner.editor as EditorEx
            val firstController = checkNotNull(NativeMarkFlowProductionLifecycle.ownedController(firstEditor))
            val secondController = checkNotNull(NativeMarkFlowProductionLifecycle.ownedController(secondEditor))
            val caret = source.indexOf("plain source") + 2
            firstEditor.caretModel.moveToOffset(caret)
            secondEditor.caretModel.moveToOffset(caret)
            assertSame(document, firstEditor.document)
            assertSame(document, secondEditor.document)
            assertTrue(firstEditor.foldingModel.isFoldingEnabled)
            assertTrue(secondEditor.foldingModel.isFoldingEnabled)
            assertTrue(firstController.evidenceSnapshot().headingFolds > 0)
            assertTrue(secondController.evidenceSnapshot().headingFolds > 0)
            assertEquals(2, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
            assertNull(NativeMarkFlowProductionLifecycle.ownedController(bundled))

            val originalSecondPlans = secondPlannerCalls
            failFirstPlan = true
            assertSame(cancellation, runCatching { ScreenReader.setActive(true) }.exceptionOrNull())
            // The pinned global listener dispatcher aborts on PCE. The second
            // registered editor must be raw from owned source-only recovery,
            // not a replacement planner or a swallowed cancellation.
            assertTrue(ScreenReader.isActive())
            assertEquals(originalSecondPlans, secondPlannerCalls)
            assertNull(firstController.currentPlan)
            assertNull(secondController.currentPlan)
            assertFalse(firstEditor.foldingModel.isFoldingEnabled)
            assertFalse(secondEditor.foldingModel.isFoldingEnabled)
            assertEquals(0, firstController.evidenceSnapshot().headingFolds)
            assertEquals(0, secondController.evidenceSnapshot().headingFolds)
            assertEquals(caret, firstEditor.caretModel.offset)
            assertEquals(caret, secondEditor.caretModel.offset)
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
            assertNull(NativeMarkFlowProductionLifecycle.ownedController(bundled))

            failFirstPlan = false
            firstEditor.caretModel.moveToOffset(caret + 1)
            secondEditor.caretModel.moveToOffset(caret + 1)
            awaitOwnedSourceRecovery { firstController.currentPlan != null && secondController.currentPlan != null }
            assertTrue(secondPlannerCalls > originalSecondPlans)
            assertEquals(0, firstController.evidenceSnapshot().headingFolds)
            assertEquals(0, secondController.evidenceSnapshot().headingFolds)
            assertTrue(ScreenReader.isActive())

            ScreenReader.setActive(false)
            assertTrue(firstEditor.foldingModel.isFoldingEnabled)
            assertTrue(secondEditor.foldingModel.isFoldingEnabled)
            assertTrue(firstController.evidenceSnapshot().headingFolds > 0)
            assertTrue(secondController.evidenceSnapshot().headingFolds > 0)
            // Ordinary no-failure ON retains immediate owner plans and raw visibility.
            ScreenReader.setActive(true)
            assertNotNull(firstController.currentPlan)
            assertNotNull(secondController.currentPlan)
            assertFalse(firstEditor.foldingModel.isFoldingEnabled)
            assertFalse(secondEditor.foldingModel.isFoldingEnabled)
            assertEquals(0, firstController.evidenceSnapshot().headingFolds)
            assertEquals(0, secondController.evidenceSnapshot().headingFolds)

            val beforeOffFailure = secondPlannerCalls
            failFirstPlan = true
            assertSame(cancellation, runCatching { ScreenReader.setActive(false) }.exceptionOrNull())
            assertFalse(ScreenReader.isActive())
            assertEquals(beforeOffFailure, secondPlannerCalls)
            assertNull(firstController.currentPlan)
            assertNull(secondController.currentPlan)
            assertTrue(firstEditor.foldingModel.isFoldingEnabled)
            assertTrue(secondEditor.foldingModel.isFoldingEnabled)
            assertEquals(0, firstController.evidenceSnapshot().headingFolds)
            assertEquals(0, secondController.evidenceSnapshot().headingFolds)

            failFirstPlan = false
            firstEditor.caretModel.moveToOffset(caret + 2)
            secondEditor.caretModel.moveToOffset(caret + 2)
            awaitOwnedSourceRecovery {
                firstController.evidenceSnapshot().headingFolds > 0 &&
                    secondController.evidenceSnapshot().headingFolds > 0
            }
            assertEquals(caret + 2, firstEditor.caretModel.offset)
            assertEquals(caret + 2, secondEditor.caretModel.offset)
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
            assertNull(NativeMarkFlowProductionLifecycle.ownedController(bundled))
        } finally {
            failFirstPlan = false
            second?.dispose()
            first?.dispose()
            ScreenReader.setActive(originalMode)
        }
        assertEquals(0, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
        assertEquals(0, MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics)
    }

    fun testNestedScreenReaderModeDuringPlanningRevokesObsoletePlanWithoutReentry() {
        val source = "# Heading\n\nbody text\n"
        myFixture.configureByText("nested-owned-accessibility.md", source)
        val file = checkNotNull(myFixture.file.virtualFile)
        val original = ScreenReader.isActive()
        var nestedMode = false
        var plannerDepth = 0
        var maximumPlannerDepth = 0
        var owned: MarkFlowOwnedNativeFileEditor? = null
        try {
            ScreenReader.setActive(false)
            val owner = MarkFlowOwnedNativeFileEditor(project, file) { snapshot ->
                plannerDepth++
                maximumPlannerDepth = maxOf(maximumPlannerDepth, plannerDepth)
                try {
                    if (nestedMode) {
                        nestedMode = false
                        // The newer OFF mode is synchronous during the older ON
                        // plan. It must not nest planning or leave a prior plan.
                        ScreenReader.setActive(false)
                    }
                    NativeMarkdownProjectionPlanner.plan(snapshot)
                } finally {
                    plannerDepth--
                }
            }
            owned = owner
            val editor = owner.editor as EditorEx
            val controller = checkNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor))
            val caret = source.indexOf("body text") + 2
            editor.caretModel.moveToOffset(caret)
            val stamp = editor.document.modificationStamp
            assertTrue(controller.evidenceSnapshot().headingFolds > 0)
            val appliedBeforeNested = controller.evidenceSnapshot().refreshesApplied

            nestedMode = true
            ScreenReader.setActive(true)
            assertFalse(ScreenReader.isActive())
            assertTrue(editor.foldingModel.isFoldingEnabled)
            assertNull(controller.currentPlan)
            assertEquals(0, controller.evidenceSnapshot().headingFolds)
            assertEquals("obsolete plan must never be installed", appliedBeforeNested, controller.evidenceSnapshot().refreshesApplied)
            assertEquals(1, maximumPlannerDepth)

            editor.caretModel.moveToOffset(caret + 1)
            awaitOwnedSourceRecovery { controller.evidenceSnapshot().headingFolds > 0 }
            assertTrue(controller.evidenceSnapshot().refreshesApplied > appliedBeforeNested)
            assertEquals(1, maximumPlannerDepth)
            assertEquals(caret + 1, editor.caretModel.offset)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
        } finally {
            nestedMode = false
            owned?.dispose()
            ScreenReader.setActive(original)
        }
    }

    private fun awaitOwnedSourceRecovery(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            Thread.sleep(10)
        }
        assertTrue("ordinary settled activity did not recover the registered owner", condition())
    }

    fun testOwnedEditorsShareAuthoritativeDocumentAndRegistryCleansUp() {
        myFixture.configureByText("owned.md", "# owned\n\nshared source\n")
        val file = checkNotNull(myFixture.file.virtualFile)
        val authoritative = myFixture.editor.document
        assertFalse(NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(myFixture.editor))

        assertEquals(0, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
        assertEquals(0, MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics)

        val first = MarkFlowOwnedNativeFileEditor(project, file)
        val second = MarkFlowOwnedNativeFileEditor(project, file)
        try {
            assertSame(authoritative, first.editor.document)
            assertSame(authoritative, second.editor.document)
            assertNotSame(first.editor, second.editor)
            assertNotNull(NativeMarkFlowProductionLifecycle.ownedController(first.editor))
            assertNotNull(NativeMarkFlowProductionLifecycle.ownedController(second.editor))
            assertEquals(2, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
            assertEquals(2, MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics)
            assertFalse(NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(myFixture.editor))

            val firstController = checkNotNull(NativeMarkFlowProductionLifecycle.ownedController(first.editor))
            val secondController = checkNotNull(NativeMarkFlowProductionLifecycle.ownedController(second.editor))
            val generationBefore = checkNotNull(firstController.currentPlan?.identity?.configGeneration)
            val secondBefore = checkNotNull(secondController.currentPlan?.identity?.configGeneration)
            MarkFlowSettingsService.bumpRuntimeSettingsRevision()
            NativeMarkFlowProductionLifecycle.refreshOwned()
            val generationAfter = checkNotNull(firstController.currentPlan?.identity?.configGeneration)
            assertTrue(generationAfter > generationBefore)
            assertTrue(checkNotNull(secondController.currentPlan?.identity?.configGeneration) > secondBefore)
            assertFalse(NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(myFixture.editor))

            first.setState(
                MarkFlowOwnedNativeFileEditorState(
                    caretOffset = 2,
                    selectionStart = 1,
                    selectionEnd = 2,
                    verticalScrollOffset = 0,
                )
            )
            val state = first.getState(FileEditorStateLevel.FULL) as MarkFlowOwnedNativeFileEditorState
            assertEquals(2, state.caretOffset)
            assertEquals(1, state.selectionStart)
            assertEquals(2, state.selectionEnd)
            assertEquals(2, first.editor.caretModel.offset)
            assertEquals(1, first.editor.selectionModel.selectionStart)
            assertEquals(2, first.editor.selectionModel.selectionEnd)
        } finally {
            second.dispose()
            first.dispose()
        }

        assertEquals(0, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
        assertEquals(0, MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics)
    }
}
