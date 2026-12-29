package com.algorist.markflow.editor.native

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.accessibility.ScreenReader

/** Actual pinned editor regression cases matching the independently reproduced V14 failures. */
class NativePresentationFailureRecoveryTest : BasePlatformTestCase() {
    fun testConstructorCleanupPreservesExactCancellationAndRetiresListenerTree() =
        verifyConstructorCleanupFailure(ProcessCanceledException())

    fun testConstructorCleanupPreservesExactFatalAndRetiresListenerTree() =
        verifyConstructorCleanupFailure(AssertionError("expected cleanup fatal"))

    private fun verifyConstructorCleanupFailure(cleanupFailure: Throwable) {
        myFixture.configureByText("construction-cleanup-recovery.md", "# Heading\n\nplain\n")
        val editor = myFixture.editor
        val source = editor.document.text
        val stamp = editor.document.modificationStamp
        val caret = editor.caretModel.offset
        val previousMode = ScreenReader.isActive()
        val lifetime = Disposer.newDisposable("construction cleanup lifetime")
        Disposer.register(testRootDisposable, lifetime)
        var notifications = 0
        var enabled = true
        var restorationCalls = 0
        var plannerCalls = 0
        val planningFailure = IllegalStateException("ordinary construction failure")
        val lease = OwnedScreenReaderFoldingLease(
            readEnabled = { enabled },
            writeEnabled = { enabled = it },
            refreshGeometry = {
                if (enabled) {
                    restorationCalls++
                    throw cleanupFailure
                }
            },
        )
        try {
            ScreenReader.setActive(true)
            ScreenReader.addPropertyChangeListener(ScreenReader.SCREEN_READER_ACTIVE_PROPERTY, lifetime) {
                notifications++
            }
            // No logger interception: the platform must never see an owner
            // cancellation/fatal disposal callback after its direct retirement.
            val actual = runCatching {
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
            assertSame("cleanup critical identity must reach the caller", cleanupFailure, actual)
            assertTrue(cleanupFailure.suppressed.any { it === planningFailure })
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
            WriteCommandAction.runWriteCommandAction(project) {
                editor.document.insertString(editor.document.textLength, "after failed construction\n")
            }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals("registered document listener must also be retired", 1, plannerCalls)
        } finally {
            ScreenReader.setActive(previousMode)
        }
    }

    fun testInterruptedFootnoteRemovalRetainsExactOwnedRegionUntilRetry() {
        val source = "Text before [^one] after.\n\n[^one]: Definition.\n\nForeign body line.\n\nTail\n"
        myFixture.configureByText("fold-owner-recovery.md", source)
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
        val listenerLifetime = Disposer.newDisposable("one-shot fold failure")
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
                    val failure = IllegalStateException("one-shot fold removal interruption")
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
            val retained = ownedBefore.filter { it.isValid }
            assertTrue("the interrupted exact fold must still be tracked", retained.isNotEmpty())
            assertTrue(retained.all { !it.isExpanded && model.getFoldRegion(it.startOffset, it.endOffset) === it })
            assertEquals(retained.size, controller.evidenceSnapshot().ownedFolds)
            assertTrue(retained.all { (it.startOffset to it.endOffset) in originalRanges })

            Disposer.dispose(listenerLifetime)
            listenerDisposed = true
            controller.revokeForSource() // Ordinary retry after the scoped one-shot failure.
            assertEquals(0, controller.evidenceSnapshot().ownedFolds)
            assertTrue("the old exact fold objects may not survive their successful retry", ownedBefore.none { it.isValid })
            assertEquals(0, controller.evidenceSnapshot().ownedInlays)

            lease.reconcile(false)
            assertTrue("ordinary caret outside all folds should restore prior enabled policy", model.isFoldingEnabled)
            assertFalse(lease.sourceVisibilityRequired)
            assertTrue("no old owned interval may conceal raw source after OFF",
                originalRanges.none { (start, _) -> model.isOffsetCollapsed(start + 1) })
            assertTrue(foreignRegion.isValid && !foreignRegion.isExpanded)
            assertSame(foreignRegion, model.getFoldRegion(foreignStart, foreignEnd))
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(caret, editor.caretModel.offset)
            assertFalse(editor.selectionModel.hasSelection())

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

    fun testPersistentOwnedFoldFailureRetainsRawVisibilityUntilOrdinaryOffRetry() =
        verifyPersistentOwnedFoldFailure(nestedOffDuringAcquire = false)

    fun testNestedOffDuringAcquireCannotRestoreBeforePersistentOwnedCleanup() =
        verifyPersistentOwnedFoldFailure(nestedOffDuringAcquire = true)

    private class PersistentFoldLeaseHarness(
        val editor: EditorEx,
        val model: FoldingModelEx,
        val nestedOffDuringAcquire: Boolean,
    ) {
        var injectNestedOff = false
        var nestedOffDelivered = false
        val foldingWrites = mutableListOf<Boolean>()
        val lease: OwnedScreenReaderFoldingLease = createLease()

        private fun createLease(): OwnedScreenReaderFoldingLease {
            if (!nestedOffDuringAcquire) {
                return checkNotNull(OwnedScreenReaderFoldingLease.forOwnedEditor(editor))
            }
            // The actual pinned editor model and maintained geometry operations.
            // Only the synchronous global OFF notification is deliberately injected.
            return OwnedScreenReaderFoldingLease(
                readEnabled = { model.isFoldingEnabled },
                writeEnabled = { enabled ->
                    model.setFoldingEnabled(enabled)
                    foldingWrites += enabled
                },
                refreshGeometry = {
                    model.rebuild()
                    editor.reinitSettings()
                    editor.repaint(0, editor.document.textLength)
                    editor.contentComponent.revalidate()
                    editor.component.revalidate()
                    if (injectNestedOff && !model.isFoldingEnabled) {
                        injectNestedOff = false
                        nestedOffDelivered = true
                        ScreenReader.setActive(false)
                    }
                },
                captureRestoreConflict = {
                    check(model.isFoldingEnabled)
                    val captured = model.allFoldRegions.toList()
                    val conflict: () -> Boolean = {
                        captured.any { region ->
                            region.isValid && !region.isExpanded &&
                                model.getFoldRegion(region.startOffset, region.endOffset) === region &&
                                editor.caretModel.allCarets.any { c ->
                                    blocksSafeFoldingRestoration(
                                        region.startOffset, region.endOffset, c.offset, c.selectionStart, c.selectionEnd,
                                    )
                                }
                        }
                    }
                    conflict
                },
            )
        }
    }

    private fun installForeignFold(model: FoldingModelEx, source: String): Triple<FoldRegion, Int, Int> {
        val foreignStart = source.indexOf("Foreign body")
        val foreignEnd = foreignStart + "Foreign body".length
        var foreign: FoldRegion? = null
        model.runBatchFoldingOperationDoNotCollapseCaret {
            foreign = model.addFoldRegion(foreignStart, foreignEnd, "foreign witness")
            checkNotNull(foreign).isExpanded = false
        }
        return Triple(checkNotNull(foreign), foreignStart, foreignEnd)
    }

    private fun assertPersistentCleanupIncomplete(
        controller: NativePresentationController,
        model: FoldingModelEx,
        retained: List<FoldRegion>,
        source: String,
        stamp: Long,
        caret: Int,
        editor: EditorEx,
    ) {
        val incomplete = controller.evidenceSnapshot()
        assertEquals("ordinary highlighters must retire despite fold failure", 0, incomplete.ownedHighlighters)
        assertEquals(0, incomplete.headingInlays)
        assertEquals(0, incomplete.blockQuoteInlays)
        assertEquals(0, incomplete.fencedCodeInlays)
        assertEquals(0, incomplete.indentedCodeInlays)
        assertEquals(0, incomplete.listInlays)
        assertEquals(0, incomplete.footnoteInlays)
        assertEquals(0, incomplete.footnoteHighlighters)
        assertEquals(0, controller.tableEvidenceSnapshot().ownedInlays)
        val stillRetained = retained.filter { it.isValid }
        assertTrue("persistent interruption must leave an actual owned reference to retry", stillRetained.isNotEmpty())
        assertTrue(stillRetained.all { !model.isOffsetCollapsed(it.startOffset + 1) })
        assertEquals(source, editor.document.text)
        assertEquals(stamp, editor.document.modificationStamp)
        assertEquals(caret, editor.caretModel.offset)
    }

    private fun verifyPersistentOwnedFoldFailure(nestedOffDuringAcquire: Boolean) {
        val source = """# Heading

Text with **strong** and [^one].

> Quoted source

- ordinary list

```kotlin
plainCode()
```

    indentedCode()

| a | b |
| --- | --- |
| 1 | 2 |

[^one]: Definition.

Foreign body line.

Tail
"""
        myFixture.configureByText("owned-fold-recovery.md", source)
        val editor = myFixture.editor as EditorEx
        val model = editor.foldingModel as FoldingModelEx
        val previousMode = ScreenReader.isActive()
        val caret = source.indexOf("Tail") + 1
        editor.caretModel.moveToOffset(caret)
        editor.selectionModel.removeSelection()
        val stamp = editor.document.modificationStamp
        var owner: NativePresentationController? = null
        val harness = PersistentFoldLeaseHarness(editor, model, nestedOffDuringAcquire)
        val lease = harness.lease
        val listenerLifetime = Disposer.newDisposable("persistent exact owned fold failure")
        Disposer.register(testRootDisposable, listenerLifetime)
        var listenerDisposed = false
        var foreign: FoldRegion? = null
        var ownedBefore: List<FoldRegion> = emptyList()
        try {
            ScreenReader.setActive(false)
            val (foreignRegion, foreignStart, foreignEnd) = installForeignFold(model, source)
            foreign = foreignRegion
            val prior = model.allFoldRegions.toList()
            var plans = 0
            val controller = NativePresentationController(
                editor = editor,
                planner = { snapshot ->
                    plans++
                    NativeMarkdownProjectionPlanner.plan(snapshot)
                },
                richPresentationEnabled = { !ScreenReader.isActive() && !lease.sourceVisibilityRequired },
                screenReaderFoldingLease = lease,
            )
            owner = controller
            val before = controller.evidenceSnapshot()
            assertTrue(before.ownedFolds > 0)
            assertTrue(controller.footnoteEvidenceSnapshot().ownedFolds > 0)
            assertTrue(controller.tableEvidenceSnapshot().ownedFolds > 0)
            ownedBefore = model.allFoldRegions.filter { candidate -> prior.none { it === candidate } }
            assertTrue("mixed ordinary, footnote and table ownership must exist", ownedBefore.size >= 5)
            assertTrue(ownedBefore.any { !it.isExpanded })

            // Acquire the real per-editor source visibility lease before injecting
            // interruptions: only actual owner removal callbacks are eligible.
            if (!nestedOffDuringAcquire) {
                lease.reconcile(true)
                assertFalse(model.isFoldingEnabled)
            }
            var interrupted: IllegalStateException? = null
            var removalAttempts = 0
            model.addListener(object : FoldingListener {
                override fun onFoldProcessingStart() {
                    if (nestedOffDuringAcquire && !harness.nestedOffDelivered) return
                    if (Thread.currentThread().stackTrace.none {
                            it.className == "com.intellij.openapi.editor.impl.FoldingModelImpl" &&
                                it.methodName == "removeFoldRegion"
                        }
                    ) return
                    removalAttempts++
                    val failure = interrupted ?: IllegalStateException("persistent exact owned fold removal failure")
                        .also { interrupted = it }
                    throw failure
                }
            }, listenerLifetime)
            harness.injectNestedOff = nestedOffDuringAcquire
            val onFailure = runCatching { ScreenReader.setActive(true) }.exceptionOrNull()
            assertSame(checkNotNull(interrupted), onFailure)
            if (nestedOffDuringAcquire) {
                assertTrue("the real geometry callback must deliver the nested OFF", harness.nestedOffDelivered)
                assertFalse(ScreenReader.isActive())
                assertEquals("no enabled folding write before actual source cleanup", listOf(false), harness.foldingWrites)
            }
            assertTrue(removalAttempts > 0)
            val onAttempts = removalAttempts
            val retained = ownedBefore.filter { it.isValid && !it.isExpanded }
            assertTrue("a still-owned collapsed reference must survive the injected interruption", retained.isNotEmpty())
            assertTrue(retained.all { model.getFoldRegion(it.startOffset, it.endOffset) === it })
            assertFalse(model.isFoldingEnabled)
            assertNull(controller.currentPlan)
            assertEquals(1, plans)

            // OFF notification itself must retry cleanup while the model remains
            // disabled. It must not reveal an enabled stale-placeholder view or
            // invoke a replacement planner when the same cleanup still fails.
            val offFailure = runCatching {
                if (nestedOffDuringAcquire) controller.refreshDeferredAccessibility()
                else ScreenReader.setActive(false)
            }.exceptionOrNull()
            assertSame(interrupted, offFailure)
            assertTrue(removalAttempts > onAttempts)
            assertFalse("failed OFF cleanup must retain source-safe folding mode", model.isFoldingEnabled)
            assertTrue(lease.sourceVisibilityRequired)
            assertFalse(ScreenReader.isActive())
            assertNull(controller.currentPlan)
            assertEquals(1, plans)
            val detachFailure = runCatching { controller.prepareLiveRelease() }.exceptionOrNull()
            assertSame("a still-live detach must not commit before owner cleanup", interrupted, detachFailure)
            assertFalse(model.isFoldingEnabled)
            assertTrue(lease.sourceVisibilityRequired)
            assertEquals(1, plans)
            if (nestedOffDuringAcquire) assertEquals(listOf(false), harness.foldingWrites)
            assertPersistentCleanupIncomplete(controller, model, retained, source, stamp, caret, editor)

            Disposer.dispose(listenerLifetime)
            listenerDisposed = true
            assertEquals(ProjectionApplyResult.APPLIED, controller.refreshDeferredAccessibility())
            assertTrue(model.isFoldingEnabled)
            assertFalse(lease.sourceVisibilityRequired)
            if (nestedOffDuringAcquire) assertEquals(listOf(false, true), harness.foldingWrites)
            assertTrue("fresh rich presentation must not reuse any interrupted old owner fold",
                ownedBefore.none { it.isValid })
            assertEquals(2, plans)
            assertNotNull(controller.currentPlan)
            assertTrue(controller.evidenceSnapshot().ownedFolds > 0)
            assertTrue(controller.footnoteEvidenceSnapshot().ownedFolds > 0)
            assertTrue(controller.tableEvidenceSnapshot().ownedFolds > 0)
            assertTrue(foreignRegion.isValid && !foreignRegion.isExpanded)
            assertSame(foreignRegion, model.getFoldRegion(foreignStart, foreignEnd))
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            assertEquals(caret, editor.caretModel.offset)
            assertFalse(editor.selectionModel.hasSelection())
        } finally {
            try {
                if (!listenerDisposed) Disposer.dispose(listenerLifetime)
            } finally {
                try {
                    owner?.disposeAndRetireTree()
                } finally {
                    try {
                        lease.close()
                    } finally {
                        model.runBatchFoldingOperationDoNotCollapseCaret {
                            (ownedBefore + listOfNotNull(foreign)).forEach { region ->
                                if (region.isValid && model.getFoldRegion(region.startOffset, region.endOffset) === region) {
                                    model.removeFoldRegion(region)
                                }
                            }
                        }
                        ScreenReader.setActive(previousMode)
                    }
                }
            }
        }
    }

    fun testInitiallyOffFailedPartialAttachmentDoesNotLeaveLiveOwnerlessEditor() {
        val source = "Plain before.\n\nText **strong** after.\n\n# Heading\n\nBody text.\n"
        myFixture.configureByText("failed-partial-owned-attachment.md", source)
        val bundled = myFixture.editor
        val document = bundled.document
        val file = checkNotNull(myFixture.file.virtualFile)
        val stamp = document.modificationStamp
        val previousMode = ScreenReader.isActive()
        val initialEditors = MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics
        val initialControllers = NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics
        val lifetime = Disposer.newDisposable("scoped partial owner attachment failure")
        Disposer.register(testRootDisposable, lifetime)
        var candidateEditor: Editor? = null
        var unexpectedOwner: MarkFlowOwnedNativeFileEditor? = null
        var initialFailureObserved = false
        var cleanupAttempts = 0
        var expectedSyntaxRanges: List<ProjectionRange> = emptyList()
        var priorOwnedSyntax: List<FoldRegion> = emptyList()
        val initialFailure = IllegalStateException("ordinary partial MarkFlow application failure")
        val cleanupFailure = IllegalStateException("ordinary persistent owned syntax cleanup failure")
        try {
            ScreenReader.setActive(false)
            EditorFactory.getInstance().addEditorFactoryListener(object : EditorFactoryListener {
                override fun editorCreated(event: EditorFactoryEvent) {
                    val editor = event.editor
                    if (editor === bundled || editor.document !== document || candidateEditor != null) return
                    candidateEditor = editor
                    val model = editor.foldingModel as FoldingModelEx
                    val initialRegions = model.allFoldRegions.toList()
                    model.addListener(object : FoldingListener {
                        override fun onFoldProcessingStart() {
                            val trace = Thread.currentThread().stackTrace
                            if (!initialFailureObserved && trace.any {
                                    it.className.startsWith("com.algorist.markflow.editor.native.NativeHeadingPresentationController") &&
                                        it.methodName.contains("installCustomIfCurrent")
                                } && trace.any {
                                    it.className == "com.intellij.openapi.editor.impl.FoldingModelImpl" &&
                                        it.methodName == "collapseFoldRegion"
                                }
                            ) {
                                // Ordinary inline syntax folds are installed and
                                // accounted for in the earlier completed batch.
                                check(expectedSyntaxRanges.isNotEmpty()) { "fixture must have maintained parser syntax ranges" }
                                priorOwnedSyntax = expectedSyntaxRanges.map { range ->
                                    checkNotNull(model.getFoldRegion(range.startOffset, range.endOffset))
                                }
                                check(priorOwnedSyntax.all { fold ->
                                    initialRegions.none { it === fold } && fold.isValid && !fold.isExpanded
                                }) { "fixture must install each exact parser-owned strong marker first" }
                                initialFailureObserved = true
                                throw initialFailure
                            }
                            if (initialFailureObserved && trace.any {
                                    it.className.startsWith("com.algorist.markflow.editor.native.NativeSyntaxPresentationOwner") &&
                                        it.methodName.contains("clearFoldsInBatch")
                                } && trace.any {
                                    it.className == "com.intellij.openapi.editor.impl.FoldingModelImpl" &&
                                        it.methodName == "removeFoldRegion"
                                }
                            ) {
                                // Interrupt only actual MarkFlow-owned removal,
                                // never final platform editor destruction.
                                cleanupAttempts++
                                throw cleanupFailure
                            }
                        }
                    }, lifetime)
                }
            }, lifetime)
            val actual = runCatching {
                unexpectedOwner = MarkFlowOwnedNativeFileEditor(project, file) { snapshot ->
                    val plan = NativeMarkdownProjectionPlanner.plan(snapshot)
                    val strong = plan.projections.single { it.kind == NativeProjectionKind.STRONG }
                    expectedSyntaxRanges = strong.syntaxRanges
                    check(expectedSyntaxRanges.isNotEmpty())
                    plan
                }
            }.exceptionOrNull()
            val created = checkNotNull(candidateEditor)
            assertTrue("failure must occur in actual heading application after syntax ownership", initialFailureObserved)
            assertTrue(expectedSyntaxRanges.isNotEmpty())
            assertEquals(expectedSyntaxRanges.size, priorOwnedSyntax.size)
            assertTrue("terminal cleanup must attempt the actual old syntax removal", cleanupAttempts > 0)
            assertSame("ordinary original application failure must escape with cleanup evidence", initialFailure, actual)
            assertTrue(initialFailure.suppressed.any { it === cleanupFailure })
            assertNull("a live source-fallback editor is not safe after failed terminal cleanup", unexpectedOwner)
            assertTrue("owning FileEditor construction must destroy the exact failed editor", created.isDisposed)
            assertNull(NativeMarkFlowProductionLifecycle.ownedController(created))
            assertFalse(NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(created))
            assertEquals(initialEditors, MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics)
            assertEquals(initialControllers, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
            assertFalse(bundled.isDisposed)
            assertNull(NativeMarkFlowProductionLifecycle.ownedController(bundled))
            assertEquals(source, document.text)
            assertEquals(stamp, document.modificationStamp)
        } finally {
            try {
                Disposer.dispose(lifetime)
            } finally {
                try {
                    unexpectedOwner?.dispose()
                    // If an assertion catches the old live-orphan behavior or
                    // a diagnostic setup failure, release only the exact editor.
                    candidateEditor?.let { editor ->
                        if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
                    }
                } finally {
                    ScreenReader.setActive(previousMode)
                }
            }
        }
    }

    fun testOrdinaryPlanningFailureWithSuccessfulCleanupKeepsSafeSourceFallback() {
        val source = "Plain source.\n\n# Heading\n"
        myFixture.configureByText("ordinary-safe-attachment-fallback.md", source)
        val document = myFixture.editor.document
        val file = checkNotNull(myFixture.file.virtualFile)
        val stamp = document.modificationStamp
        val previousMode = ScreenReader.isActive()
        val initialEditors = MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics
        val initialControllers = NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics
        try {
            ScreenReader.setActive(false)
            var attempts = 0
            val owner = MarkFlowOwnedNativeFileEditor(project, file) {
                attempts++
                throw IllegalStateException("ordinary planner failure before any owned presentation")
            }
            try {
                assertEquals(1, attempts)
                assertFalse(owner.editor.isDisposed)
                assertNull(NativeMarkFlowProductionLifecycle.ownedController(owner.editor))
                assertEquals(initialControllers, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
                assertEquals(initialEditors + 1, MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics)
                assertEquals(source, owner.editor.document.text)
                assertEquals(stamp, document.modificationStamp)
            } finally {
                owner.dispose()
            }
            assertEquals(initialEditors, MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics)
            assertEquals(initialControllers, NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics)
        } finally {
            ScreenReader.setActive(previousMode)
        }
    }
}
