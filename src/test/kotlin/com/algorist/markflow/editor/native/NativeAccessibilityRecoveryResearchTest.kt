package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.accessibility.AccessibleText

/**
 * Research-only old behavior and isolated maintained-geometry recovery experiments.
 * The actual V15 product remains unmodified. A passing research test proves
 * the stated observation, not product qualification or external AT certification.
 */
class NativeAccessibilityRecoveryResearchTest : BasePlatformTestCase() {
    private enum class Fault { TRANSIENT, PERSISTENT, CONTROL_FLOW }

    private class Fixture(val editor: EditorEx, val source: String) {
        val model = editor.foldingModel as FoldingModelEx
        val foreignStart = source.indexOf("Foreign alpha")
        val foreignEnd = source.indexOf("Foreign gamma") + "Foreign gamma.".length
        val foreignInside = source.indexOf("Foreign beta") + 3
        val caret = source.indexOf("Tail") + 1
        val stamp = editor.document.modificationStamp
        val foreign: FoldRegion

        init {
            check(model.isFoldingEnabled)
            editor.caretModel.moveToOffset(caret)
            editor.selectionModel.removeSelection()
            var region: FoldRegion? = null
            model.runBatchFoldingOperationDoNotCollapseCaret {
                region = model.addFoldRegion(foreignStart, foreignEnd, "foreign source witness")
                checkNotNull(region).isExpanded = false
            }
            foreign = checkNotNull(region)
            check(foreign.isValid && !foreign.isExpanded && model.isOffsetCollapsed(foreignInside))
        }

        /** Real supported folding adapter, same maintained operations and order as production. */
        fun refreshGeometry(injectedAfterRebuild: () -> Unit) {
            model.rebuild()
            injectedAfterRebuild()
            editor.reinitSettings()
            editor.repaint(0, editor.document.textLength)
            editor.contentComponent.revalidate()
            editor.component.revalidate()
        }

        fun lease(writes: MutableList<Boolean>, refresh: () -> Unit): OwnedScreenReaderFoldingLease =
            OwnedScreenReaderFoldingLease(
                readEnabled = { model.isFoldingEnabled },
                writeEnabled = { enabled -> model.setFoldingEnabled(enabled); writes += enabled },
                refreshGeometry = refresh,
                captureRestoreConflict = {
                    check(model.isFoldingEnabled)
                    val regions = model.allFoldRegions.toList()
                    val conflict: () -> Boolean = {
                        regions.any { region ->
                            region.isValid && !region.isExpanded && region.startOffset < region.endOffset &&
                                model.getFoldRegion(region.startOffset, region.endOffset) === region &&
                                editor.caretModel.allCarets.any { c ->
                                    blocksSafeFoldingRestoration(region.startOffset, region.endOffset,
                                        c.offset, c.selectionStart, c.selectionEnd)
                                }
                        }
                    }
                    conflict
                },
            )

        fun rawOffsetsVisible(): Boolean = source.indices.none(model::isOffsetCollapsed)

        fun stableSourceAndCaret(): Boolean =
            editor.document.text == source && editor.document.modificationStamp == stamp &&
                editor.caretModel.offset == caret && !editor.selectionModel.hasSelection()

        fun caretGeometryExact(): Boolean {
            val actual = editor.caretModel.primaryCaret.visualPosition
            val expected = editor.offsetToVisualPosition(caret)
            return actual.line == expected.line && actual.column == expected.column
        }

        fun foreignIdentityExact(): Boolean =
            foreign.isValid && !foreign.isExpanded &&
                model.getFoldRegion(foreignStart, foreignEnd) === foreign

        fun visualLinesDistinct(): Boolean {
            val lines = (0 until editor.document.lineCount).map(editor.document::getLineStartOffset)
                .map { editor.offsetToVisualPosition(it).line }
            return lines.zipWithNext().all { (a, b) -> b > a }
        }

        fun accessibleTextObservation(): String {
            val text = editor.contentComponent.accessibleContext.accessibleText ?: return "accessibleApi=false"
            val charCount = text.charCount
            val exact = charCount == source.length && source.indices.all { offset ->
                text.getAtIndex(AccessibleText.CHARACTER, offset) == source.substring(offset, offset + 1)
            }
            return "accessibleApi=true accessibleCount=$charCount accessibleTextExact=$exact"
        }

        fun cleanup() {
            // Only the exact fixture-owned witness, never any unrelated platform region.
            if (foreign.isValid && model.getFoldRegion(foreignStart, foreignEnd) === foreign) {
                model.runBatchFoldingOperationDoNotCollapseCaret {
                    if (foreign.isValid) model.removeFoldRegion(foreign)
                }
            }
        }
    }

    private fun fixture(): Fixture {
        val source = "Plain opening.\n\nForeign alpha.\nForeign beta.\nForeign gamma.\n\n" +
            "[allowed](https://example.com/docs)\n\nTail text.\n"
        myFixture.configureByText("accessibility-recovery-research.md", source)
        return Fixture(myFixture.editor as EditorEx, source)
    }

    private fun withScreenReaderOff(block: () -> Unit) {
        val previousMode = ScreenReader.isActive()
        try {
            ScreenReader.setActive(false)
            block()
        } finally {
            ScreenReader.setActive(previousMode)
        }
    }

    fun testObserveOldRecoverableOnFailureConcealsForeignSourceAndDisablesExactLink() =
        withScreenReaderOff { observeOldRecovery() }

    private fun observeOldRecovery() {
        val fixture = fixture()
        val editor = fixture.editor
        val writes = mutableListOf<Boolean>()
        val actualNavigation = mutableListOf<String>()
        val layoutFailure = IllegalStateException("one injected ON geometry failure after actual rebuild")
        var faultArmed = false
        var failures = 0
        val lease = fixture.lease(writes) {
            fixture.refreshGeometry {
                if (faultArmed && !fixture.model.isFoldingEnabled) {
                    faultArmed = false
                    failures++
                    throw layoutFailure
                }
            }
        }
        val host = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { null },
            externalNavigator = { uri -> actualNavigation += uri.toString() },
            richPresentationEnabled = { !ScreenReader.isActive() && !lease.sourceVisibilityRequired },
        )
        var owner: NativePresentationController? = null
        val offset = fixture.source.indexOf("allowed") + 2

        fun click(modified: Boolean): MouseEvent {
            val point = editor.offsetToXY(offset)
            val y = point.y + editor.lineHeight / 2
            val resolved = editor.logicalPositionToOffset(editor.xyToLogicalPosition(Point(point.x, y)))
            check(resolved in fixture.source.indexOf("allowed") until fixture.source.indexOf("allowed") + "allowed".length)
            val event = MouseEvent(editor.contentComponent, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(),
                if (modified) InputEvent.CTRL_DOWN_MASK else 0, point.x, y, 1, false, MouseEvent.BUTTON1)
            host.handleExplicitNavigation(event)
            return event
        }
        try {
            val controller = NativePresentationController(
                editor = editor,
                hostResources = host,
                richPresentationEnabled = { !ScreenReader.isActive() && !lease.sourceVisibilityRequired },
                screenReaderFoldingLease = lease,
            )
            owner = controller
            assertTrue(host.evidenceSnapshot().externalLinks == 1)
            assertFalse(click(modified = false).isConsumed)
            assertTrue(actualNavigation.isEmpty())
            assertTrue(click(modified = true).isConsumed)
            assertEquals(listOf("https://example.com/docs"), actualNavigation)

            faultArmed = true
            val failure = runCatching { ScreenReader.setActive(true) }.exceptionOrNull()
            assertNull("existing recoverable layout boundary returns ordinary source fallback", failure)
            assertTrue(ScreenReader.isActive())
            assertEquals(1, failures)
            assertEquals(listOf(false, true), writes)
            assertTrue("old successful rollback restores enabled folding", fixture.model.isFoldingEnabled)
            assertTrue("foreign source is still concealed by old recovery", fixture.model.isOffsetCollapsed(fixture.foreignInside))
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())
            assertTrue(fixture.caretGeometryExact())
            assertFalse(lease.sourceVisibilityRequired)
            assertTrue(lease.restorationDeferred)
            assertNull(controller.currentPlan)
            assertEquals(0, host.evidenceSnapshot().ownedImageFolds)
            assertEquals(0, host.evidenceSnapshot().pendingImageLoads)
            assertFalse("old source-only revoke loses unchanged exact link", click(modified = true).isConsumed)
            assertEquals(listOf("https://example.com/docs"), actualNavigation)
            println("RESEARCH_736_V15_ON_RED=true ordinaryRecoveryReturned=true foreignConcealed=true foreignIdentity=true caretGeometryExact=true exactLinkUnavailable=true sourceExact=true")
            println("RESEARCH_736_V15_ON_OLD_ACCESSIBILITY " + fixture.accessibleTextObservation())

            // A later ordinary retry, not a second spontaneous ScreenReader notification.
            assertEquals(ProjectionApplyResult.APPLIED, controller.refreshDeferredAccessibility())
            assertEquals(listOf(false, true, false), writes)
            assertFalse(fixture.model.isFoldingEnabled)
            assertTrue(fixture.rawOffsetsVisible())
            assertTrue(fixture.visualLinesDistinct())
            assertTrue(fixture.caretGeometryExact())
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())
            assertTrue(click(modified = true).isConsumed)
            assertEquals(listOf("https://example.com/docs", "https://example.com/docs"), actualNavigation)
            println("RESEARCH_736_V15_LATER_RETRY=true rawVisible=true caretGeometryExact=true exactLinkRestored=true foreignIdentity=true sourceExact=true")
            println("RESEARCH_736_V15_ON_REPAIRED_ACCESSIBILITY " + fixture.accessibleTextObservation())
        } finally {
            faultArmed = false
            try {
                owner?.disposeAndRetireTree() ?: retireNativePresentationTree(host)
            } finally {
                try {
                    lease.close()
                } finally {
                    fixture.cleanup()
                }
            }
        }
    }

    fun testObserveSingleBoundedRawGeometryRetryCanEstablishActualSourceVisibility() =
        withScreenReaderOff { verifyBoundedGeometryExperiment(Fault.TRANSIENT) }

    fun testObservePersistentRawGeometryFailureStillRequiresVerifiedPriorRollback() =
        withScreenReaderOff { verifyBoundedGeometryExperiment(Fault.PERSISTENT) }

    fun testObserveControlFlowDoesNotRetryAndPreservesExactRollbackIdentity() =
        withScreenReaderOff { verifyBoundedGeometryExperiment(Fault.CONTROL_FLOW) }

    private fun verifyBoundedGeometryExperiment(fault: Fault) {
        val fixture = fixture()
        val writes = mutableListOf<Boolean>()
        val ordinary = IllegalStateException("injected ordinary disabled geometry")
        val retryFailure = IllegalStateException("injected repeated disabled geometry")
        val cancellation = ProcessCanceledException()
        var rawAttempts = 0
        var allowFault = true

        fun attemptGeometry() {
            fixture.refreshGeometry {
                if (!fixture.model.isFoldingEnabled) {
                    rawAttempts++
                    if (allowFault) {
                        when (fault) {
                            Fault.TRANSIENT -> if (rawAttempts == 1) throw ordinary
                            Fault.PERSISTENT -> throw if (rawAttempts == 1) ordinary else retryFailure
                            Fault.CONTROL_FLOW -> throw cancellation
                        }
                    }
                }
            }
        }

        // Research only: one bounded retry of the same maintained geometry
        // operations while disabled, before falling through to the existing
        // lease rollback. Not a production change or an automatic activity loop.
        val lease = fixture.lease(writes) {
            try {
                attemptGeometry()
            } catch (failure: Throwable) {
                if (fixture.model.isFoldingEnabled || !failure.isRecoverableNativeAccessibilityLayoutFailure()) {
                    throw failure
                }
                try {
                    attemptGeometry()
                } catch (retry: Throwable) {
                    throw combineNativePresentationFailures(failure, retry)
                }
            }
        }
        try {
            val actual = runCatching { lease.reconcile(true) }.exceptionOrNull()
            assertTrue(fixture.stableSourceAndCaret())
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.caretGeometryExact())
            when (fault) {
                Fault.TRANSIENT -> {
                    assertNull(actual)
                    assertEquals(2, rawAttempts)
                    assertEquals(listOf(false), writes)
                    assertFalse(fixture.model.isFoldingEnabled)
                    assertTrue(lease.sourceVisibilityRequired)
                    assertTrue(fixture.rawOffsetsVisible())
                    assertTrue(fixture.visualLinesDistinct())
                    println("RESEARCH_736_V15_BOUNDED_TRANSIENT=true attempts=2 rawVisible=true caretGeometryExact=true foreignIdentity=true sourceExact=true")
                    println("RESEARCH_736_V15_BOUNDED_TRANSIENT_ACCESSIBILITY " + fixture.accessibleTextObservation())
                }
                Fault.PERSISTENT -> {
                    assertSame(ordinary, actual)
                    assertTrue(ordinary.suppressed.any { it === retryFailure })
                    assertEquals(2, rawAttempts)
                    assertEquals(listOf(false, true), writes)
                    assertTrue(fixture.model.isFoldingEnabled)
                    assertFalse(lease.sourceVisibilityRequired)
                    assertTrue(lease.restorationDeferred)
                    assertTrue(fixture.model.isOffsetCollapsed(fixture.foreignInside))
                    println("RESEARCH_736_V15_BOUNDED_PERSISTENT=true attempts=2 verifiedPriorGeometry=true foreignConcealed=true failureIdentity=true sourceExact=true")
                }
                Fault.CONTROL_FLOW -> {
                    assertSame(cancellation, actual)
                    assertEquals(1, rawAttempts)
                    assertEquals(listOf(false, true), writes)
                    assertTrue(fixture.model.isFoldingEnabled)
                    assertTrue(lease.restorationDeferred)
                    assertTrue(fixture.model.isOffsetCollapsed(fixture.foreignInside))
                    println("RESEARCH_736_V15_BOUNDED_CONTROL=true attempts=1 verifiedPriorGeometry=true cancellationIdentity=true foreignIdentity=true sourceExact=true")
                }
            }
            allowFault = false
            lease.reconcile(false)
            assertTrue(fixture.model.isFoldingEnabled)
            assertFalse(lease.sourceVisibilityRequired)
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())
            assertTrue(fixture.caretGeometryExact())
        } finally {
            allowFault = false
            try {
                lease.close()
            } finally {
                fixture.cleanup()
            }
        }
    }
}
