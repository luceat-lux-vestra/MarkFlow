package com.algorist.markflow.editor.native

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeFixtureUndoConfirmationTest {
    private fun matches(
        exactOwner: Boolean = true,
        title: String? = "Undo",
        messages: List<String> = listOf("Undo", "Undo Typing?"),
        buttons: List<String?> = listOf("Cancel", "OK"),
    ): Boolean = nativeFixtureUndoConfirmationMatches(
        exactOwner, title, "Undo", messages, "Undo Typing?", buttons, "OK", "Cancel",
    )

    @Test fun exactFixtureConfirmationInEitherButtonOrder() {
        assertTrue(matches())
        assertTrue(matches(messages = listOf("Undo Typing?"), buttons = listOf("OK", "Cancel")))
    }

    @Test fun rejectsOldOrOtherOwnerAndDifferentTitle() {
        assertFalse(matches(exactOwner = false))
        assertFalse(matches(title = "Confirm"))
        assertFalse(matches(title = null))
    }

    @Test fun rejectsWrongOrAmbiguousRenderedMessage() {
        assertFalse(matches(messages = listOf("Undo Another command?")))
        assertFalse(matches(messages = listOf("Undo Typing? Please confirm unrelated work")))
        assertFalse(matches(messages = listOf("Undo Typing?", "Undo Typing?")))
        assertFalse(matches(messages = listOf("Undo Typing?", "Unrelated additional message")))
        assertFalse(matches(messages = listOf("Undo")))
    }

    @Test fun rejectsWrongOrAmbiguousButtons() {
        assertFalse(matches(buttons = listOf("OK")))
        assertFalse(matches(buttons = listOf("OK", "OK", "Cancel")))
        assertFalse(matches(buttons = listOf("OK", "Cancel", "Apply")))
        assertFalse(matches(buttons = listOf("Continue", "Cancel")))
        assertFalse(matches(buttons = listOf("OK", null)))
    }
}
