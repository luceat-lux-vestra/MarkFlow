package com.algorist.markflow.editor.native

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.accessibility.ScreenReader

class NativePresentationConstructionFailureTest : BasePlatformTestCase() {
    fun testConstructorFailureDisposesRegisteredDocumentAndScreenReaderListeners() {
        myFixture.configureByText("construction-failure.md", "# failure\n")
        val editor = myFixture.editor
        var plannerCalls = 0
        val initialScreenReader = ScreenReader.isActive()
        val screenReaderLifetime = Disposer.newDisposable("construction failure screen reader lifetime witness")
        Disposer.register(testRootDisposable, screenReaderLifetime)
        var lifetimeNotifications = 0
        ScreenReader.addPropertyChangeListener(ScreenReader.SCREEN_READER_ACTIVE_PROPERTY, screenReaderLifetime) {
            lifetimeNotifications++
        }

        try {
            ScreenReader.setActive(!initialScreenReader)
            ScreenReader.setActive(initialScreenReader)
            assertEquals(2, lifetimeNotifications)

            NativePresentationController(
                editor = editor,
                planner = {
                    plannerCalls += 1
                    error("synthetic construction failure")
                },
                screenReaderListenerLifetime = screenReaderLifetime,
            )
            fail("synthetic planner failure must escape construction")
        } catch (failure: IllegalStateException) {
            assertEquals("synthetic construction failure", failure.message)
        } finally {
            ScreenReader.setActive(initialScreenReader)
        }
        assertEquals(1, plannerCalls)

        try {
            ScreenReader.setActive(!initialScreenReader)
            ScreenReader.setActive(initialScreenReader)
            assertEquals("failed construction must retire the global listener lifetime", 2, lifetimeNotifications)
        } finally {
            ScreenReader.setActive(initialScreenReader)
        }

        WriteCommandAction.runWriteCommandAction(project) {
            editor.document.insertString(editor.document.textLength, "after-failure\n")
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertEquals(
            "failed construction must not leave a DocumentListener that schedules another refresh",
            1,
            plannerCalls,
        )
    }
}
