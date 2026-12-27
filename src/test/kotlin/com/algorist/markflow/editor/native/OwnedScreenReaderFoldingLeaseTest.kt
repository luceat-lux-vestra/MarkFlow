package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OwnedScreenReaderFoldingLeaseTest {
    private class Model(initial: Boolean) {
        var enabled = initial
        var depth = 0
        var maxDepth = 0
        var conflict = false
        var captures = 0
        val effects = mutableListOf<String>()
        var onRefresh: () -> Unit = {}
        val lease = OwnedScreenReaderFoldingLease(
            readEnabled = { enabled },
            writeEnabled = {
                check(depth == 0) { "nested folding state mutation" }
                enabled = it
                effects += "write:$it"
            },
            captureRestoreConflict = {
                check(enabled)
                captures++
                val check: () -> Boolean = { conflict }
                check
            },
            refreshGeometry = {
                depth++
                maxDepth = maxOf(maxDepth, depth)
                effects += "refresh:$enabled"
                try {
                    onRefresh()
                } finally {
                    depth--
                }
            },
        )
    }

    @Test
    fun enabledEditorIsRestoredAndRepeatedCallsAreIdempotent() {
        val m = Model(true)
        m.lease.reconcile(true)
        assertFalse(m.enabled)
        m.lease.reconcile(true)
        assertEquals(listOf("write:false", "refresh:false"), m.effects)
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        m.lease.close()
        m.lease.close()
        assertEquals(listOf("write:false", "refresh:false", "write:true", "refresh:true"), m.effects)
    }

    @Test
    fun priorDisabledEditorIsNeverEnabledByReconcileOrDisposal() {
        val m = Model(false)
        m.lease.reconcile(true)
        m.lease.reconcile(false)
        m.lease.reconcile(true)
        m.lease.close()
        assertFalse(m.enabled)
        assertTrue(m.effects.isEmpty())
    }

    @Test
    fun modeRequestsDuringLayoutDoNotNestModelMutation() {
        val m = Model(true)
        m.onRefresh = { m.lease.reconcile(!m.enabled) }
        m.lease.reconcile(true)
        assertFalse(m.enabled)
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        assertEquals(1, m.maxDepth)
        assertEquals(listOf("write:false", "refresh:false", "write:true", "refresh:true"), m.effects)
    }

    @Test
    fun boundedModeChurnCannotDiscardFinalOnOrRestoreForeignConcealment() {
        val m = Model(true)
        m.onRefresh = { m.lease.reconcile(m.enabled) }
        val failure = runCatching { m.lease.reconcile(true) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse("unsettled mode must remain source safe", m.enabled)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertEquals(1, m.maxDepth)
        m.onRefresh = {}
        m.lease.reconcile(true)
        assertFalse(m.enabled)
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        assertFalse(m.lease.sourceVisibilityRequired)
    }

    @Test
    fun closeDuringLayoutRestoresAfterCurrentOperationWithoutNestedMutation() {
        val m = Model(true)
        m.onRefresh = { if (!m.enabled) m.lease.close() }
        m.lease.reconcile(true)
        assertTrue(m.enabled)
        assertEquals(1, m.maxDepth)
        assertEquals(listOf("write:false", "refresh:false", "write:true", "refresh:true"), m.effects)
        m.lease.reconcile(true)
        assertTrue(m.enabled)
    }

    @Test
    fun failedAcquireInvalidationRestoresPriorModeThenPropagatesFailure() {
        val m = Model(true)
        m.onRefresh = { if (!m.enabled) error("synthetic layout failure") }
        try {
            m.lease.reconcile(true)
            fail("synthetic failure must escape")
        } catch (expected: IllegalStateException) {
            assertEquals("synthetic layout failure", expected.message)
        }
        assertTrue(m.enabled)
        assertFalse(m.lease.sourceVisibilityRequired)
        assertTrue("failed ON acquisition must remain eligible for settled activity retry", m.lease.restorationDeferred)
        assertTrue(m.lease.geometryVerified)
        assertEquals(listOf("write:false", "refresh:false", "refresh:false", "write:true", "refresh:true"), m.effects)
        m.onRefresh = {}
        m.lease.reconcile(true)
        assertFalse(m.enabled)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertFalse(m.lease.restorationDeferred)
        m.lease.close()
        assertTrue(m.enabled)
    }

    @Test
    fun transientDisabledGeometryFailureRepairsOnceWithoutRestoringPriorMode() {
        val m = Model(true)
        val first = IllegalStateException("one raw geometry failure")
        var rawAttempts = 0
        m.onRefresh = {
            if (!m.enabled && ++rawAttempts == 1) throw first
        }
        m.lease.reconcile(true)
        assertEquals(2, rawAttempts)
        assertFalse(m.enabled)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertTrue(m.lease.geometryVerified)
        assertFalse(m.lease.restorationDeferred)
        assertEquals(listOf("write:false", "refresh:false", "refresh:false"), m.effects)
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        assertFalse(m.lease.sourceVisibilityRequired)
        assertEquals(listOf("write:false", "refresh:false", "refresh:false", "write:true", "refresh:true"), m.effects)
    }

    @Test
    fun ordinaryModeWriteFailureDoesNotRetryDisabledGeometry() {
        var enabled = true
        val failure = IllegalStateException("mode write failed before mutation")
        val effects = mutableListOf<String>()
        val lease = OwnedScreenReaderFoldingLease(
            readEnabled = { enabled },
            writeEnabled = { value ->
                effects += "write:$value"
                if (!value) throw failure
                enabled = value
            },
            refreshGeometry = { effects += "refresh:$enabled" },
        )
        val actual = runCatching { lease.reconcile(true) }.exceptionOrNull()
        org.junit.Assert.assertSame(failure, actual)
        assertTrue(enabled)
        assertTrue(lease.geometryVerified)
        assertFalse(lease.sourceVisibilityRequired)
        assertTrue(lease.restorationDeferred)
        // Only the verified prior geometry is refreshed: no second mode write
        // and no raw geometry attempt after the ordinary mode-write failure.
        assertEquals(listOf("write:false", "refresh:true"), effects)
    }

    @Test
    fun switchingOffAfterFailedAcquireCancelsDeferredRetryWithoutModelWrites() {
        val m = Model(true)
        m.onRefresh = { if (!m.enabled) error("synthetic layout failure") }
        val failure = runCatching { m.lease.reconcile(true) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(m.enabled)
        assertTrue(m.lease.restorationDeferred)
        val rollback = m.effects.toList()
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        assertFalse(m.lease.sourceVisibilityRequired)
        assertFalse("inactive screen reader must not keep a stale retry marker", m.lease.restorationDeferred)
        assertEquals(rollback, m.effects)
        m.lease.close()
        assertEquals(rollback, m.effects)
    }

    @Test
    fun failedExitInvalidationRollsBackToSourceUntilSuccessfulRetry() {
        val m = Model(true)
        m.lease.reconcile(true)
        m.onRefresh = { if (m.enabled) error("synthetic restore layout failure") }
        try {
            m.lease.reconcile(false)
            fail("synthetic failure must escape")
        } catch (expected: IllegalStateException) {
            assertEquals("synthetic restore layout failure", expected.message)
        }
        assertFalse(m.enabled)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertTrue(m.lease.restorationDeferred)
        m.onRefresh = {}
        m.lease.reconcile(false)
        assertEquals(listOf("write:false", "refresh:false", "write:true", "refresh:true", "write:false", "refresh:false",
            "write:true", "refresh:true"), m.effects)
        assertFalse(m.lease.sourceVisibilityRequired)
        m.lease.close()
        assertTrue(m.enabled)
    }

    @Test
    fun independentOwnersPreserveDifferentPriorStates() {
        val a = Model(true)
        val b = Model(false)
        a.lease.reconcile(true)
        b.lease.reconcile(true)
        a.lease.close()
        assertTrue(a.enabled)
        assertFalse(b.enabled)
        b.lease.close()
        assertFalse(b.enabled)
        assertTrue(b.effects.isEmpty())
    }

    @Test
    fun repeatedAcquireReassertsTemporaryPolicyButRestoresCapturedPriorState() {
        val m = Model(false)
        m.lease.reconcile(true)
        // A simulated external owner temporarily re-enabled this specific model.
        m.enabled = true
        m.lease.reconcile(true)
        assertFalse(m.enabled)
        m.lease.close()
        assertFalse(m.enabled)
        assertEquals(listOf("write:false", "refresh:false"), m.effects)
    }

    @Test
    fun conflictingRestoreRemainsSourceSafeUntilLaterOrdinaryActivity() {
        val m = Model(true)
        m.lease.reconcile(true)
        assertEquals(1, m.captures)
        m.conflict = true
        m.lease.reconcile(false)
        m.lease.reconcile(false)
        assertFalse(m.enabled)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertTrue(m.lease.restorationDeferred)
        assertFalse(m.lease.prepareLiveRelease())
        assertEquals(listOf("write:false", "refresh:false"), m.effects)
        m.conflict = false
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        assertFalse(m.lease.sourceVisibilityRequired)
        assertFalse(m.lease.restorationDeferred)
        assertTrue(m.lease.prepareLiveRelease())
        assertEquals(listOf("write:false", "refresh:false", "write:true", "refresh:true"), m.effects)
    }

    @Test
    fun reenteringScreenReaderDoesNotReleaseDeferredOriginalPolicy() {
        val m = Model(true)
        m.lease.reconcile(true)
        m.conflict = true
        m.lease.reconcile(false)
        m.lease.reconcile(true)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertFalse(m.lease.restorationDeferred)
        m.conflict = false
        assertFalse(m.enabled)
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        assertEquals(1, m.captures)
    }

    @Test
    fun externalReenableRecapturesLiveModelBeforeDisablingAgain() {
        val m = Model(true)
        m.lease.reconcile(true)
        m.enabled = true
        m.lease.reconcile(true)
        assertEquals(2, m.captures)
        assertFalse(m.enabled)
        m.conflict = true
        m.lease.reconcile(false)
        assertTrue(m.lease.restorationDeferred)
        assertFalse(m.enabled)
    }

    @Test
    fun onlyTerminalEditorDestructionMaySkipConflictingRestoration() {
        val m = Model(true)
        m.lease.reconcile(true)
        m.conflict = true
        m.lease.reconcile(false)
        assertFalse(m.lease.prepareLiveRelease())
        m.lease.close(editorIsBeingReleased = true)
        assertFalse(m.enabled)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertFalse(m.lease.restorationDeferred)
        m.conflict = false
        m.lease.reconcile(false)
        assertFalse(m.enabled)
        assertEquals(listOf("write:false", "refresh:false"), m.effects)
    }

    @Test
    fun failedLiveDetachKeepsTheOwnedLeaseRetryable() {
        val m = Model(true)
        m.lease.reconcile(true)
        m.onRefresh = { if (m.enabled) error("synthetic restore failure") }
        try {
            m.lease.prepareLiveRelease()
            fail("must reject live-detach on failed restoration")
        } catch (expected: IllegalStateException) {
            assertEquals("synthetic restore failure", expected.message)
        }
        assertFalse(m.enabled)
        assertTrue(m.lease.sourceVisibilityRequired)
        assertTrue(m.lease.restorationDeferred)
        m.onRefresh = {}
        m.lease.reconcile(false)
        assertTrue(m.enabled)
        assertTrue(m.lease.prepareLiveRelease())
    }

    @Test
    fun caretBoundariesAndSelectionHalfOpenOverlap() {
        assertFalse(blocksSafeFoldingRestoration(10, 20, 10, 10, 10))
        assertFalse(blocksSafeFoldingRestoration(10, 20, 20, 20, 20))
        assertFalse(blocksSafeFoldingRestoration(10, 20, 5, 5, 10))
        assertFalse(blocksSafeFoldingRestoration(10, 20, 25, 20, 25))
        assertTrue(blocksSafeFoldingRestoration(10, 20, 11, 11, 11))
        assertTrue(blocksSafeFoldingRestoration(10, 20, 25, 5, 25))
        assertTrue(blocksSafeFoldingRestoration(10, 20, 9, 9, 11))
        assertTrue(blocksSafeFoldingRestoration(10, 20, 21, 19, 22))
        assertFalse(blocksSafeFoldingRestoration(10, 10, 10, 9, 11))
    }
}
