package com.algorist.markflow.editor.native

import com.intellij.openapi.progress.ProcessCanceledException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class NativePresentationDisposalStepsTest {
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
}
