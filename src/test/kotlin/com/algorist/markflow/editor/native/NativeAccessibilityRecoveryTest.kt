package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Point
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.accessibility.AccessibleText

/** Pinned actual editor regression of the reproduced V15 source/geometry and exact-link failures. */
class NativeAccessibilityRecoveryTest : BasePlatformTestCase() {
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

        fun accessibleTextExact(): Boolean {
            val text = checkNotNull(editor.contentComponent.accessibleContext.accessibleText)
            return text.charCount == source.length && source.indices.all { offset ->
                text.getAtIndex(AccessibleText.CHARACTER, offset) == source.substring(offset, offset + 1)
            }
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
        myFixture.configureByText("accessibility-recovery.md", source)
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


    fun testTransientOnGeometryFailureRecoversVerifiedRawSourceAndExactNavigation() =
        withScreenReaderOff { verifyOwnedTransition(Fault.TRANSIENT) }

    fun testPersistentOnGeometryFailureReportsIncompleteModeThenRecoversOnSettledRetry() =
        withScreenReaderOff { verifyOwnedTransition(Fault.PERSISTENT) }

    fun testControlFlowOnGeometryFailurePreservesExactIdentityAndDoesNotRetry() =
        withScreenReaderOff { verifyOwnedTransition(Fault.CONTROL_FLOW) }

    fun testGeometryOnlyRecoveryCannotRetainNavigationAfterSameSourcePlannerFailure() =
        withScreenReaderOff { verifyOwnedTransition(Fault.PERSISTENT, failReplacement = true) }

    fun testUnverifiedOnGeometryRollbackInvalidatesPriorNavigationBeforeGestureMapping() =
        withScreenReaderOff { verifyUnverifiedRollback() }

    private fun verifyUnverifiedRollback() {
        val fixture = fixture()
        val editor = fixture.editor
        val writes = mutableListOf<Boolean>()
        val opened = mutableListOf<String>()
        val first = IllegalStateException("injected original raw geometry failure")
        val second = IllegalStateException("injected bounded raw geometry retry failure")
        val priorRestore = IllegalStateException("injected prior geometry rollback failure")
        val rawRestore = IllegalStateException("injected final raw geometry rollback failure")
        var faultArmed = false
        var rawAttempts = 0
        var enabledAttempts = 0
        val lease = fixture.lease(writes) {
            fixture.refreshGeometry {
                if (faultArmed) {
                    if (fixture.model.isFoldingEnabled) {
                        enabledAttempts++
                        throw priorRestore
                    }
                    rawAttempts++
                    throw when (rawAttempts) {
                        1 -> first
                        2 -> second
                        else -> rawRestore
                    }
                }
            }
        }
        val host = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { null },
            externalNavigator = { uri -> opened += uri.toString() },
            richPresentationEnabled = { !ScreenReader.isActive() && !lease.sourceVisibilityRequired },
        )
        var owner: NativePresentationController? = null
        val offset = fixture.source.indexOf("allowed") + 2

        fun position(): Point = editor.offsetToXY(offset).let { Point(it.x, it.y + editor.lineHeight / 2) }
        fun click(point: Point): MouseEvent {
            val event = MouseEvent(editor.contentComponent, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(),
                InputEvent.CTRL_DOWN_MASK, point.x, point.y, 1, false, MouseEvent.BUTTON1)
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
            val initialIdentity = checkNotNull(host.evidenceSnapshot().navigationIdentity)
            val initialPoint = position()
            assertTrue(editor.logicalPositionToOffset(editor.xyToLogicalPosition(initialPoint)) in
                fixture.source.indexOf("allowed") until fixture.source.indexOf("allowed") + "allowed".length)
            assertTrue(click(initialPoint).isConsumed)
            assertEquals(listOf("https://example.com/docs"), opened)

            faultArmed = true
            val failure = runCatching { ScreenReader.setActive(true) }.exceptionOrNull()
            assertSame(first, failure)
            assertTrue(first.suppressed.any { it === second })
            assertTrue(first.suppressed.any { it === priorRestore })
            assertTrue(priorRestore.suppressed.any { it === rawRestore })
            assertEquals(3, rawAttempts)
            assertEquals(1, enabledAttempts)
            assertEquals(listOf(false, true, false), writes)
            assertTrue(ScreenReader.isActive())
            assertFalse(fixture.model.isFoldingEnabled)
            assertFalse("the final maintained raw refresh also failed", lease.geometryVerified)
            assertTrue(lease.sourceVisibilityRequired)
            assertTrue(lease.restorationDeferred)
            assertNull(controller.currentPlan)
            assertNull(host.evidenceSnapshot().planIdentity)
            assertNull("the prior exact link is not authority for unverified mouse mapping",
                host.evidenceSnapshot().navigationIdentity)
            assertEquals(0, host.evidenceSnapshot().externalLinks)
            // Do not consult the currently unverified editor geometry. Reuse
            // the previously valid actual mouse position and require no consume
            // or dispatch; direct activation is also denied.
            val rejectedBefore = host.evidenceSnapshot().navigationRejected
            assertFalse(click(initialPoint).isConsumed)
            assertFalse(host.activateExternalLinkAt(offset, explicitUserGesture = true))
            assertEquals(rejectedBefore + 2, host.evidenceSnapshot().navigationRejected)
            assertEquals(1, opened.size)
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())

            faultArmed = false
            assertEquals(ProjectionApplyResult.APPLIED, controller.refreshDeferredAccessibility())
            assertEquals(listOf(false, true, false), writes)
            assertTrue(lease.geometryVerified)
            assertFalse(lease.restorationDeferred)
            assertTrue(fixture.rawOffsetsVisible())
            assertTrue(fixture.visualLinesDistinct())
            assertTrue(fixture.caretGeometryExact())
            assertTrue(fixture.accessibleTextExact())
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())
            assertEquals(initialIdentity, host.evidenceSnapshot().navigationIdentity)
            val repairedPoint = position()
            assertTrue(editor.logicalPositionToOffset(editor.xyToLogicalPosition(repairedPoint)) in
                fixture.source.indexOf("allowed") until fixture.source.indexOf("allowed") + "allowed".length)
            assertTrue(click(repairedPoint).isConsumed)
            assertEquals(List(2) { "https://example.com/docs" }, opened)

            ScreenReader.setActive(false)
            assertEquals(listOf(false, true, false, true), writes)
            assertTrue(fixture.model.isFoldingEnabled)
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())
            assertTrue(fixture.caretGeometryExact())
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

    private fun assertVerifiedRawSourceState(
        fixture: Fixture,
        lease: OwnedScreenReaderFoldingLease,
    ) {
        assertFalse(fixture.model.isFoldingEnabled)
        assertTrue(lease.geometryVerified)
        assertTrue(lease.sourceVisibilityRequired)
        assertFalse(lease.restorationDeferred)
        assertTrue(fixture.rawOffsetsVisible())
        assertTrue(fixture.visualLinesDistinct())
        assertTrue(fixture.caretGeometryExact())
        assertTrue(fixture.accessibleTextExact())
        assertTrue(fixture.foreignIdentityExact())
        assertTrue(fixture.stableSourceAndCaret())
    }

    private fun assertIncompleteOnRollback(
        fault: Fault,
        failure: Throwable?,
        first: Throwable,
        second: Throwable,
        cancellation: Throwable,
        rawAttempts: Int,
        writes: List<Boolean>,
        fixture: Fixture,
        lease: OwnedScreenReaderFoldingLease,
        controller: NativePresentationController,
        host: NativeHostResourcePresentationController,
        initialNavigationIdentity: ProjectionSourceIdentity,
    ) {
        val expected = if (fault == Fault.PERSISTENT) first else cancellation
        assertSame(expected, failure)
        if (fault == Fault.PERSISTENT) assertTrue(first.suppressed.any { it === second })
        assertEquals(if (fault == Fault.PERSISTENT) 2 else 1, rawAttempts)
        assertEquals(listOf(false, true), writes)
        assertTrue("both ordinary repairs failed, or critical failure required exact rollback",
            fixture.model.isFoldingEnabled)
        assertTrue(lease.geometryVerified)
        assertFalse(lease.sourceVisibilityRequired)
        assertTrue(lease.restorationDeferred)
        assertNull("incomplete ON must not publish a rich or successful source plan", controller.currentPlan)
        assertTrue("verified prior geometry may still conceal the foreign source",
            fixture.model.isOffsetCollapsed(fixture.foreignInside))
        assertFalse("incomplete mode must not claim actual exact accessible source", fixture.accessibleTextExact())
        assertTrue(fixture.caretGeometryExact())
        assertNull(host.evidenceSnapshot().planIdentity)
        assertEquals("only previous exact link metadata is retained", initialNavigationIdentity,
            host.evidenceSnapshot().navigationIdentity)
        assertEquals(0, host.evidenceSnapshot().pendingImageLoads)
        assertEquals(0, host.evidenceSnapshot().decodedImages)
        assertEquals(0, host.evidenceSnapshot().ownedImageFolds)
        assertEquals(0, host.evidenceSnapshot().ownedImageInlays)
    }

    private fun assertDeferredOffRecovery(
        fault: Fault,
        failReplacement: Boolean,
        plannerFailure: Throwable,
        writes: List<Boolean>,
        fixture: Fixture,
        lease: OwnedScreenReaderFoldingLease,
        controller: NativePresentationController,
        host: NativeHostResourcePresentationController,
        actualNavigation: List<String>,
        click: (Boolean) -> MouseEvent,
        armPlannerFailure: (Boolean) -> Unit,
    ) {
        if (failReplacement) {
            armPlannerFailure(true)
            assertSame(plannerFailure, runCatching {
                controller.refreshDeferredAccessibility()
            }.exceptionOrNull())
            assertEquals(listOf(false, true, false), writes)
            assertVerifiedRawSourceState(fixture, lease)
            assertNull(controller.currentPlan)
            assertNull(host.evidenceSnapshot().navigationIdentity)
            assertFalse(click(true).isConsumed)
            assertEquals(2, actualNavigation.size)
            armPlannerFailure(false)
        }
        assertEquals(ProjectionApplyResult.APPLIED, controller.refreshDeferredAccessibility())
        assertEquals(listOf(false, true, false), writes)
        assertVerifiedRawSourceState(fixture, lease)
        assertNotNull(controller.currentPlan)
        assertTrue(click(true).isConsumed)
        assertEquals(3, actualNavigation.size)
        check(fault != Fault.TRANSIENT)
    }

    private fun verifyOwnedTransition(fault: Fault, failReplacement: Boolean = false) {
        val fixture = fixture()
        val editor = fixture.editor
        val writes = mutableListOf<Boolean>()
        val actualNavigation = mutableListOf<String>()
        val first = IllegalStateException("injected ordinary disabled geometry")
        val second = IllegalStateException("injected repeated disabled geometry")
        val cancellation = ProcessCanceledException()
        val plannerFailure = IllegalStateException("injected same-source replacement planner failure")
        var failPlanner = false
        var faultArmed = false
        var rawAttempts = 0
        val lease = fixture.lease(writes) {
            fixture.refreshGeometry {
                if (faultArmed && !fixture.model.isFoldingEnabled) {
                    rawAttempts++
                    when (fault) {
                        Fault.TRANSIENT -> if (rawAttempts == 1) throw first
                        Fault.PERSISTENT -> throw if (rawAttempts == 1) first else second
                        Fault.CONTROL_FLOW -> throw cancellation
                    }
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
                planner = { snapshot ->
                    if (failPlanner) {
                        // The successful lease recovery reached a replacement plan.
                        // Old intent must be revoked before the new parser runs.
                        assertNull(host.evidenceSnapshot().navigationIdentity)
                        assertFalse(click(modified = true).isConsumed)
                        throw plannerFailure
                    }
                    NativeMarkdownProjectionPlanner.plan(snapshot)
                },
                hostResources = host,
                richPresentationEnabled = { !ScreenReader.isActive() && !lease.sourceVisibilityRequired },
                screenReaderFoldingLease = lease,
            )
            owner = controller
            val initialNavigationIdentity = checkNotNull(host.evidenceSnapshot().navigationIdentity)
            assertEquals(controller.currentPlan?.identity, initialNavigationIdentity)
            assertEquals(1, host.evidenceSnapshot().externalLinks)
            assertFalse(click(modified = false).isConsumed)
            assertTrue(actualNavigation.isEmpty())
            assertTrue(click(modified = true).isConsumed)
            assertEquals(listOf("https://example.com/docs"), actualNavigation)

            faultArmed = true
            val failure = runCatching { ScreenReader.setActive(true) }.exceptionOrNull()
            assertTrue(ScreenReader.isActive())
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())
            if (fault == Fault.TRANSIENT) {
                assertNull("transient real disabled geometry must repair once", failure)
                assertEquals(2, rawAttempts)
                assertEquals(listOf(false), writes)
                assertVerifiedRawSourceState(fixture, lease)
                assertNotNull(controller.currentPlan)
            } else {
                assertIncompleteOnRollback(
                    fault, failure, first, second, cancellation, rawAttempts, writes,
                    fixture, lease, controller, host, initialNavigationIdentity,
                )
            }
            // Explicit user gesture remains independent of owned image/geometry
            // recovery, including verified prior rollback of incomplete ON.
            assertEquals(initialNavigationIdentity, host.evidenceSnapshot().navigationIdentity)
            assertFalse(click(modified = false).isConsumed)
            assertTrue(click(modified = true).isConsumed)
            assertEquals(listOf("https://example.com/docs", "https://example.com/docs"), actualNavigation)

            if (fault != Fault.TRANSIENT) {
                val failedAttempts = rawAttempts
                UIUtil.dispatchAllInvocationEvents()
                assertEquals("no self-scheduled geometry retry", failedAttempts, rawAttempts)
                faultArmed = false
                assertDeferredOffRecovery(
                    fault, failReplacement, plannerFailure, writes, fixture, lease,
                    controller, host, actualNavigation, ::click,
                ) { failPlanner = it }
            }

            faultArmed = false
            ScreenReader.setActive(false)
            assertEquals(
                if (fault == Fault.TRANSIENT) listOf(false, true)
                else listOf(false, true, false, true),
                writes,
            )
            assertTrue(fixture.model.isFoldingEnabled)
            assertFalse(lease.sourceVisibilityRequired)
            assertFalse(lease.restorationDeferred)
            assertTrue(fixture.foreignIdentityExact())
            assertTrue(fixture.stableSourceAndCaret())
            assertTrue(fixture.caretGeometryExact())
        } finally {
            faultArmed = false
            failPlanner = false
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
}
