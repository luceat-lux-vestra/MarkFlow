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
        var owner: NativePresentationController? = null

        val lease = OwnedScreenReaderFoldingLease(
            readEnabled = { enabled },
            writeEnabled = { value ->
                enabled = value
                writes++
            },
            refreshGeometry = {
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

            val actual = runCatching { controller.dispose() }.exceptionOrNull()
            assertSame(expected, actual)
            assertTrue("the previous folding flag must already be restored", enabled)
            assertEquals(2, writes)
            assertEquals(1, restorationCalls)
            assertNull("failed cleanup must still clear the current plan", controller.currentPlan)
            val refresh = runCatching { controller.refreshNow() }.exceptionOrNull()
            assertEquals("native presentation controller is disposed", refresh?.message)

            controller.dispose()
            assertEquals("repeat disposal must not retry the same teardown", 1, restorationCalls)
            assertEquals(2, writes)

            ScreenReader.setActive(false)
            ScreenReader.setActive(true)
            assertEquals("global listener owner must remain released", 0, notifications)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
        } finally {
            owner?.let(Disposer::dispose)
            ScreenReader.setActive(initial)
        }
    }
}
