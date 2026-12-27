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
