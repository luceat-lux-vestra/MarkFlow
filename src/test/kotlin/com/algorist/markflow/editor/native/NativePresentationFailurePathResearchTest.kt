package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.accessibility.ScreenReader

/**
 * Research-only observations of the exact V14 parent. SUCCESS here means that
 * the hypothesized old defect was actually observed, not product qualification.
 */
class NativePresentationFailurePathResearchTest : BasePlatformTestCase() {
    fun testObserveConstructorCleanupCancellationIdentityLoss() {
        myFixture.configureByText("research-constructor-failure.md", "# Heading\n\nplain\n")
        val editor = myFixture.editor
        val source = editor.document.text
        val stamp = editor.document.modificationStamp
        val caret = editor.caretModel.offset
        val previousMode = ScreenReader.isActive()
        val lifetime = Disposer.newDisposable("research constructor lifetime")
        Disposer.register(testRootDisposable, lifetime)
        var notifications = 0
        var enabled = true
        var restorationCalls = 0
        var plannerCalls = 0
        val planningFailure = IllegalStateException("research ordinary construction failure")
        val cancellation = ProcessCanceledException()
        val lease = OwnedScreenReaderFoldingLease(
            readEnabled = { enabled },
            writeEnabled = { enabled = it },
            refreshGeometry = {
                if (enabled) {
                    restorationCalls++
                    throw cancellation
                }
            },
        )
        try {
            ScreenReader.setActive(true)
            ScreenReader.addPropertyChangeListener(ScreenReader.SCREEN_READER_ACTIVE_PROPERTY, lifetime) {
                notifications++
            }
            var actual: Throwable? = null
            // Scope the official test logger interception to this one deliberately
            // injected expected error. Require exactly one logged Throwable, then
            // verify the wrapper's exact cause. Any unrelated error fails this test.
            val logged = LoggedErrorProcessor.executeAndReturnLoggedError {
                actual = runCatching {
                    NativePresentationController(
                        editor = editor,
                        planner = {
                            plannerCalls++
                            throw planningFailure
                        },
                        screenReaderListenerLifetime = lifetime,
                        screenReaderFoldingLease = lease,
                    )
                }.exceptionOrNull()
            }
            assertEquals("CE must not be thrown from a dispose() implementation", logged.message)
            assertSame(cancellation, logged.cause)
            assertSame("old constructor did not preserve original cleanup cancellation", planningFailure, actual)
            assertEquals(1, plannerCalls)
            assertEquals(1, restorationCalls)
            assertFalse("restore failure must roll back raw visibility", enabled)
            assertTrue(lease.sourceVisibilityRequired)
            assertTrue(lease.restorationDeferred)
            ScreenReader.setActive(false)
            ScreenReader.setActive(true)
            assertEquals("disposed lifetime must not receive later mode events", 0, notifications)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(caret, editor.caretModel.offset)
            println("RESEARCH_736_DISPOSER_RED=true plannerIdentity=true cleanupCancellationLoggedExact=true lifetimeRetired=true sourceExact=true")
        } finally {
            ScreenReader.setActive(previousMode)
        }
    }

    fun testObserveInterruptedOwnedFoldRemovalOrphansExactRegion() {
        val source = "Text before [^one] after.\n\n[^one]: Definition.\n\nForeign body line.\n\nTail\n"
        myFixture.configureByText("research-fold-owner-failure.md", source)
        val editor = myFixture.editor
        val model = editor.foldingModel as FoldingModelEx
        assertTrue("initial actual folding policy must be enabled", model.isFoldingEnabled)
        val caret = source.indexOf("Tail") + 1
        editor.caretModel.moveToOffset(caret)
        editor.selectionModel.removeSelection()
        val stamp = editor.document.modificationStamp
        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 0L))
        val controller = NativeFootnotePresentationController(editor)
        val lease = checkNotNull(OwnedScreenReaderFoldingLease.forOwnedEditor(editor))
        val listenerLifetime = Disposer.newDisposable("research one-shot fold failure")
        Disposer.register(testRootDisposable, listenerLifetime)
        var listenerDisposed = false
        var foreign: FoldRegion? = null
        var ownedBefore: List<FoldRegion> = emptyList()
        try {
            val foreignStart = source.indexOf("Foreign body")
            val foreignEnd = foreignStart + "Foreign body".length
            model.runBatchFoldingOperationDoNotCollapseCaret {
                foreign = model.addFoldRegion(foreignStart, foreignEnd, "foreign witness")
                checkNotNull(foreign).isExpanded = false
            }
            val foreignRegion = checkNotNull(foreign)
            assertTrue(foreignRegion.isValid && !foreignRegion.isExpanded)
            val prior = model.allFoldRegions.toList()
            controller.applyPlan(plan, true)
            // Exact new references owned by this controller, not all editor folds.
            ownedBefore = model.allFoldRegions.filter { candidate -> prior.none { it === candidate } }
            assertEquals(2, ownedBefore.size)
            assertEquals(2, controller.evidenceSnapshot().ownedFolds)
            assertTrue(ownedBefore.all { it.isValid && !it.isExpanded })
            val originalRanges = ownedBefore.map { it.startOffset to it.endOffset }

            lease.reconcile(true)
            assertFalse(model.isFoldingEnabled)
            assertTrue(lease.sourceVisibilityRequired)
            assertTrue(ownedBefore.all { it.isValid && !it.isExpanded })

            var observed: IllegalStateException? = null
            model.addListener(object : FoldingListener {
                override fun onFoldProcessingStart() {
                    if (observed != null) return
                    val failure = IllegalStateException("research one-shot fold removal interruption")
                    observed = failure
                    throw failure
                }
            }, listenerLifetime)
            val actual = runCatching { controller.revokeForSource() }.exceptionOrNull()
            val thrown = checkNotNull(observed)
            assertSame(thrown, actual)
            assertTrue(
                "listener must interrupt the actual platform removal, not unrelated activity",
                thrown.stackTrace.any {
                    it.className == "com.intellij.openapi.editor.impl.FoldingModelImpl" && it.methodName == "removeFoldRegion"
                },
            )
            assertTrue(ownedBefore.all { it.isValid && !it.isExpanded })
            assertEquals("first map entry lost before successful removal", 1, controller.evidenceSnapshot().ownedFolds)
            assertEquals(originalRanges, ownedBefore.map { it.startOffset to it.endOffset })

            Disposer.dispose(listenerLifetime)
            listenerDisposed = true
            controller.revokeForSource() // Ordinary retry after the scoped one-shot failure.
            assertEquals(0, controller.evidenceSnapshot().ownedFolds)
            val orphan = ownedBefore.single { it.isValid }
            assertFalse(orphan.isExpanded)
            assertSame(orphan, model.getFoldRegion(orphan.startOffset, orphan.endOffset))
            assertTrue(originalRanges.contains(orphan.startOffset to orphan.endOffset))
            assertEquals(0, controller.evidenceSnapshot().ownedInlays)

            lease.reconcile(false)
            assertTrue("ordinary caret outside all folds should restore prior enabled policy", model.isFoldingEnabled)
            assertFalse(lease.sourceVisibilityRequired)
            assertTrue("lost owned fold conceals source after OFF", model.isOffsetCollapsed(orphan.startOffset + 1))
            assertTrue(foreignRegion.isValid && !foreignRegion.isExpanded)
            assertSame(foreignRegion, model.getFoldRegion(foreignStart, foreignEnd))
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(caret, editor.caretModel.offset)
            assertFalse(editor.selectionModel.hasSelection())
            println("RESEARCH_736_FOLD_ORPHAN_RED=true removalCallbackExact=true retryOwnershipCount=0 originalOrphanValidCollapsed=true offConcealed=true foreignIdentity=true sourceExact=true")
        } finally {
            try {
                if (!listenerDisposed) Disposer.dispose(listenerLifetime)
            } finally {
                try {
                    lease.close()
                } finally {
                    try {
                        controller.dispose()
                    } finally {
                        // Remove only exact test-generated references, never other IDE folds.
                        model.runBatchFoldingOperationDoNotCollapseCaret {
                            (ownedBefore + listOfNotNull(foreign)).forEach { region ->
                                if (region.isValid && model.getFoldRegion(region.startOffset, region.endOffset) === region) {
                                    model.removeFoldRegion(region)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
