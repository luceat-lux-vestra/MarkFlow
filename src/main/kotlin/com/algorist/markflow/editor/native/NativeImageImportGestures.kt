package com.algorist.markflow.editor.native

import com.algorist.markflow.file.MarkFlowFileSupport
import com.algorist.markflow.trust.NativeLocalImageResolver
import com.intellij.codeInsight.hint.HintManager
import com.intellij.ide.PasteProvider
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FileDropEvent
import com.intellij.openapi.editor.FileDropHandler
import com.intellij.openapi.editor.actions.PasteAction
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Image
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File

/** Exact-active-transferable clipboard adapter for #151. Plain text never grants file authority. */
class NativeImageImportPasteProvider : PasteProvider {
    override fun performPaste(dataContext: DataContext) {
        val editor = dataContext.getData(CommonDataKeys.EDITOR) ?: return
        if (!canPasteInto(editor)) return
        val producer = dataContext.getData(PasteAction.TRANSFERABLE_PROVIDER) ?: return
        val transferable = runCatching { producer.produce() }.getOrNull() ?: return
        val inputs = NativeImageImportTransferable.inputsOrNull(transferable) ?: return
        NativeImageImportService.importClipboard(editor, inputs) { result ->
            if (!editor.isDisposed && editor.contentComponent.isShowing) showFailure(editor, result)
        }
    }

    override fun isPasteEnabled(dataContext: DataContext): Boolean {
        val editor = dataContext.getData(CommonDataKeys.EDITOR) ?: return false
        if (!canPasteInto(editor)) return false
        val producer = dataContext.getData(PasteAction.TRANSFERABLE_PROVIDER) ?: return false
        val transferable = runCatching { producer.produce() }.getOrNull() ?: return false
        return NativeImageImportTransferable.isImageImportPayload(transferable)
    }

    override fun isPastePossible(dataContext: DataContext): Boolean = isPasteEnabled(dataContext)

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    private fun canPasteInto(editor: Editor): Boolean =
        NativeOwnedEditor.owns(editor) &&
            !editor.isViewer && !editor.isColumnMode &&
            editor.caretModel.caretCount == 1 && isSupportedEditor(editor)
}

/** Coherent ownership, source identity, and caret coordinates captured under a read action. */
internal data class NativeImageDropTarget(
    val editor: Editor,
    val document: DocumentEx,
    val modificationStamp: Long,
    val modificationSequence: Int,
    val caretCount: Int,
    val insertionOffset: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
) {
    // Undo can restore a Document's original stamp. The monotonic sequence also rejects an
    // intervening edit followed by Undo, and matching caret state rejects a moved caret or
    // changed selection without a document edit, aligning with the clipboard target contract.
    fun matches(): Boolean {
        if (!NativeOwnedEditor.owns(editor) || editor.document !== document ||
            document.modificationStamp != modificationStamp ||
            document.modificationSequence != modificationSequence ||
            editor.caretModel.caretCount != caretCount
        ) return false
        val caret = editor.caretModel.currentCaret
        return caret.offset == insertionOffset &&
            caret.selectionStart == selectionStart &&
            caret.selectionEnd == selectionEnd
    }

    companion object {
        fun capture(editor: Editor): NativeImageDropTarget? {
            val document = editor.document as? DocumentEx ?: return null
            val caret = editor.caretModel.currentCaret
            return NativeImageDropTarget(
                editor = editor,
                document = document,
                modificationStamp = document.modificationStamp,
                modificationSequence = document.modificationSequence,
                caretCount = editor.caretModel.caretCount,
                insertionOffset = caret.offset,
                selectionStart = caret.selectionStart,
                selectionEnd = caret.selectionEnd,
            )
        }
    }
}

/** Maintained IntelliJ file-drop extension. The platform's current caret is the drop offset. */
class NativeImageFileDropHandler : FileDropHandler {
    override suspend fun handleDrop(e: FileDropEvent): Boolean {
        val editor = e.editor ?: return false
        val droppedFiles = e.files.toList()
        if (droppedFiles.isEmpty() || droppedFiles.any { file -> !NativeImageImportTransferable.isSupportedImageFilename(file.name) }) {
            return false
        }
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            val target = captureApplicableDropTarget(editor) ?: return false
            return completeAcceptedDrop(target, droppedFiles)
        }
        return withContext(Dispatchers.EDT) {
            val target = captureApplicableDropTarget(editor) ?: return@withContext false
            completeAcceptedDrop(target, droppedFiles)
        }
    }

    private fun captureApplicableDropTarget(editor: Editor): NativeImageDropTarget? =
        ApplicationManager.getApplication().runReadAction<NativeImageDropTarget?, RuntimeException> {
            if (NativeOwnedEditor.owns(editor) && isSupportedEditor(editor)) {
                NativeImageDropTarget.capture(editor)
            } else {
                null
            }
        }

    internal fun completeAcceptedDrop(target: NativeImageDropTarget, droppedFiles: List<File>): Boolean {
        val editor = target.editor
        // An accepted drop whose target has closed must not propagate to other platform handlers.
        // The default fallback may open the files even though no editor remains available.
        if (editor.isDisposed) return true
        if (!NativeOwnedEditor.owns(editor) || !isSupportedEditor(editor)) return false
        // A stale source target is a handled failure, not a request for the platform to insert
        // an image link at a different position. The service checks the captured stamp before I/O.
        val inputs = droppedFiles.map { file -> NativeImageImportInput.LocalFile(file.toPath()) }
        val result = NativeImageImportService.importDrop(target, inputs)
        if (NativeOwnedEditor.owns(editor)) showFailure(editor, result)
        return true
    }
}

/** Explicit Insert Image action. Selection order from IntelliJ's chooser is preserved. */
class NativeInsertImageAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        if (!isSupportedEditor(editor)) return

        val descriptor = FileChooserDescriptor(
            true,
            false,
            false,
            false,
            false,
            true,
        ).withTitle("Insert Images into MarkFlow")
            .withDescription("Choose PNG, JPEG, GIF, or BMP image files to import")

        val files = FileChooser.chooseFiles(descriptor, project, null)
        if (files.isEmpty()) return
        showFailure(editor, importChosenFiles(editor, files.asIterable()))
    }

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible = editor != null && isSupportedEditor(editor) && editor.caretModel.caretCount == 1
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
}

/** Chooser-return seam: explicit selection order is carried unchanged into the shared import transaction. */
internal fun importChosenFiles(editor: Editor, files: Iterable<VirtualFile>): NativeImageImportResult {
    val selected = files.toList()
    val inputs = selected.mapNotNull { file ->
        if (!file.isInLocalFileSystem || file.isDirectory) null
        else runCatching { NativeImageImportInput.LocalFile(file.toNioPath()) }.getOrNull()
    }
    if (inputs.size != selected.size) {
        return NativeImageImportResult.Failure(
            NativeImageImportFailureCode.INVALID_SOURCE,
            "Every selected image must be a local regular file.",
        )
    }
    return NativeImageImportService.import(editor, inputs)
}

internal object NativeImageImportTransferable {
    fun isImageImportPayload(transferable: Transferable): Boolean {
        if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            val files = localFiles(transferable) ?: return false
            return files.isNotEmpty() && files.all { isSupportedImageFilename(it.name) }
        }
        return transferable.isDataFlavorSupported(DataFlavor.imageFlavor)
    }

    fun inputsOrNull(transferable: Transferable): List<NativeImageImportInput>? {
        if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            val files = localFiles(transferable) ?: return null
            if (files.isEmpty() || files.any { !isSupportedImageFilename(it.name) }) return null
            return files.map { NativeImageImportInput.LocalFile(it.toPath()) }
        }
        if (!transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) return null
        val image = runCatching { transferable.getTransferData(DataFlavor.imageFlavor) as? Image }.getOrNull() ?: return null
        return listOf(NativeImageImportInput.ClipboardImage(image))
    }

    fun isSupportedImageFilename(name: String): Boolean =
        NativeLocalImageResolver.supportsFilename(name)

    private fun localFiles(transferable: Transferable): List<File>? {
        val raw = runCatching { transferable.getTransferData(DataFlavor.javaFileListFlavor) }.getOrNull() ?: return null
        val values = raw as? List<*> ?: return null
        if (values.any { it !is File }) return null
        return values.filterIsInstance<File>()
    }
}

private fun isSupportedEditor(editor: Editor): Boolean {
    if (editor.isDisposed) return false
    val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return false
    return file.isInLocalFileSystem && MarkFlowFileSupport.isMarkFlowTarget(file)
}

private fun showFailure(editor: Editor, result: NativeImageImportResult) {
    val failure = result as? NativeImageImportResult.Failure ?: return
    val suffix = if (failure.orphanRelativePaths.isEmpty()) {
        ""
    } else {
        " Orphaned: ${failure.orphanRelativePaths.joinToString(", ")}"
    }
    HintManager.getInstance().showErrorHint(editor, failure.message + suffix)
}
