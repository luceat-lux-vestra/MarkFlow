package com.algorist.markflow.renderer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mocked owner contract: no renderer creation, JCEF, or actual service access. */
class RendererRuntimeOwnerTest {
    @Test
    fun liveRuntimeRemainsTheOnlyOwner() {
        val live = FakeRuntime(true)
        var providerCalls = 0
        val selected = retainOrReplaceRendererRuntime(live) { providerCalls++; FakeRuntime(true) }
        assertSame(live, selected)
        assertEquals(0, providerCalls)
        assertEquals(0, live.disposals)
    }

    @Test
    fun terminalRuntimeIsDisposedBeforeNextGenerationCreatesItsReplacement() {
        val retired = FakeRuntime(false)
        val replacement = FakeRuntime(true)
        var providerCalls = 0
        val selected = retainOrReplaceRendererRuntime(retired) {
            assertEquals(1, retired.disposals)
            providerCalls++
            replacement
        }
        assertSame(replacement, selected)
        assertTrue(requireNotNull(selected).acceptsRequests)
        assertEquals(1, providerCalls)
    }

    @Test
    fun disposalFailureRetainsOwnerAndNeverCreatesACompetingRealm() {
        val retired = FakeRuntime(false, throwOnDispose = true)
        var providerCalls = 0
        val selected = retainOrReplaceRendererRuntime(retired) { providerCalls++; FakeRuntime(true) }
        assertSame(retired, selected)
        assertFalse(requireNotNull(selected).acceptsRequests)
        assertEquals(0, providerCalls)
        assertEquals(1, retired.disposals)
    }

    @Test
    fun reentrantSelectionDuringRetirementCannotCreateARealmBeforeCleanupCompletes() {
        val retiring = FakeRuntime(false, canReplaceAfterRetirement = false)
        val replacement = FakeRuntime(true)
        var providerCalls = 0
        val provider = { providerCalls++; replacement }
        assertSame(retiring, retainOrReplaceRendererRuntime(retiring, provider))
        assertEquals(0, providerCalls)
        assertEquals(0, retiring.disposals)
        retiring.canReplaceAfterRetirement = true
        assertSame(replacement, retainOrReplaceRendererRuntime(retiring, provider))
        assertEquals(1, retiring.disposals)
        assertEquals(1, providerCalls)
    }

    @Test
    fun indeterminateCleanupStaysQuarantinedAcrossRepeatedOwnerSelection() {
        val quarantined = FakeRuntime(false, canReplaceAfterRetirement = false)
        var providerCalls = 0
        repeat(3) {
            assertSame(quarantined, retainOrReplaceRendererRuntime(quarantined) {
                providerCalls++
                FakeRuntime(true)
            })
        }
        assertFalse(quarantined.acceptsRequests)
        assertEquals(0, quarantined.disposals)
        assertEquals(0, providerCalls)
    }

    @Test
    fun unavailableReplacementIsRetainedForCleanupButCannotReceiveRequests() {
        val unavailable = FakeRuntime(false)
        val selected = retainOrReplaceRendererRuntime(null) { unavailable }
        assertSame(unavailable, selected)
        assertFalse(requireNotNull(selected).acceptsRequests)
        assertNull(retainOrReplaceRendererRuntime(unavailable, null))
        assertEquals(1, unavailable.disposals)
    }

    private class FakeRuntime(
        override val acceptsRequests: Boolean,
        private val throwOnDispose: Boolean = false,
        override var canReplaceAfterRetirement: Boolean = true,
    ) : DerivedRendererRuntime {
        var disposals = 0

        override fun render(request: DerivedRendererRuntimeRequest, callback: (DerivedRendererRuntimeResult) -> Unit) {
            error("owner test must not execute renderer")
        }

        override fun cancel(requestId: String) = Unit

        override fun dispose() {
            disposals++
            if (throwOnDispose) error("synthetic disposal failure")
        }
    }
}
