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
        val effects = mutableListOf<String>()
        var onRefresh: () -> Unit = {}
        val lease = OwnedScreenReaderFoldingLease(
            readEnabled = { enabled },
            writeEnabled = {
                check(depth == 0) { "nested folding state mutation" }
                enabled = it
                effects += "write:$it"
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
        assertEquals(listOf("write:false", "refresh:false", "write:true", "refresh:true"), m.effects)
        m.onRefresh = {}
        m.lease.reconcile(true)
        assertFalse(m.enabled)
        m.lease.close()
        assertTrue(m.enabled)
    }

    @Test
    fun failedExitInvalidationIsOwedUntilRetryEvenAfterFlagWasRestored() {
        val m = Model(true)
        m.lease.reconcile(true)
        m.onRefresh = { if (m.enabled) error("synthetic restore layout failure") }
        try {
            m.lease.reconcile(false)
            fail("synthetic failure must escape")
        } catch (expected: IllegalStateException) {
            assertEquals("synthetic restore layout failure", expected.message)
        }
        assertTrue(m.enabled)
        m.onRefresh = {}
        m.lease.reconcile(false)
        assertEquals(listOf("write:false", "refresh:false", "write:true", "refresh:true", "refresh:true"), m.effects)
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
}
