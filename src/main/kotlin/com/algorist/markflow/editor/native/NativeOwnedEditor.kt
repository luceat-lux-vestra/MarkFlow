package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.Key

/**
 * Automatic MarkFlow edit gestures belong to the shell's exact Editor, even if its
 * presentation cannot attach. A sibling provider can share the same Markdown Document
 * without sharing this ownership marker.
 */
internal object NativeOwnedEditor {
    private val key = Key.create<Boolean>("com.algorist.markflow.native.editor.owner")

    fun register(editor: Editor) = editor.putUserData(key, true)

    fun unregister(editor: Editor) = editor.putUserData(key, null)

    fun owns(editor: Editor): Boolean = !editor.isDisposed && editor.getUserData(key) == true
}
