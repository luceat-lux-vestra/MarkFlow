package com.algorist.markflow.editor.native

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingModelEx

/**
 * Lease the folding visibility mode of one owned editor, never its regions.
 * The previous policy is restored on exit or owner disposal; no folding callback is registered.
 */
internal class OwnedScreenReaderFoldingLease(
    private val readEnabled: () -> Boolean,
    private val writeEnabled: (Boolean) -> Unit,
    private val refreshGeometry: () -> Unit,
    private val assertOwnerThread: () -> Unit = {},
) {
    private var previousEnabled: Boolean? = null
    private var geometryDirty = false
    private var draining = false
    private var requestedMode: Boolean? = null
    private var closing = false
    private var closed = false

    fun reconcile(screenReaderActive: Boolean) {
        assertOwnerThread()
        if (closing || closed) return
        requestedMode = screenReaderActive
        drain()
    }

    fun close() {
        assertOwnerThread()
        if (closed) return
        closing = true
        requestedMode = false
        drain()
    }

    private fun drain() {
        // A synchronous layout listener may request the same mode. Complete the current
        // operation first; never nest model writes/rebuilds or enter a folding batch.
        if (draining) return
        draining = true
        try {
            repeat(4) {
                val mode = if (closing) false else requestedMode ?: return
                requestedMode = null
                if (mode) acquire() else restore()
                if (closing && !mode) {
                    closed = true
                    return
                }
                if (requestedMode == null && !closing) return
            }
            // A pathological synchronous mode churn must not strand the model lease.
            requestedMode = null
            restore()
            error("owned screen reader folding mode did not settle")
        } finally {
            draining = false
        }
    }

    private fun acquire() {
        if (previousEnabled == null) previousEnabled = readEnabled()
        try {
            applyEnabled(false)
        } catch (failure: Throwable) {
            try {
                restore()
            } catch (restorationFailure: Throwable) {
                failure.addSuppressed(restorationFailure)
            }
            throw failure
        }
    }

    private fun restore() {
        val prior = previousEnabled ?: return
        applyEnabled(prior)
        previousEnabled = null
    }

    private fun applyEnabled(enabled: Boolean) {
        if (readEnabled() != enabled) {
            geometryDirty = true
            writeEnabled(enabled)
        }
        // A failed invalidate remains owed even if the flag was already written.
        if (geometryDirty) {
            refreshGeometry()
            geometryDirty = false
        }
    }

    companion object {
        /** Only the production owned-editor attachment calls this adapter. */
        fun forOwnedEditor(editor: Editor): OwnedScreenReaderFoldingLease? {
            val nativeEditor = editor as? EditorEx ?: return null
            val model = nativeEditor.foldingModel as? FoldingModelEx ?: return null
            return OwnedScreenReaderFoldingLease(
                readEnabled = { model.isFoldingEnabled },
                writeEnabled = model::setFoldingEnabled,
                refreshGeometry = {
                    model.rebuild()
                    // A flag/rebuild alone leaves cached caret geometry stale. Refresh
                    // this owned editor through its maintained API without moving carets
                    // or editing folds. Previously hidden long lines may still need
                    // ordinary caret navigation before the platform recomputes soft wraps.
                    nativeEditor.reinitSettings()
                    nativeEditor.repaint(0, nativeEditor.document.textLength)
                    nativeEditor.contentComponent.revalidate()
                    nativeEditor.component.revalidate()
                },
                assertOwnerThread = { ApplicationManager.getApplication().assertIsDispatchThread() },
            )
        }
    }
}
