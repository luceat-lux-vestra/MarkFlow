package com.algorist.markflow.editor.native

import com.algorist.markflow.file.MarkFlowFileSupport
import com.algorist.markflow.trust.NativeLocalImageFailureCode
import com.algorist.markflow.trust.NativeLocalImageResolver
import com.algorist.markflow.trust.NativeLocalImageResult
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ReadOnlyFragmentModificationException
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Condition
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.InvalidVirtualFileAccessException
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import java.awt.Graphics2D
import java.awt.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Locale
import javax.imageio.ImageIO

internal enum class NativeImageImportFailureCode {
    INVALID_DOCUMENT_CONTEXT,
    READ_ONLY,
    MULTICARET_UNSUPPORTED,
    INVALID_SOURCE,
    UNSUPPORTED_MEDIA,
    FILE_TOO_LARGE,
    DIMENSIONS_TOO_LARGE,
    DESTINATION_UNAVAILABLE,
    COPY_FAILED,
    SOURCE_CHANGED,
    SOURCE_EDIT_FAILED,
    ROLLBACK_FAILED,
}

internal sealed interface NativeImageImportResult {
    data class Success(
        val markdownTargets: List<String>,
        val createdRelativePaths: List<String>,
    ) : NativeImageImportResult

    data class Failure(
        val code: NativeImageImportFailureCode,
        val message: String,
        val orphanRelativePaths: List<String> = emptyList(),
    ) : NativeImageImportResult
}

internal sealed interface NativeImageImportInput {
    data class LocalFile(val path: Path) : NativeImageImportInput
    data class ClipboardImage(val image: Image) : NativeImageImportInput
}

/** Deterministic fault seam used only by the #151 runtime proof. Production callers use [NONE]. */
internal class NativeImageImportTestHooks(
    val beforeDestinationCreate: (String) -> Unit = {},
    val beforeAssetContentWrite: (String) -> Unit = {},
    val afterAssetsCreated: () -> Unit = {},
    val beforeSourceEdit: () -> Unit = {},
    // Deterministic post-commit cancellation seam. Invoked only after the authoritative
    // Document command has returned, so runtime proof never throws from a DocumentListener.
    val afterSourceCommit: () -> Unit = {},
    val afterSourceEdit: () -> Unit = {},
    val beforeRollbackDelete: (String) -> Unit = {},
) {
    companion object {
        val NONE = NativeImageImportTestHooks()
    }
}

/**
 * #151 host/VFS image-file import transaction.
 *
 * The caller must enter through an explicit chooser/drop/paste gesture. This service never derives
 * filesystem authority from Markdown text. All input and destination decisions are completed before
 * the one authoritative Document command. Newly-created assets are intentionally outside that
 * command so editor Undo/Redo owns Markdown only.
 */
internal object NativeImageImportService {
    private const val ASSETS_DIRECTORY = "assets"
    private const val COMMAND_NAME = "Import Images into MarkFlow"

    fun import(
        editor: Editor,
        inputs: List<NativeImageImportInput>,
        insertionOffsetOverride: Int? = null,
        hooks: NativeImageImportTestHooks = NativeImageImportTestHooks.NONE,
    ): NativeImageImportResult = importInternal(editor, inputs, insertionOffsetOverride, hooks, null)

    /** Import at the accepted automatic drop's captured Document position, never a stale offset. */
    fun importDrop(target: NativeImageDropTarget, inputs: List<NativeImageImportInput>): NativeImageImportResult =
        importInternal(target.editor, inputs, target.insertionOffset, NativeImageImportTestHooks.NONE, null, target)

    /**
     * Registered EditorPaste may already own a document command. Capture the exact active
     * input and editor intent now, but do not create VFS assets within that enclosing command.
     * The subsequent normal source command must be the only editor-undoable change.
     */
    fun importClipboard(
        editor: Editor,
        inputs: List<NativeImageImportInput>,
        onResult: (NativeImageImportResult) -> Unit,
    ) {
        val application = ApplicationManager.getApplication()
        application.assertIsDispatchThread()
        if (inputs.isEmpty()) {
            onResult(failure(NativeImageImportFailureCode.INVALID_SOURCE, "No image was supplied."))
            return
        }
        val target = ClipboardTarget.capture(editor)
        if (target == null) {
            onResult(failure(NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT, "The image paste target is no longer available."))
            return
        }
        if (hasGuardedRange(target.document, target.selectionStart, target.selectionEnd)) {
            onResult(failure(NativeImageImportFailureCode.READ_ONLY, "The image paste range is read-only."))
            return
        }
        val captured = ArrayList<NativeImageImportInput>(inputs.size)
        for (input in inputs) {
            when (input) {
                is NativeImageImportInput.LocalFile -> {
                    val identity = ClipboardFileIdentity.capture(input.path)
                    if (identity == null) {
                        onResult(failure(NativeImageImportFailureCode.INVALID_SOURCE, "The clipboard image file is no longer available."))
                        return
                    }
                    captured += CapturedClipboardFile(identity)
                }
                is NativeImageImportInput.ClipboardImage -> {
                    val preparation = try {
                        prepareClipboardImage(input.image)
                    } catch (_: IOException) {
                        Preparation.Failure(failure(NativeImageImportFailureCode.UNSUPPORTED_MEDIA, "The clipboard image could not be encoded."))
                    }
                    when (preparation) {
                        is Preparation.Success -> captured += CapturedClipboardImage(preparation.input)
                        is Preparation.Failure -> {
                            onResult(preparation.result)
                            return
                        }
                    }
                }
                is CapturedClipboardFile,
                is CapturedClipboardImage -> error("Clipboard capture must start with the active transferable input")
            }
        }
        val perform = Runnable {
            if (editor.isDisposed || target.project.isDisposed) return@Runnable
            onResult(importInternal(editor, captured, null, NativeImageImportTestHooks.NONE, target))
        }
        if (CommandProcessor.getInstance().currentCommand != null) {
            application.invokeLater(
                perform,
                ModalityState.current(),
                Condition<Any?> { editor.isDisposed || target.project.isDisposed },
            )
        } else {
            perform.run()
        }
    }

    private fun importInternal(
        editor: Editor,
        inputs: List<NativeImageImportInput>,
        insertionOffsetOverride: Int?,
        hooks: NativeImageImportTestHooks,
        clipboardTarget: ClipboardTarget?,
        dropTarget: NativeImageDropTarget? = null,
    ): NativeImageImportResult {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (dropTarget?.matches() == false) {
            return staleDropFailure()
        }
        if (clipboardTarget != null) {
            if (!clipboardTarget.matches(editor)) {
                return failure(NativeImageImportFailureCode.SOURCE_CHANGED, "The editor or selection changed before the image paste could start.")
            }
            if (CommandProcessor.getInstance().currentCommand != null) {
                return failure(NativeImageImportFailureCode.SOURCE_EDIT_FAILED, "Another editor command is active. Paste the image again.")
            }
        }
        if (inputs.isEmpty()) {
            return failure(NativeImageImportFailureCode.INVALID_SOURCE, "No image was supplied.")
        }
        if (editor.isDisposed) {
            return failure(NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT, "The editor is no longer available.")
        }
        if (editor.caretModel.caretCount != 1) {
            return failure(
                NativeImageImportFailureCode.MULTICARET_UNSUPPORTED,
                "Image import requires a single caret.",
            )
        }
        val project = editor.project
            ?: return failure(NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT, "A project-backed editor is required.")
        val document = editor.document
        val documentFile = FileDocumentManager.getInstance().getFile(document)
            ?: return failure(
                NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT,
                "Save the Markdown document before importing images.",
            )
        if (!MarkFlowFileSupport.isMarkFlowTarget(documentFile) || !documentFile.isInLocalFileSystem) {
            return failure(
                NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT,
                "Image import is available only for saved local Markdown documents.",
            )
        }
        if (!document.isWritable || !documentFile.isWritable) {
            return failure(NativeImageImportFailureCode.READ_ONLY, "The Markdown document is read-only.")
        }

        val documentPath = runCatching { documentFile.toNioPath() }.getOrNull()
            ?: return failure(
                NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT,
                "The Markdown document does not expose a local filesystem path.",
            )
        val root = NativeLocalImageResolver.documentRoot(documentPath)
            ?: return failure(
                NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT,
                "The Markdown document no longer has a stable local parent directory.",
            )
        val parentFile = documentFile.parent
            ?: return failure(
                NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT,
                "The Markdown document has no writable parent directory.",
            )
        if (!parentFile.isInLocalFileSystem || !parentFile.isWritable) {
            return failure(NativeImageImportFailureCode.READ_ONLY, "The document directory is not writable.")
        }
        val parentReal = runCatching { parentFile.toNioPath().toRealPath() }.getOrNull()
        if (parentReal == null || parentReal != root) {
            return failure(
                NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT,
                "The document directory changed before image import could start.",
            )
        }

        val caret = editor.caretModel.currentCaret
        val insertionStart = insertionOffsetOverride ?: if (caret.hasSelection()) caret.selectionStart else caret.offset
        val insertionEnd = if (insertionOffsetOverride != null) insertionStart else if (caret.hasSelection()) caret.selectionEnd else insertionStart
        if (insertionStart !in 0..document.textLength || insertionEnd !in insertionStart..document.textLength) {
            return failure(NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT, "The insertion position is no longer valid.")
        }
        if (hasGuardedRange(document, insertionStart, insertionEnd)) {
            return failure(NativeImageImportFailureCode.READ_ONLY, "The image insertion range is read-only.")
        }
        if (dropTarget?.matches() == false) {
            return staleDropFailure()
        }
        val sourceIdentity = SourceIdentity(
            documentFile = documentFile,
            documentRoot = root,
            modificationStamp = dropTarget?.modificationStamp ?: document.modificationStamp,
            startOffset = insertionStart,
            endOffset = insertionEnd,
            replacedText = document.getText(TextRange(insertionStart, insertionEnd)),
        )

        val assetsPath = root.resolve(ASSETS_DIRECTORY)
        when {
            Files.isSymbolicLink(assetsPath) -> return failure(
                NativeImageImportFailureCode.DESTINATION_UNAVAILABLE,
                "The document assets path is a symbolic link and cannot be used safely.",
            )
            Files.exists(assetsPath, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(assetsPath, LinkOption.NOFOLLOW_LINKS) ->
                return failure(
                    NativeImageImportFailureCode.DESTINATION_UNAVAILABLE,
                    "The document assets path is not a directory.",
                )
        }

        val preparedInputs = ArrayList<PreparedInput>(inputs.size)
        for (input in inputs) {
            val prepared = when (input) {
                is NativeImageImportInput.LocalFile -> prepareLocalFile(documentPath, root, input.path)
                is NativeImageImportInput.ClipboardImage -> prepareClipboardImage(input.image)
                is CapturedClipboardFile -> prepareLocalFile(documentPath, root, input.identity.path, input.identity)
                is CapturedClipboardImage -> Preparation.Success(input.prepared)
            }
            if (prepared is Preparation.Failure) return prepared.result
            preparedInputs += (prepared as Preparation.Success).input
        }

        val plans = try {
            planDestinations(parentFile, preparedInputs)
        } catch (_: IOException) {
            return failure(
                NativeImageImportFailureCode.DESTINATION_UNAVAILABLE,
                "The image destination could not be inspected safely.",
            )
        } catch (_: SecurityException) {
            return failure(
                NativeImageImportFailureCode.DESTINATION_UNAVAILABLE,
                "The image destination is not accessible.",
            )
        }

        val created = mutableListOf<CreatedAsset>()
        var createdAssetsDirectory: VirtualFile? = null
        try {
            ApplicationManager.getApplication().runWriteAction {
                if (hasGuardedRange(document, insertionStart, insertionEnd)) throw GuardedImportTargetException()
                if (dropTarget?.matches() == false) throw DropTargetChangedException()
                if (clipboardTarget != null &&
                    (!clipboardTarget.matches(editor) || CommandProcessor.getInstance().currentCommand != null)
                ) {
                    throw IOException("clipboard target or command changed before asset creation")
                }
                if (plans.any { plan -> (plan.input as? PreparedInput.File)?.clipboardIdentity?.matches() == false }) {
                    throw IOException("clipboard file identity changed before asset creation")
                }
                val assetsState = if (plans.any { it.copyRequired }) {
                    ensureAssetsDirectory(parentFile)
                } else {
                    null
                }
                if (assetsState?.created == true) createdAssetsDirectory = assetsState.directory
                for (plan in plans) {
                    if (!plan.copyRequired) continue
                    val directory = assetsState?.directory ?: error("assets directory missing for copy plan")
                    val destinationName = plan.destinationName ?: error("copy plan missing destination name")
                    hooks.beforeDestinationCreate(destinationName)
                    val destinationKey = destinationName.lowercase(Locale.ROOT)
                    if (directory.children.any { child -> child.name.lowercase(Locale.ROOT) == destinationKey }) {
                        throw IOException("destination collision changed after preflight")
                    }
                    val child = directory.createChildData(this, destinationName)
                    created += CreatedAsset(plan.target, child)
                    hooks.beforeAssetContentWrite(plan.target)
                    when (val prepared = plan.input) {
                        is PreparedInput.File -> {
                            if (prepared.clipboardIdentity?.matches() == false) {
                                throw IOException("clipboard file identity changed before copy")
                            }
                            val source = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(prepared.realPath)
                                ?: throw IOException("authorized source disappeared")
                            if (
                                !source.isInLocalFileSystem || !source.isValid || source.isDirectory ||
                                source.`is`(VFileProperty.SYMLINK)
                            ) {
                                throw IOException("authorized source is no longer a safe local regular file")
                            }
                            val sourceReal = runCatching { source.toNioPath().toRealPath() }.getOrNull()
                            if (sourceReal != prepared.realPath || prepared.clipboardIdentity?.matches() == false) {
                                throw IOException("authorized source identity changed")
                            }
                            source.inputStream.use { input ->
                                child.getOutputStream(this).use { output ->
                                    val identity = prepared.clipboardIdentity
                                    if (identity == null) input.copyTo(output)
                                    else copyCapturedClipboardFile(input, output, identity)
                                }
                            }
                        }
                        is PreparedInput.PngBytes -> {
                            child.getOutputStream(this).use { output -> output.write(prepared.bytes) }
                        }
                    }
                }
            }
        } catch (cancelled: ProcessCanceledException) {
            val rollback = rollbackCreated(created, createdAssetsDirectory, hooks)
            if (rollback.isNotEmpty()) {
                cancelled.addSuppressed(
                    IllegalStateException(
                        "Image import cancellation cleanup left orphaned relative paths: ${rollback.joinToString(", ")}",
                    ),
                )
            }
            throw cancelled
        } catch (cause: Exception) {
            val isExpectedFailure = cause is GuardedImportTargetException ||
                cause is DropTargetChangedException ||
                cause is IOException ||
                cause is SecurityException ||
                cause is InvalidVirtualFileAccessException
            if (!isExpectedFailure) {
                runCatching { rollbackCreated(created, createdAssetsDirectory, hooks) }
                    .onSuccess { rollback ->
                        if (rollback.isNotEmpty()) {
                            cause.addSuppressed(
                                IllegalStateException(
                                    "Image import failure cleanup left orphaned relative paths: ${rollback.joinToString(", ")}",
                                ),
                            )
                        }
                    }
                    .onFailure { cleanupFailure -> cause.addSuppressed(cleanupFailure) }
                throw cause
            }
            val rollback = rollbackCreated(created, createdAssetsDirectory, hooks)
            return if (rollback.isEmpty()) {
                when (cause) {
                    is GuardedImportTargetException -> failure(NativeImageImportFailureCode.READ_ONLY, "The image insertion range became read-only.")
                    is DropTargetChangedException -> staleDropFailure()
                    else -> failure(NativeImageImportFailureCode.COPY_FAILED, "The image file could not be copied into the document assets directory.")
                }
            } else {
                NativeImageImportResult.Failure(
                    NativeImageImportFailureCode.ROLLBACK_FAILED,
                    "Image import failed and one or more newly-created assets could not be removed.",
                    rollback,
                )
            }
        } catch (unexpected: Throwable) {
            runCatching { rollbackCreated(created, createdAssetsDirectory, hooks) }
                .onSuccess { rollback ->
                    if (rollback.isNotEmpty()) {
                        unexpected.addSuppressed(
                            IllegalStateException(
                                "Image import error cleanup left orphaned relative paths: ${rollback.joinToString(", ")}",
                            ),
                        )
                    }
                }
                .onFailure { cleanupFailure -> unexpected.addSuppressed(cleanupFailure) }
            throw unexpected
        }

        // Revalidate exact final targets from VFS-visible bytes before source edit. Linked-in-place
        // assets continue through #147's full real-path containment resolver.
        val createdByTarget = created.associateBy { it.relativeTarget }
        for (plan in plans) {
            val validation = if ((plan.input as? PreparedInput.File)?.clipboardIdentity?.matches() == false) {
                NativeLocalImageResult.Failure(NativeLocalImageFailureCode.NOT_FOUND)
            } else if (plan.copyRequired) {
                val file = createdByTarget[plan.target]?.file
                if (file == null) NativeLocalImageResult.Failure(NativeLocalImageFailureCode.NOT_FOUND)
                else NativeLocalImageResolver.validateVirtualFile(file)
            } else {
                NativeLocalImageResolver.resolve(documentPath, plan.target)
            }
            if (validation !is NativeLocalImageResult.Success) {
                val rollback = rollbackCreated(created, createdAssetsDirectory, hooks)
                return if (rollback.isEmpty()) {
                    failure(
                        NativeImageImportFailureCode.DESTINATION_UNAVAILABLE,
                        "A generated image target did not pass the native presentation boundary.",
                    )
                } else {
                    NativeImageImportResult.Failure(
                        NativeImageImportFailureCode.ROLLBACK_FAILED,
                        "Generated image validation failed and cleanup left an orphan asset.",
                        rollback,
                    )
                }
            }
        }

        hooks.afterAssetsCreated()
        if (!sourceIdentity.matches(editor) || clipboardTarget?.matches(editor) == false || dropTarget?.matches() == false) {
            val rollback = rollbackCreated(created, createdAssetsDirectory, hooks)
            return if (rollback.isEmpty()) {
                failure(
                    NativeImageImportFailureCode.SOURCE_CHANGED,
                    "The Markdown source changed while the images were being prepared.",
                )
            } else {
                NativeImageImportResult.Failure(
                    NativeImageImportFailureCode.ROLLBACK_FAILED,
                    "The Markdown source changed and cleanup left an orphan asset.",
                    rollback,
                )
            }
        }

        val payload = plans.joinToString("\n") { plan -> "![${plan.input.altText}](${plan.target})" }
        var sourceChangeObserved = false
        val sourceObserver = object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (
                    event.document === document &&
                    event.offset == sourceIdentity.startOffset &&
                    event.oldFragment.toString() == sourceIdentity.replacedText &&
                    event.newFragment.toString() == payload
                ) {
                    sourceChangeObserved = true
                }
            }
        }
        document.addDocumentListener(sourceObserver)
        try {
            try {
                check(clipboardTarget == null || CommandProcessor.getInstance().currentCommand == null) {
                    "clipboard command boundary changed before source edit"
                }
                WriteCommandAction.writeCommandAction(project)
                    .withName(COMMAND_NAME)
                    .run<RuntimeException> {
                        // PasteHandler's own guarded checking ends when its provider returns.
                        // Restore the maintained, nestable check for our actual source command.
                        document.startGuardedBlockChecking()
                        try {
                            hooks.beforeSourceEdit()
                            check(sourceIdentity.matches(editor) && clipboardTarget?.matches(editor) != false && dropTarget?.matches() != false) {
                                "source identity changed before image import command"
                            }
                            check(plans.none { plan -> (plan.input as? PreparedInput.File)?.clipboardIdentity?.matches() == false }) {
                                "clipboard file identity changed before image import command"
                            }
                            if (hasGuardedRange(document, sourceIdentity.startOffset, sourceIdentity.endOffset)) {
                                throw GuardedImportTargetException()
                            }
                            document.replaceString(sourceIdentity.startOffset, sourceIdentity.endOffset, payload)
                        } finally {
                            document.stopGuardedBlockChecking()
                        }
                    }
                hooks.afterSourceCommit()
            } catch (cancelled: ProcessCanceledException) {
                if (!sourceChangeObserved) {
                    val rollback = rollbackCreated(created, createdAssetsDirectory, hooks)
                    if (rollback.isNotEmpty()) {
                        cancelled.addSuppressed(
                            IllegalStateException(
                                "Image import cancellation cleanup left orphaned relative paths: ${rollback.joinToString(", ")}",
                            ),
                        )
                    }
                }
                throw cancelled
            } catch (cause: Exception) {
                if (sourceChangeObserved) {
                    throw cause
                }
                val rollback = rollbackCreated(created, createdAssetsDirectory, hooks)
                return if (rollback.isEmpty()) {
                    if (cause is GuardedImportTargetException || cause is ReadOnlyFragmentModificationException) {
                        failure(NativeImageImportFailureCode.READ_ONLY, "The image insertion range became read-only.")
                    } else {
                        failure(
                            NativeImageImportFailureCode.SOURCE_EDIT_FAILED,
                            "The image files were prepared, but the Markdown reference could not be inserted.",
                        )
                    }
                } else {
                    NativeImageImportResult.Failure(
                        NativeImageImportFailureCode.ROLLBACK_FAILED,
                        "The Markdown reference was not inserted and cleanup left an orphan asset.",
                        rollback,
                    )
                }
            }
        } finally {
            document.removeDocumentListener(sourceObserver)
        }

        // The authoritative source edit is committed at this point. Caret/selection cosmetics are
        // deliberately outside the rollback boundary: a UI post-processing failure must never delete
        // the asset while leaving an already-committed Markdown reference behind.
        runCatching {
            hooks.afterSourceEdit()
            caret.removeSelection()
            caret.moveToOffset(sourceIdentity.startOffset + payload.length)
        }

        return NativeImageImportResult.Success(
            markdownTargets = plans.map { it.target },
            createdRelativePaths = created.map { it.relativeTarget },
        )
    }

    private fun prepareLocalFile(
        documentPath: Path,
        root: Path,
        suppliedPath: Path,
        clipboardIdentity: ClipboardFileIdentity? = null,
    ): Preparation {
        if (clipboardIdentity?.matches() == false) {
            return Preparation.Failure(failure(NativeImageImportFailureCode.INVALID_SOURCE, "The clipboard image file changed before import."))
        }
        val absolute = try {
            suppliedPath.toAbsolutePath().normalize()
        } catch (_: Exception) {
            return Preparation.Failure(failure(NativeImageImportFailureCode.INVALID_SOURCE, "The selected image path is invalid."))
        }
        if (Files.isSymbolicLink(absolute) || !Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            return Preparation.Failure(
                failure(NativeImageImportFailureCode.INVALID_SOURCE, "The selected image is not a safe regular file."),
            )
        }
        val real = try {
            absolute.toRealPath()
        } catch (_: IOException) {
            return Preparation.Failure(failure(NativeImageImportFailureCode.INVALID_SOURCE, "The selected image is no longer available."))
        } catch (_: SecurityException) {
            return Preparation.Failure(failure(NativeImageImportFailureCode.INVALID_SOURCE, "The selected image cannot be accessed."))
        }
        if (clipboardIdentity != null && real != clipboardIdentity.realPath) {
            return Preparation.Failure(failure(NativeImageImportFailureCode.INVALID_SOURCE, "The clipboard image file identity changed."))
        }
        val validated = NativeLocalImageResolver.validateLocalFile(real)
        if (validated is NativeLocalImageResult.Failure) {
            return Preparation.Failure(mapRasterFailure(validated.code))
        }

        val originalName = suppliedPath.fileName?.toString().orEmpty()
        val alt = NativeImageImportPolicy.altTextFromFilename(originalName)
        val containedTarget = if (real.startsWith(root)) {
            val relative = root.relativize(real).joinToString("/") { it.toString() }
            val encoded = NativeImageImportPolicy.encodeRelativeTarget(relative)
            encoded.takeIf { target ->
                NativeLocalImageResolver.decodeRelativeTarget(target) == relative &&
                    NativeLocalImageResolver.resolve(documentPath, target) is NativeLocalImageResult.Success
            }
        } else {
            null
        }
        return Preparation.Success(
            PreparedInput.File(
                realPath = real,
                originalName = originalName,
                altText = alt,
                containedTarget = containedTarget,
                clipboardIdentity = clipboardIdentity,
            ),
        )
    }

    private fun prepareClipboardImage(image: Image): Preparation {
        val width = image.getWidth(null)
        val height = image.getHeight(null)
        if (width !in 1..NativeLocalImageResolver.MAX_DIMENSION || height !in 1..NativeLocalImageResolver.MAX_DIMENSION) {
            return Preparation.Failure(
                failure(NativeImageImportFailureCode.DIMENSIONS_TOO_LARGE, "The clipboard image dimensions are too large."),
            )
        }
        if (width.toLong() * height.toLong() > NativeLocalImageResolver.MAX_PIXELS) {
            return Preparation.Failure(
                failure(NativeImageImportFailureCode.DIMENSIONS_TOO_LARGE, "The clipboard image contains too many pixels."),
            )
        }
        val buffered = if (image is BufferedImage) {
            image
        } else {
            BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { target ->
                val graphics: Graphics2D = target.createGraphics()
                try {
                    graphics.drawImage(image, 0, 0, null)
                } finally {
                    graphics.dispose()
                }
            }
        }
        val bytes = ByteArrayOutputStream().use { output ->
            if (!ImageIO.write(buffered, "png", output)) {
                return Preparation.Failure(
                    failure(NativeImageImportFailureCode.UNSUPPORTED_MEDIA, "The clipboard image could not be encoded as PNG."),
                )
            }
            output.toByteArray()
        }
        if (bytes.isEmpty() || bytes.size.toLong() > NativeLocalImageResolver.MAX_FILE_BYTES) {
            return Preparation.Failure(
                failure(NativeImageImportFailureCode.FILE_TOO_LARGE, "The encoded clipboard image is too large."),
            )
        }
        return Preparation.Success(
            PreparedInput.PngBytes(
                bytes = bytes,
                originalName = "image.png",
                altText = "image",
                containedTarget = null,
            ),
        )
    }

    @Throws(IOException::class)
    private fun planDestinations(parent: VirtualFile, inputs: List<PreparedInput>): List<ImportPlan> {
        val reserved = linkedSetOf<String>()
        val assets = parent.findChild(ASSETS_DIRECTORY)
        if (assets != null) {
            if (
                !assets.isValid || !assets.isDirectory || !assets.isWritable ||
                assets.`is`(VFileProperty.SYMLINK)
            ) {
                throw IOException("unsafe assets directory")
            }
            assets.children.forEach { child -> reserved += child.name.lowercase(Locale.ROOT) }
        }

        return inputs.map { input ->
            val containedTarget = input.containedTarget
            if (containedTarget != null) {
                ImportPlan(input, containedTarget, copyRequired = false, destinationName = null)
            } else {
                val sanitized = NativeImageImportPolicy.sanitizeFilename(input.originalName)
                val destination = NativeImageImportPolicy.firstAvailableName(sanitized, reserved)
                check(NativeLocalImageResolver.supportsFilename(destination)) {
                    "validated image import lost its supported media extension"
                }
                reserved += destination.lowercase(Locale.ROOT)
                val target = "$ASSETS_DIRECTORY/${NativeImageImportPolicy.encodePathSegment(destination)}"
                check(NativeLocalImageResolver.decodeRelativeTarget(target) == "$ASSETS_DIRECTORY/$destination") {
                    "generated target does not round-trip through #147 decoder"
                }
                ImportPlan(input, target, copyRequired = true, destinationName = destination)
            }
        }
    }

    private fun ensureAssetsDirectory(parent: VirtualFile): AssetsDirectoryState {
        val existing = parent.findChild(ASSETS_DIRECTORY)
        if (existing != null) {
            if (
                !existing.isValid || !existing.isDirectory || !existing.isWritable ||
                existing.`is`(VFileProperty.SYMLINK)
            ) {
                throw IOException("unsafe assets directory")
            }
            return AssetsDirectoryState(existing, created = false)
        }
        return AssetsDirectoryState(parent.createChildDirectory(this, ASSETS_DIRECTORY), created = true)
    }

    private fun rollbackCreated(
        created: List<CreatedAsset>,
        createdAssetsDirectory: VirtualFile?,
        hooks: NativeImageImportTestHooks,
    ): List<String> {
        if (created.isEmpty() && createdAssetsDirectory == null) return emptyList()
        val orphaned = mutableListOf<String>()
        try {
            ApplicationManager.getApplication().runWriteAction {
                created.asReversed().forEach { asset ->
                    try {
                        hooks.beforeRollbackDelete(asset.relativeTarget)
                        if (asset.file.isValid) asset.file.delete(this)
                    } catch (_: Exception) {
                        orphaned += asset.relativeTarget
                    }
                }
                if (createdAssetsDirectory?.isValid == true && createdAssetsDirectory.children.isEmpty()) {
                    try {
                        hooks.beforeRollbackDelete("$ASSETS_DIRECTORY/")
                        createdAssetsDirectory.delete(this)
                    } catch (_: Exception) {
                        orphaned += "$ASSETS_DIRECTORY/"
                    }
                }
            }
        } catch (_: Exception) {
            created.filter { it.file.isValid }.forEach { asset ->
                if (asset.relativeTarget !in orphaned) orphaned += asset.relativeTarget
            }
            if (createdAssetsDirectory?.isValid == true && "$ASSETS_DIRECTORY/" !in orphaned) {
                orphaned += "$ASSETS_DIRECTORY/"
            }
        }
        return orphaned.distinct()
    }

    private fun hasGuardedRange(document: Document, start: Int, end: Int): Boolean =
        if (start == end) document.getOffsetGuard(start) != null else document.getRangeGuard(start, end) != null

    private class GuardedImportTargetException : RuntimeException("The image insertion range is read-only.")
    private class DropTargetChangedException : RuntimeException("The image drop target changed.")

    private fun staleDropFailure(): NativeImageImportResult.Failure = failure(
        NativeImageImportFailureCode.SOURCE_CHANGED,
        "The Markdown document changed before the image drop could start. Drop the image again.",
    )

    /**
     * A clipboard file list grants a path, not immutable file contents. The selected identity is
     * checked before and after reading, and the stream cannot exceed its captured bounded length.
     */
    @Throws(IOException::class)
    private fun copyCapturedClipboardFile(input: InputStream, output: OutputStream, identity: ClipboardFileIdentity) {
        var remaining = identity.size
        if (remaining !in 1L..NativeLocalImageResolver.MAX_FILE_BYTES) {
            throw IOException("clipboard file size is outside the import limit")
        }
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count <= 0) throw IOException("clipboard file became shorter")
            output.write(buffer, 0, count)
            remaining -= count.toLong()
        }
        if (input.read() != -1 || !identity.matches()) {
            throw IOException("clipboard file changed while copying")
        }
    }

    private fun mapRasterFailure(code: NativeLocalImageFailureCode): NativeImageImportResult.Failure = when (code) {
        NativeLocalImageFailureCode.FILE_TOO_LARGE ->
            failure(NativeImageImportFailureCode.FILE_TOO_LARGE, "The selected image is larger than 64 MiB.")
        NativeLocalImageFailureCode.DIMENSIONS_TOO_LARGE ->
            failure(NativeImageImportFailureCode.DIMENSIONS_TOO_LARGE, "The selected image dimensions are too large.")
        NativeLocalImageFailureCode.UNSUPPORTED_MEDIA,
        NativeLocalImageFailureCode.DECODE_FAILED ->
            failure(NativeImageImportFailureCode.UNSUPPORTED_MEDIA, "The selected file is not a supported PNG, JPEG, GIF, or BMP image.")
        else -> failure(NativeImageImportFailureCode.INVALID_SOURCE, "The selected image is not available as a safe local file.")
    }

    private fun failure(code: NativeImageImportFailureCode, message: String) =
        NativeImageImportResult.Failure(code, message)

    /** Private, validated snapshot of the active raster before a deferred clipboard import. */
    private class CapturedClipboardImage(val prepared: PreparedInput) : NativeImageImportInput

    private data class CapturedClipboardFile(val identity: ClipboardFileIdentity) : NativeImageImportInput

    /** Recheck the chosen local file rather than read a different entry now at the same path. */
    private data class ClipboardFileIdentity(
        val path: Path,
        val realPath: Path,
        val fileKey: Any?,
        val size: Long,
        val modified: FileTime,
        val created: FileTime,
    ) {
        fun matches(): Boolean = capture(path) == this

        companion object {
            fun capture(path: Path): ClipboardFileIdentity? {
                return try {
                    val absolute = path.toAbsolutePath().normalize()
                    val real = absolute.toRealPath()
                    val attributes = Files.readAttributes(absolute, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    val realAttributes = Files.readAttributes(real, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (
                        !attributes.isRegularFile || !realAttributes.isRegularFile ||
                        attributes.fileKey() != realAttributes.fileKey() ||
                        attributes.size() != realAttributes.size() ||
                        attributes.lastModifiedTime() != realAttributes.lastModifiedTime() ||
                        attributes.creationTime() != realAttributes.creationTime()
                    ) {
                        null
                    } else {
                        ClipboardFileIdentity(
                            path, real, attributes.fileKey(), attributes.size(),
                            attributes.lastModifiedTime(), attributes.creationTime(),
                        )
                    }
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            }
        }
    }

    /** An owned paste may complete only at its original editor, document and caret intent. */
    private data class ClipboardTarget(
        val project: Project,
        val document: DocumentEx,
        val file: VirtualFile,
        val documentRoot: Path,
        val stamp: Long,
        val modificationSequence: Int,
        val caretOffset: Int,
        val selectionStart: Int,
        val selectionEnd: Int,
    ) {
        fun matches(editor: Editor): Boolean {
            if (!NativeOwnedEditor.owns(editor) || project.isDisposed || editor.project !== project ||
                editor.document !== document || document.modificationStamp != stamp ||
                document.modificationSequence != modificationSequence ||
                editor.isViewer || editor.isColumnMode || editor.caretModel.caretCount != 1 ||
                !document.isWritable || !file.isValid || !file.isWritable ||
                !file.isInLocalFileSystem || !MarkFlowFileSupport.isMarkFlowTarget(file) ||
                FileDocumentManager.getInstance().getFile(document) !== file
            ) return false
            val parent = file.parent ?: return false
            if (!parent.isValid || !parent.isWritable || !parent.isInLocalFileSystem) return false
            val root = runCatching { parent.toNioPath().toRealPath() }.getOrNull() ?: return false
            if (root != documentRoot) return false
            val caret = editor.caretModel.currentCaret
            return caret.offset == caretOffset && caret.selectionStart == selectionStart && caret.selectionEnd == selectionEnd
        }

        companion object {
            fun capture(editor: Editor): ClipboardTarget? {
                if (!NativeOwnedEditor.owns(editor) || editor.isViewer || editor.isColumnMode ||
                    editor.caretModel.caretCount != 1
                ) return null
                val project = editor.project ?: return null
                val document = editor.document as? DocumentEx ?: return null
                val file = FileDocumentManager.getInstance().getFile(document) ?: return null
                val parent = file.parent ?: return null
                val root = runCatching { parent.toNioPath().toRealPath() }.getOrNull() ?: return null
                val caret = editor.caretModel.currentCaret
                return ClipboardTarget(
                    project, document, file, root, document.modificationStamp, document.modificationSequence,
                    caret.offset, caret.selectionStart, caret.selectionEnd,
                ).takeIf { it.matches(editor) }
            }
        }
    }

    private sealed interface Preparation {
        data class Success(val input: PreparedInput) : Preparation
        data class Failure(val result: NativeImageImportResult.Failure) : Preparation
    }

    private sealed interface PreparedInput {
        val originalName: String
        val altText: String
        val containedTarget: String?

        data class File(
            val realPath: Path,
            override val originalName: String,
            override val altText: String,
            override val containedTarget: String?,
            val clipboardIdentity: ClipboardFileIdentity? = null,
        ) : PreparedInput

        class PngBytes(
            val bytes: ByteArray,
            override val originalName: String,
            override val altText: String,
            override val containedTarget: String?,
        ) : PreparedInput
    }

    private data class ImportPlan(
        val input: PreparedInput,
        val target: String,
        val copyRequired: Boolean,
        val destinationName: String?,
    )

    private data class CreatedAsset(
        val relativeTarget: String,
        val file: VirtualFile,
    )

    private data class AssetsDirectoryState(
        val directory: VirtualFile,
        val created: Boolean,
    )

    private data class SourceIdentity(
        val documentFile: VirtualFile,
        val documentRoot: Path,
        val modificationStamp: Long,
        val startOffset: Int,
        val endOffset: Int,
        val replacedText: String,
    ) {
        fun matches(editor: Editor): Boolean {
            val document = editor.document
            if (editor.isDisposed || document.modificationStamp != modificationStamp) return false
            val currentFile = FileDocumentManager.getInstance().getFile(document)
            if (currentFile !== documentFile || !documentFile.isValid || !documentFile.isInLocalFileSystem) return false
            val currentParent = documentFile.parent ?: return false
            if (!currentParent.isInLocalFileSystem) return false
            val currentRoot = runCatching { currentParent.toNioPath().toRealPath() }.getOrNull() ?: return false
            if (currentRoot != documentRoot) return false
            if (startOffset !in 0..document.textLength || endOffset !in startOffset..document.textLength) return false
            return document.getText(TextRange(startOffset, endOffset)) == replacedText
        }
    }
}

/** Pure path/source formatting rules from the accepted #150 contract. */
internal object NativeImageImportPolicy {
    private val unsafeFilenameChar = Regex("[<>:\"/\\\\|?*#%\\p{Cc}]")
    private val trailingDotsOrSpaces = Regex("[. ]+$")
    private val windowsReserved = Regex("(?i)^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?$")
    fun sanitizeFilename(original: String): String {
        val dot = original.lastIndexOf('.')
        val extension = NativeLocalImageResolver.supportedExtensionOrNull(original).orEmpty()
        val rawStem = if (extension.isNotEmpty()) original.substring(0, dot) else original
        val sanitizedStem = rawStem
            .replace(unsafeFilenameChar, "_")
            .replace(trailingDotsOrSpaces, "")
            .trim()
            .let { stem -> truncateUtf8(stem, if (extension.isEmpty()) 190 else 184) }
            .ifBlank { "image" }
        val candidate = if (extension.isEmpty()) sanitizedStem else "$sanitizedStem.$extension"
        return if (windowsReserved.matches(candidate)) "image-$candidate" else candidate
    }

    fun firstAvailableName(preferred: String, reservedLowercase: Set<String>): String {
        if (preferred.lowercase(Locale.ROOT) !in reservedLowercase) return preferred
        val dot = preferred.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < preferred.lastIndex
        val stem = if (hasExtension) preferred.substring(0, dot) else preferred
        val extension = if (hasExtension) preferred.substring(dot) else ""
        var suffix = 2
        while (true) {
            val candidate = "$stem-$suffix$extension"
            if (candidate.lowercase(Locale.ROOT) !in reservedLowercase) return candidate
            suffix++
        }
    }

    fun altTextFromFilename(filename: String): String {
        val stem = filename.substringBeforeLast('.', filename)
        val normalized = buildString {
            stem.forEach { ch ->
                when {
                    ch == '\r' || ch == '\n' || Character.isISOControl(ch) -> Unit
                    ch == '\\' || ch == '[' || ch == ']' -> append('\\').append(ch)
                    else -> append(ch)
                }
            }
        }.trim()
        return normalized.ifBlank { "image" }
    }

    fun encodeRelativeTarget(relative: String): String =
        relative.split('/').joinToString("/") { segment -> encodePathSegment(segment) }

    fun encodePathSegment(segment: String): String {
        val bytes = segment.toByteArray(StandardCharsets.UTF_8)
        return buildString(bytes.size) {
            bytes.forEach { raw ->
                val value = raw.toInt() and 0xff
                if (
                    value in 'a'.code..'z'.code || value in 'A'.code..'Z'.code || value in '0'.code..'9'.code ||
                    value == '-'.code || value == '.'.code || value == '_'.code || value == '~'.code
                ) {
                    append(value.toChar())
                } else {
                    append('%')
                    append(HEX[value ushr 4])
                    append(HEX[value and 0x0f])
                }
            }
        }
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        if (value.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) return value
        val builder = StringBuilder()
        val codePoints = value.codePoints().iterator()
        while (codePoints.hasNext()) {
            val codePoint = codePoints.nextInt()
            val before = builder.length
            builder.appendCodePoint(codePoint)
            if (builder.toString().toByteArray(StandardCharsets.UTF_8).size > maxBytes) {
                builder.setLength(before)
                break
            }
        }
        return builder.toString()
    }

    private const val HEX = "0123456789ABCDEF"
}
