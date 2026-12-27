package com.algorist.markflow.editor.native

import com.algorist.markflow.file.MarkFlowFileSupport
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.util.EditorUtil
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.util.ui.update.Activatable
import com.intellij.util.ui.update.UiNotifyConnector
import org.jdom.Element
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JComponent
import kotlin.math.abs

/** #563 production MarkFlow-owned native FileEditor; IntelliJ Document remains sole source authority. */
class MarkFlowOwnedNativeFileEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean =
        MarkFlowFileSupport.isMarkFlowTarget(file)

    override fun acceptRequiresReadAction(): Boolean = false

    override fun createEditor(project: Project, file: VirtualFile): TextEditor {
        return MarkFlowOwnedNativeFileEditor(project, file)
    }

    override fun getEditorTypeId(): String = EDITOR_TYPE_ID

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.PLACE_BEFORE_DEFAULT_EDITOR

    // Use the maintained 263 API directly. Preserve the platform's missing-file
    // NO_STATE behavior: a file-independent coordinate payload is not permission
    // to retain history for a backing file that could not be resolved.
    override fun readState(sourceElement: Element, project: Project, file: Lazy<VirtualFile?>): FileEditorState =
        if (file.value == null) FileEditorState.NO_STATE else readOwnedState(sourceElement)

    override fun writeState(state: FileEditorState, project: Project, targetElement: Element) {
        val owned = state as? MarkFlowOwnedNativeFileEditorState ?: return
        // A reused target must not retain old owned coordinates when the current owned state is invalid.
        targetElement.removeChildren(STATE_ELEMENT)
        if (!owned.hasValidCoordinates()) return
        val child = Element(STATE_ELEMENT)
            .setAttribute("version", STATE_VERSION)
            .setAttribute("caret-offset", owned.caretOffset.toString())
            .setAttribute("selection-start", owned.selectionStart.toString())
            .setAttribute("selection-end", owned.selectionEnd.toString())
            .setAttribute("vertical-scroll-offset", owned.verticalScrollOffset.toString())
            .setAttribute("caret-line", owned.caretLine.toString())
        targetElement.addContent(child)
    }

    private fun readOwnedState(sourceElement: Element): FileEditorState {
        val child = sourceElement.getChildren(STATE_ELEMENT).singleOrNull() ?: return FileEditorState.INSTANCE
        if (child.getAttributeValue("version") != STATE_VERSION) return FileEditorState.INSTANCE
        fun coordinate(name: String): Int? = child.getAttributeValue(name)?.toIntOrNull()

        val state = MarkFlowOwnedNativeFileEditorState(
            caretOffset = coordinate("caret-offset") ?: return FileEditorState.INSTANCE,
            selectionStart = coordinate("selection-start") ?: return FileEditorState.INSTANCE,
            selectionEnd = coordinate("selection-end") ?: return FileEditorState.INSTANCE,
            verticalScrollOffset = coordinate("vertical-scroll-offset") ?: return FileEditorState.INSTANCE,
            caretLine = coordinate("caret-line") ?: return FileEditorState.INSTANCE,
        )
        return if (state.hasValidCoordinates()) state else FileEditorState.INSTANCE
    }

    companion object {
        const val EDITOR_TYPE_ID = "markflow-owned-native"
        private const val STATE_ELEMENT = "markflow-editor-state"
        private const val STATE_VERSION = "1"
    }
}

/**
 * Production-ready MarkFlow-owned native editor shell.
 *
 * Source authority remains FileDocumentManager's Document. This class owns only its native Editor,
 * FileEditor state and the MarkFlow presentation attachment registered through the explicit owned
 * lifecycle boundary.
 */
internal class MarkFlowOwnedNativeFileEditor(
    project: Project,
    private val file: VirtualFile,
    planner: (ProjectionSnapshot) -> NativeProjectionPlan = NativeMarkdownProjectionPlanner::plan,
) : UserDataHolderBase(), TextEditor {
    private val document = requireNotNull(FileDocumentManager.getInstance().getDocument(file)) {
        "No authoritative Document for ${file.path}"
    }
    private val editor: Editor = EditorFactory.getInstance().createEditor(document, project, file, false)
    private val propertyChanges = PropertyChangeSupport(this)
    private var disposed = false
    private var presentationAttached = false
    private var pendingVerticalScrollOffset: Int? = null
    private var viewportRestoreRegistration: ViewportRestoreRegistration? = null

    private class ViewportRestoreRegistration {
        var connector: UiNotifyConnector? = null

        fun disposeConnector() {
            val current = connector
            connector = null
            if (current != null) Disposer.dispose(current)
        }
    }

    init {
        ApplicationManager.getApplication().assertIsDispatchThread()
        liveEditors.incrementAndGet()
        try {
            presentationAttached = NativeMarkFlowProductionLifecycle.attachOwned(editor, planner)
            NativeImagePasteOwner.register(editor)
        } catch (failure: Throwable) {
            val cleanup = runCatching { dispose() }.exceptionOrNull()
            throw if (cleanup == null) failure else combineNativePresentationFailures(failure, cleanup)
        }
    }

    override fun getEditor(): Editor = editor

    override fun getComponent(): JComponent = editor.component

    override fun getPreferredFocusedComponent(): JComponent = editor.contentComponent

    override fun getName(): String = "MarkFlow"

    override fun getFile(): VirtualFile = file

    override fun getState(level: FileEditorStateLevel): FileEditorState {
        val caret = editor.caretModel.primaryCaret
        // A column-mode selection can span virtual columns without selecting any document text.
        // State v1 stores document offsets only; keep the caret and scroll, not a zero-length range.
        val start = if (caret.hasSelection()) caret.selectionStart else -1
        val end = if (start >= 0) caret.selectionEnd else -1
        return MarkFlowOwnedNativeFileEditorState(
            caretOffset = caret.offset,
            selectionStart = if (start < end) start else -1,
            selectionEnd = if (start < end) end else -1,
            // The platform may save a still-hidden tab before its first-show callback.
            verticalScrollOffset = pendingVerticalScrollOffset ?: editor.scrollingModel.verticalScrollOffset,
            caretLine = caret.logicalPosition.line,
        )
    }

    override fun setState(state: FileEditorState) {
        val owned = state as? MarkFlowOwnedNativeFileEditorState ?: return
        val maxOffset = editor.document.textLength
        val caretOffset = owned.caretOffset.coerceIn(0, maxOffset)
        editor.caretModel.primaryCaret.moveToOffset(caretOffset)
        if (owned.selectionStart >= 0 && owned.selectionEnd >= owned.selectionStart) {
            editor.selectionModel.setSelection(
                owned.selectionStart.coerceIn(0, maxOffset),
                owned.selectionEnd.coerceIn(0, maxOffset),
            )
        } else {
            editor.selectionModel.removeSelection()
        }
        pendingVerticalScrollOffset = owned.verticalScrollOffset.coerceAtLeast(0)
        // The 263 EditorComposite restores state before attaching and laying out
        // the editor UI. Match its bundled TextEditorProvider first-show behavior:
        // a scroll applied while hidden can be displaced by the initial layout.
        cancelViewportRestoreRegistration()
        if (ApplicationManager.getApplication().isUnitTestMode) {
            restorePendingViewport()
        } else {
            registerViewportRestore()
        }
    }

    private fun registerViewportRestore() {
        // IDEA 263's UiNotifyConnector supports platform force-show notifications.
        // installOn delivers an initial show/hide synchronously before returning,
        // then defers subsequent hierarchy events. Publish ownership before setup:
        // a visible editor may consume the restore immediately, or re-enter setState.
        val registration = ViewportRestoreRegistration()
        viewportRestoreRegistration = registration
        val connector = UiNotifyConnector.installOn(editor.contentComponent, object : Activatable {
            override fun showNotify() {
                if (viewportRestoreRegistration !== registration) return
                viewportRestoreRegistration = null
                try {
                    restorePendingViewport()
                } finally {
                    registration.disposeConnector()
                }
            }
        }, true)
        if (viewportRestoreRegistration === registration) {
            registration.connector = connector
        } else {
            // The initial notification consumed or superseded this registration.
            // Do not retain or register a completed connector after setup returns.
            Disposer.dispose(connector)
        }
    }

    private fun cancelViewportRestoreRegistration() {
        val registration = viewportRestoreRegistration
        viewportRestoreRegistration = null
        registration?.disposeConnector()
    }

    private fun restorePendingViewport() {
        val offset = pendingVerticalScrollOffset ?: return
        pendingVerticalScrollOffset = null
        if (disposed || editor.isDisposed) return
        // Preserve callers' existing animation state; restore the exact offset
        // in the laid-out viewport rather than starting a competing animation.
        EditorUtil.runWithAnimationDisabled(editor) {
            editor.scrollingModel.scrollVertically(offset)
        }
    }

    override fun isModified(): Boolean = FileDocumentManager.getInstance().isDocumentUnsaved(document)

    override fun isValid(): Boolean = !disposed && file.isValid && !editor.isDisposed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        propertyChanges.addPropertyChangeListener(listener)
    }

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        propertyChanges.removePropertyChangeListener(listener)
    }

    override fun canNavigateTo(navigatable: Navigatable): Boolean = false

    override fun navigateTo(navigatable: Navigatable) = Unit

    override fun dispose() {
        if (disposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        disposed = true
        pendingVerticalScrollOffset = null
        // Every teardown step is attempted, particularly final editor release.
        // The terminal folding-lease path is valid only because this owner then
        // destroys its exact editor even when an earlier cleanup throws.
        completeNativePresentationDisposal(
            { cancelViewportRestoreRegistration() },
            { NativeImagePasteOwner.unregister(editor) },
            {
                if (presentationAttached) {
                    presentationAttached = false
                    NativeMarkFlowProductionLifecycle.releaseOwned(editor, editorBeingReleased = true)
                }
            },
            {
                if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
                check(editor.isDisposed) { "owned native editor release did not dispose the exact editor" }
            },
            // A failed platform release must not make a still-live editor disappear
            // from diagnostics. Count down only after actual editor disposal.
            { if (editor.isDisposed) liveEditors.decrementAndGet() },
        )
    }

    companion object {
        private val liveEditors = AtomicInteger(0)

        internal val liveEditorCountForDiagnostics: Int
            get() = liveEditors.get()

        internal val livePresentationOwnerCountForDiagnostics: Int
            get() = NativeMarkFlowProductionLifecycle.liveOwnedControllerCountForDiagnostics
    }
}

internal data class MarkFlowOwnedNativeFileEditorState(
    val caretOffset: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
    val verticalScrollOffset: Int,
    val caretLine: Int = -1,
) : FileEditorState {
    internal fun hasValidCoordinates(): Boolean =
        caretOffset >= 0 && verticalScrollOffset >= 0 && caretLine >= -1 &&
            ((selectionStart == -1 && selectionEnd == -1) || (selectionStart >= 0 && selectionStart < selectionEnd))

    override fun canBeMergedWith(otherState: FileEditorState, level: FileEditorStateLevel): Boolean {
        if (level != FileEditorStateLevel.NAVIGATION || otherState !is MarkFlowOwnedNativeFileEditorState) return false
        if (caretLine < 0 || otherState.caretLine < 0 || caretOffset < 0 || otherState.caretOffset < 0) return false

        // IntelliJ first compares the files; mirror its logical-line window, with a cap for long Markdown lines.
        return abs(caretLine.toLong() - otherState.caretLine) <= MAX_NAVIGATION_LINE_DELTA &&
            abs(caretOffset.toLong() - otherState.caretOffset) <= MAX_NAVIGATION_OFFSET_DELTA
    }

    private companion object {
        const val MAX_NAVIGATION_LINE_DELTA = 3
        const val MAX_NAVIGATION_OFFSET_DELTA = 256
    }
}
