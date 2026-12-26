package com.algorist.markflow.renderer.jcef

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JcefReadyRequestDeadlinesTest {
    @Test
    fun monotonicDeadlineUsesOriginalDispatchAndExpiresAtExactBoundary() {
        var now = 0L
        val deadlines = JcefReadyRequestDeadlines(10) { now }
        assertTrue(deadlines.start("first"))
        assertEquals(10, deadlines.nextDelayMillis())
        now = 9_000_001L
        assertEquals(1, deadlines.nextDelayMillis())
        assertFalse(deadlines.expired("first"))
        // Restarting the same identity cannot extend the original dispatch deadline.
        assertFalse(deadlines.start("first"))
        assertTrue(deadlines.start("second"))
        now = 10_000_000L
        assertTrue(deadlines.expired("first"))
        assertTrue(deadlines.anyExpired())
        assertFalse(deadlines.expired("second"))
        deadlines.remove("first")
        assertFalse(deadlines.contains("first"))
        assertEquals(10, deadlines.nextDelayMillis())
        assertFalse(deadlines.anyExpired())
        now = 19_000_001L
        assertTrue(deadlines.anyExpired())
    }

    @Test
    fun cancelAndRetirementClearDeadlineStateBeforeLateCallbacks() {
        var now = 0L
        val deadlines = JcefReadyRequestDeadlines(10) { now }
        assertTrue(deadlines.start("cancel"))
        assertTrue(deadlines.start("terminal"))
        deadlines.remove("cancel")
        now = 10_000_001L
        assertFalse(deadlines.expired("cancel"))
        assertTrue(deadlines.expired("terminal"))
        deadlines.clear()
        assertFalse(deadlines.anyExpired())
        assertNull(deadlines.nextDelayMillis())
        assertFalse(deadlines.contains("terminal"))
        assertTrue(deadlines.start("new-generation"))
        assertFalse(deadlines.expired("new-generation"))
    }

    @Test
    fun nanoTimeWrapDoesNotExtendAnOrdinaryShortDeadline() {
        var now = Long.MAX_VALUE - 5_000_000L
        val deadlines = JcefReadyRequestDeadlines(10) { now }
        assertTrue(deadlines.start("wrap"))
        now += 9_000_000L
        assertFalse(deadlines.expired("wrap"))
        assertEquals(1, deadlines.nextDelayMillis())
        now += 1_000_000L
        assertTrue(deadlines.expired("wrap"))
    }

    @Test
    fun responseDecisionDistinguishesHealthyTimeoutStallIdentityAndLateDelivery() {
        var now = 0L
        val deadlines = JcefReadyRequestDeadlines(10) { now }
        assertTrue(deadlines.start("active"))
        assertEquals(
            JcefReadyResponseDisposition.COMPLETE,
            readyResponseDisposition(deadlines, "active", true, true, "failure", "TIMEOUT"),
        )
        assertEquals(
            JcefReadyResponseDisposition.COMPLETE,
            readyResponseDisposition(deadlines, "active", false, true, "failure", "BACKEND_STALLED"),
        )
        assertEquals(
            JcefReadyResponseDisposition.COMPLETE,
            readyResponseDisposition(deadlines, "active", true, false, "failure", "BACKEND_STALLED"),
        )
        assertEquals(
            JcefReadyResponseDisposition.RETIRE_STALLED,
            readyResponseDisposition(deadlines, "active", true, true, "failure", "BACKEND_STALLED"),
        )
        assertEquals(
            JcefReadyResponseDisposition.IGNORE,
            readyResponseDisposition(deadlines, "obsolete", true, true, "failure", "BACKEND_STALLED"),
        )
        now = 10_000_000L
        assertEquals(
            JcefReadyResponseDisposition.RETIRE_TIMEOUT,
            readyResponseDisposition(deadlines, "active", true, true, "success", null),
        )
        deadlines.clear()
        assertEquals(
            JcefReadyResponseDisposition.IGNORE,
            readyResponseDisposition(deadlines, "active", true, true, "success", null),
        )
    }

    @Test
    fun timelyResponseCannotBypassOverdueSharedRealmRetirement() {
        var now = 0L
        val deadlines = JcefReadyRequestDeadlines(10) { now }
        assertTrue(deadlines.start("old"))
        now = 9_000_000L
        assertTrue(deadlines.start("recent"))
        now = 10_000_000L // EDT timer delayed; old expired but recent has 9 ms left
        assertTrue(deadlines.expired("old"))
        assertFalse(deadlines.expired("recent"))
        assertEquals(
            JcefReadyResponseDisposition.RETIRE_TIMEOUT,
            readyResponseDisposition(deadlines, "recent", true, true, "success", null),
        )
        deadlines.clear()
        assertEquals(
            JcefReadyResponseDisposition.IGNORE,
            readyResponseDisposition(deadlines, "recent", true, true, "success", null),
        )
    }

    @Test
    fun retirementCompletesRemainingCallbacksAndCleanupEvenWhenAConsumerThrows() {
        val trace = mutableListOf<String>()
        completeRendererRetirement(
            completions = listOf(
                { trace += "first"; error("consumer failure") },
                { trace += "second" },
                { trace += "third" },
            ),
            onCallbackFailure = { failure ->
                trace += failure.javaClass.simpleName
                error("diagnostic failure cannot interrupt cleanup either")
            },
            cleanup = { trace += "cleanup" },
        )
        assertEquals(listOf("first", "IllegalStateException", "second", "third", "cleanup"), trace)
    }
}
