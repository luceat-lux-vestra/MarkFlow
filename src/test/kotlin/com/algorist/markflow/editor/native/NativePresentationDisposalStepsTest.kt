package com.algorist.markflow.editor.native

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.progress.ProcessCanceledException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class NativePresentationDisposalStepsTest {
    @Test
    fun recoverableAccessibilityBoundaryDoesNotClassifyControlFlowOrUnexpectedErrorsAsLayout() {
        assertTrue(IllegalStateException("synthetic invalid geometry").isRecoverableNativeAccessibilityLayoutFailure())
        assertFalse(ProcessCanceledException().isRecoverableNativeAccessibilityLayoutFailure())
        assertFalse(CancellationException().isRecoverableNativeAccessibilityLayoutFailure())
        val controlMarker = object : IllegalStateException(), ControlFlowException {}
        assertFalse(controlMarker.isRecoverableNativeAccessibilityLayoutFailure())
        assertFalse(IllegalArgumentException().isRecoverableNativeAccessibilityLayoutFailure())
        assertFalse(LinkageError().isRecoverableNativeAccessibilityLayoutFailure())
    }

    @Test
    fun deferredLeaseFailuresReportOnlyAfterSourceCleanupAndCriticalOrOrdinaryFailuresEscape() {
        val layout = IllegalStateException("synthetic invalid geometry")
        val reports = mutableListOf<IllegalStateException>()
        var attempts = 0
        var sourceCleanups = 0
        repeat(2) {
            val success = reconcileNativeAccessibilityLease(
                reconcile = { attempts++; throw layout },
                revokeSource = { sourceCleanups++ },
                revokeAfterSuccess = true,
                reportRecoverableLayout = reports::add,
            )
            assertFalse(success)
        }
        assertEquals(2, attempts)
        assertEquals(2, sourceCleanups)
        assertEquals(listOf(layout, layout), reports)

        // Exactly the same lease exception outside an explicit deferred recovery
        // still escapes after source cleanup.
        val ordinary = runCatching {
            reconcileNativeAccessibilityLease(
                reconcile = { attempts++; throw layout },
                revokeSource = { sourceCleanups++ },
                revokeAfterSuccess = true,
                reportRecoverableLayout = null,
            )
        }.exceptionOrNull()
        assertSame(layout, ordinary)

        val critical = listOf(ProcessCanceledException(), CancellationException(), IllegalArgumentException(), LinkageError())
        critical.forEach { expected ->
            val actual = runCatching {
                reconcileNativeAccessibilityLease(
                    reconcile = { attempts++; throw expected },
                    revokeSource = { sourceCleanups++ },
                    revokeAfterSuccess = false,
                    reportRecoverableLayout = reports::add,
                )
            }.exceptionOrNull()
            assertSame(expected, actual)
        }
        assertEquals(7, attempts)
        assertEquals(7, sourceCleanups)
        assertEquals(listOf(layout, layout), reports)
    }

    @Test
    fun deferredLeaseRecoveryDoesNotHideSourceCleanupFailureEvenIfLayoutAlsoFails() {
        val reports = mutableListOf<IllegalStateException>()
        val sourceFailure = IllegalStateException("synthetic source-owner failure")
        val actual = runCatching {
            reconcileNativeAccessibilityLease(
                reconcile = {},
                revokeSource = { throw sourceFailure },
                revokeAfterSuccess = true,
                reportRecoverableLayout = reports::add,
            )
        }.exceptionOrNull()
        assertSame(sourceFailure, actual)
        assertTrue(reports.isEmpty())

        val layout = IllegalStateException("synthetic layout failure")
        val both = runCatching {
            reconcileNativeAccessibilityLease(
                reconcile = { throw layout },
                revokeSource = { throw sourceFailure },
                revokeAfterSuccess = false,
                reportRecoverableLayout = reports::add,
            )
        }.exceptionOrNull()
        assertSame(layout, both)
        assertArrayEquals(arrayOf(sourceFailure), layout.suppressed)
        assertTrue(reports.isEmpty())

        var cleanupCalled = false
        assertTrue(reconcileNativeAccessibilityLease(
            reconcile = {},
            revokeSource = { cleanupCalled = true },
            revokeAfterSuccess = false,
            reportRecoverableLayout = reports::add,
        ))
        assertFalse(cleanupCalled)
        assertTrue(reports.isEmpty())
    }

    @Test
    fun eachOwnerRunsOnceAndLaterRestoreFailureDoesNotMaskFirstFailure() {
        val steps = mutableListOf<String>()
        val first = IllegalStateException("initial owner failed")
        val later = IllegalArgumentException("folding restore failed")
        val actual = runCatching {
            completeNativePresentationDisposal(
                { steps += "first"; throw first },
                { steps += "next" },
                { steps += "restore"; throw later },
            )
        }.exceptionOrNull()
        assertEquals(listOf("first", "next", "restore"), steps)
        assertSame(first, actual)
        assertArrayEquals(arrayOf(later), first.suppressed)
    }

    @Test
    fun cancellationRemainsOriginalAndOtherOwnersAreStillReleased() {
        val cancelled = ProcessCanceledException()
        val later = IllegalStateException("restore failed")
        val steps = mutableListOf<Int>()
        val actual = runCatching {
            completeNativePresentationDisposal(
                { steps += 1; throw cancelled },
                { steps += 2; throw later },
                { steps += 3 },
            )
        }.exceptionOrNull()
        assertSame(cancelled, actual)
        assertArrayEquals(arrayOf(later), cancelled.suppressed)
        assertEquals(listOf(1, 2, 3), steps)
    }

    @Test
    fun laterCancellationIsNeverHiddenInsideLoggedOrdinaryFailure() {
        val ordinary = IllegalStateException("initial cleanup failure")
        val cancelled = ProcessCanceledException()
        val steps = mutableListOf<Int>()
        val actual = runCatching {
            completeNativePresentationDisposal(
                { steps += 1; throw ordinary },
                { steps += 2; throw cancelled },
                { steps += 3 },
            )
        }.exceptionOrNull()
        assertSame(cancelled, actual)
        assertArrayEquals(arrayOf(ordinary), cancelled.suppressed)
        assertEquals(listOf(1, 2, 3), steps)
    }

    @Test
    fun laterFatalErrorIsNeverConvertedToRecoverableOrdinaryFailure() {
        val ordinary = IllegalStateException("initial cleanup failure")
        val fatal = LinkageError("synthetic fatal cleanup")
        var reached = false
        val actual = runCatching {
            completeNativePresentationDisposal(
                { throw ordinary },
                { throw fatal },
                { reached = true },
            )
        }.exceptionOrNull()
        assertSame(fatal, actual)
        assertArrayEquals(arrayOf(ordinary), fatal.suppressed)
        assertEquals(true, reached)
    }

    @Test
    fun backendCancellationRevokesEverySelectedRequestBeforeAnySynchronousCallback() {
        val pending = linkedMapOf("one" to true, "two" to true, "other" to false)
        val cancelled = ProcessCanceledException()
        val attempts = mutableListOf<String>()
        val actual = runCatching {
            revokeNativeRendererRequests(pending, { it }) {
                attempts += it
                assertEquals(mapOf("other" to false), pending)
                if (it == "one") throw cancelled
            }
        }.exceptionOrNull()
        assertSame(cancelled, actual)
        assertEquals(listOf("one", "two"), attempts)
        assertEquals(mapOf("other" to false), pending)
    }

    @Test
    fun backendFatalFailureEscapesAndOrdinaryOptionalCancellationFailureDoesNotSkipRequests() {
        val pending = linkedMapOf("ordinary" to true, "fatal" to true, "last" to true)
        val fatal = LinkageError("synthetic cancellation error")
        val attempts = mutableListOf<String>()
        val actual = runCatching {
            revokeNativeRendererRequests(pending, { it }) {
                attempts += it
                assertEquals(emptyMap<String, Boolean>(), pending)
                when (it) {
                    "ordinary" -> error("synthetic optional runtime failure")
                    "fatal" -> throw fatal
                }
            }
        }.exceptionOrNull()
        assertSame(fatal, actual)
        assertEquals(listOf("ordinary", "fatal", "last"), attempts)
        assertEquals(emptyMap<String, Boolean>(), pending)
    }

    @Test
    fun repeatedThrowableDoesNotCauseSelfSuppressionOrSkipLaterCleanup() {
        val repeated = IllegalStateException("same instance")
        var reached = false
        val actual = runCatching {
            completeNativePresentationDisposal(
                { throw repeated },
                { throw repeated },
                { reached = true },
            )
        }.exceptionOrNull()
        assertSame(repeated, actual)
        assertEquals(0, repeated.suppressed.size)
        assertEquals(true, reached)
    }

    @Test
    fun ownedCleanupRetainsOnlyFailedExactEntriesAndContinuesIndependentOwners() {
        val first = Any()
        val second = Any()
        val third = Any()
        val owned = linkedMapOf("first" to first, "second" to second, "third" to third)
        val ordinary = IllegalStateException("interrupted owned cleanup")
        val cancellation = ProcessCanceledException()
        val attempts = mutableListOf<Any>()
        val thrown = runCatching {
            completeNativePresentationCleanup(owned.keys.toList()) { key ->
                owned.retireNativeOwnedEntry(key) { entry ->
                    attempts += entry
                    when (key) {
                        "first" -> throw ordinary
                        "third" -> throw cancellation
                        else -> Unit
                    }
                }
            }
        }.exceptionOrNull()
        assertSame(cancellation, thrown)
        assertArrayEquals(arrayOf(ordinary), cancellation.suppressed)
        assertEquals(listOf(first, second, third), attempts)
        assertSame(first, owned["first"])
        assertSame(third, owned["third"])
        assertFalse(owned.containsKey("second"))

        attempts.clear()
        completeNativePresentationCleanup(owned.keys.toList()) { key ->
            owned.retireNativeOwnedEntry(key) { attempts += it }
        }
        assertEquals(listOf(first, third), attempts)
        assertTrue(owned.isEmpty())
    }

    @Test
    fun successfulExactCleanupCannotDropAReplacementOwnerInstalledByCallback() {
        val former = Any()
        val replacement = Any()
        val owned = linkedMapOf("same" to former)
        owned.retireNativeOwnedEntry("same") {
            assertSame(former, it)
            owned["same"] = replacement
        }
        assertSame(replacement, owned["same"])
    }
}
