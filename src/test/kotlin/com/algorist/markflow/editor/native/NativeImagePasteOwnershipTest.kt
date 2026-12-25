package com.algorist.markflow.editor.native

import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.util.UserDataHolderBase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class NativeImagePasteOwnershipTest {
    @Test
    fun ownershipIsPerEditorEvenForTwoViewsOfOneDocument() {
        val shared = stub(Document::class.java) { name, _ -> error("Unexpected call: $name") }
        val markFlow = TestEditor(shared)
        val platform = TestEditor(shared)
        assertSame(markFlow.instance.document, platform.instance.document)
        NativeOwnedEditor.register(markFlow.instance)

        assertTrue(NativeOwnedEditor.owns(markFlow.instance))
        assertFalse(NativeOwnedEditor.owns(platform.instance))
        markFlow.disposed = true
        assertFalse(NativeOwnedEditor.owns(markFlow.instance))
        markFlow.disposed = false
        NativeOwnedEditor.unregister(markFlow.instance)
        assertFalse(NativeOwnedEditor.owns(markFlow.instance))
    }

    @Test
    fun ordinaryEditorIsDeclinedBeforeReadingClipboardAcrossAllEntrypoints() {
        val shared = stub(Document::class.java) { name, _ -> error("Unexpected call: $name") }
        val platform = TestEditor(shared).instance
        val context = DataContext { id ->
            check(id == CommonDataKeys.EDITOR.name) { "Foreign editor requested action data: $id" }
            platform
        }
        val provider = NativeImageImportPasteProvider()

        assertFalse(provider.isPasteEnabled(context))
        assertFalse(provider.isPastePossible(context))
        provider.performPaste(context)
    }

    @Test
    fun acceptedDropOnDisposedEditorRemainsConsumedWithoutReadingSource() {
        val shared = stub(DocumentEx::class.java) { name, _ -> error("Unexpected call: $name") }
        val owned = TestEditor(shared)
        NativeOwnedEditor.register(owned.instance)
        val target = NativeImageDropTarget(owned.instance, shared, 7L, 5, 0)
        owned.disposed = true
        assertTrue(NativeImageFileDropHandler().completeAcceptedDrop(target, emptyList()))
    }

    @Test
    fun acceptedDropOnLiveEditorWithRevokedOwnershipDelegatesWithoutReadingSource() {
        val shared = stub(DocumentEx::class.java) { name, _ -> error("Unexpected call: $name") }
        val owned = TestEditor(shared)
        NativeOwnedEditor.register(owned.instance)
        val target = NativeImageDropTarget(owned.instance, shared, 7L, 5, 0)
        NativeOwnedEditor.unregister(owned.instance)
        assertFalse(NativeImageFileDropHandler().completeAcceptedDrop(target, emptyList()))
    }

    @Test
    fun acceptedDropTargetRejectsChangedStampOrRestoredStampWithAdvancedSequence() {
        var stamp = 7L
        var sequence = 5
        val shared = stub(DocumentEx::class.java) { name, _ ->
            when (name) {
                "getModificationStamp" -> stamp
                "getModificationSequence" -> sequence
                else -> error("Unexpected call: $name")
            }
        }
        val owned = TestEditor(shared)
        NativeOwnedEditor.register(owned.instance)
        val target = NativeImageDropTarget(owned.instance, shared, stamp, sequence, 1)
        assertTrue(target.matches())
        stamp++
        sequence++
        assertFalse(target.matches())
        // IntelliJ Undo can restore the captured stamp, but not its modification sequence.
        stamp--
        sequence++
        assertFalse(target.matches())
    }

    private class TestEditor(document: Document) {
        var disposed = false
        private val data = UserDataHolderBase()
        val instance = stub(Editor::class.java) { name, args ->
            when (name) {
                "getDocument" -> document
                "isDisposed" -> disposed
                "getUserData", "putUserData" -> Editor::class.java.methods.single { it.name == name }
                    .invoke(data, *args)
                else -> error("Unexpected editor call: $name")
            }
        }
    }

    companion object {
        private fun <T> stub(type: Class<T>, handle: (String, Array<out Any?>) -> Any?): T =
            type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                handle(method.name, args.orEmpty())
            })
    }
}
