package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeArtifactDecodeHoldTest {
    private val artifact = DerivedRendererPresentationArtifact("image/png", "fixture", 1, 2)

    @Test
    fun firstTaskIsHeldAndSubmittedExactlyOnce() {
        val executor = mutableListOf<() -> Unit>()
        val hold = NativeArtifactDecodeHold { executor.add(it) }
        var calls = 0
        assertTrue(hold.capture("MERMAID", artifact) { calls++ })
        assertEquals(NativeArtifactDecodeHold.Witness("MERMAID", 1, 2), hold.witness)
        assertFalse(hold.capture("KATEX_DISPLAY", artifact) { calls += 10 })
        assertTrue(executor.isEmpty())
        assertTrue(runCatching { hold.acknowledgeStaleRejection() }.isFailure)
        hold.release()
        assertTrue(hold.released)
        assertFalse(hold.staleRejected)
        assertEquals(1, executor.size)
        assertEquals(0, calls)
        executor.single().invoke()
        assertEquals(1, calls)
        hold.acknowledgeStaleRejection()
        assertTrue(hold.staleRejected)
        assertTrue(runCatching { hold.acknowledgeStaleRejection() }.isFailure)
        assertTrue(runCatching { hold.release() }.isFailure)
        assertFalse(hold.capture("MERMAID", artifact) { calls++ })
    }

    @Test
    fun closeDropsUnconsumedProbeTaskAndDoesNotSubmitIt() {
        val executor = mutableListOf<() -> Unit>()
        val hold = NativeArtifactDecodeHold { executor.add(it) }
        assertTrue(hold.capture("MERMAID", artifact) {})
        hold.close()
        assertTrue(runCatching { hold.release() }.isFailure)
        assertTrue(runCatching { hold.acknowledgeStaleRejection() }.isFailure)
        assertFalse(hold.capture("MERMAID", artifact) {})
        assertTrue(executor.isEmpty())
    }

    @Test
    fun noWitnessCannotBeReleasedAndIndependentOwnersDoNotShareTasks() {
        val first = mutableListOf<() -> Unit>()
        val second = mutableListOf<() -> Unit>()
        val a = NativeArtifactDecodeHold { first.add(it) }
        val b = NativeArtifactDecodeHold { second.add(it) }
        assertTrue(runCatching { a.release() }.isFailure)
        assertTrue(a.capture("MERMAID", artifact) {})
        assertTrue(b.capture("KATEX_DISPLAY", artifact) {})
        a.release()
        assertEquals(1, first.size)
        assertTrue(second.isEmpty())
        b.release()
        assertEquals(1, second.size)
    }
}
