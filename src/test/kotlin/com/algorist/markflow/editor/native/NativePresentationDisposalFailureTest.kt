package com.algorist.markflow.editor.native

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.accessibility.ScreenReader

class NativePresentationDisposalFailureTest : BasePlatformTestCase() {
    fun testFailedFoldingRestoreLeavesActualControllerTerminalWithoutRepeatedCleanup() {
        verifyFailedRestore(IllegalStateException("synthetic restore geometry failure"))
    }

    fun testCancelledFoldingRestorePropagatesOriginalCancellationAndLeavesOwnerTerminal() {
        verifyFailedRestore(ProcessCanceledException())
    }

    private fun verifyFailedRestore(expected: Throwable) {
        myFixture.configureByText("screen-reader-disposal.md", "# heading\n\nplain text\n")
        val editor = myFixture.editor
        val source = editor.document.text
        val stamp = editor.document.modificationStamp
        val initial = ScreenReader.isActive()
        val lifetime = Disposer.newDisposable("native disposal failure witness")
        Disposer.register(testRootDisposable, lifetime)
        var notifications = 0
        var enabled = true
        var writes = 0
        var restorationCalls = 0
        val foldingEffects = mutableListOf<String>()
        var owner: NativePresentationController? = null

        val lease = OwnedScreenReaderFoldingLease(
            readEnabled = { enabled },
            writeEnabled = { value ->
                enabled = value
                writes++
                foldingEffects += "write:$value"
            },
            refreshGeometry = {
                foldingEffects += "refresh:$enabled"
                if (enabled) {
                    restorationCalls++
                    throw expected
                }
            },
        )

        try {
            ScreenReader.setActive(true)
            ScreenReader.addPropertyChangeListener(ScreenReader.SCREEN_READER_ACTIVE_PROPERTY, lifetime) {
                notifications++
            }
            val controller = NativePresentationController(
                editor = editor,
                screenReaderListenerLifetime = lifetime,
                screenReaderFoldingLease = lease,
            )
            owner = controller
            assertNotNull(controller.currentPlan)
            assertFalse(enabled)
            assertEquals(1, writes)
            assertEquals(0, restorationCalls)
            assertEquals(listOf("write:false", "refresh:false"), foldingEffects)

            val actual = runCatching { controller.dispose() }.exceptionOrNull()
            assertSame(expected, actual)
            // Enabling folding is not a successful restoration until geometry
            // refresh succeeds. Retain source visibility when that refresh fails,
            // including cancellation. Live detach preflight is tested separately.
            assertFalse("failed restore must roll back to the source-safe disabled flag", enabled)
            assertTrue("failed restore must require source visibility", lease.sourceVisibilityRequired)
            assertTrue("failed restore must remain deferred", lease.restorationDeferred)
            assertEquals(3, writes)
            assertEquals(1, restorationCalls)
            val expectedEffects = listOf("write:false", "refresh:false", "write:true", "refresh:true",
                "write:false", "refresh:false")
            assertEquals("rollback must refresh the disabled geometry", expectedEffects, foldingEffects)
            assertNull("failed cleanup must still clear the current plan", controller.currentPlan)
            val refresh = runCatching { controller.refreshNow() }.exceptionOrNull()
            assertEquals("native presentation controller is disposed", refresh?.message)

            controller.dispose()
            assertEquals("repeat disposal must not retry the same teardown", 1, restorationCalls)
            assertEquals(3, writes)
            assertEquals(expectedEffects, foldingEffects)

            ScreenReader.setActive(false)
            ScreenReader.setActive(true)
            assertEquals("global listener owner must remain released", 0, notifications)
            assertFalse("released listener must not retry folding restoration", enabled)
            assertEquals(expectedEffects, foldingEffects)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
        } finally {
            owner?.let(Disposer::dispose)
            ScreenReader.setActive(initial)
        }
    }
}
