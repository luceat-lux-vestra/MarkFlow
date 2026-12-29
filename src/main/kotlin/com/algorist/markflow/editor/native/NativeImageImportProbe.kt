package com.algorist.markflow.editor.native

import com.algorist.markflow.trust.NativeLocalImageResolver
import com.algorist.markflow.trust.NativeLocalImageResult
import com.google.gson.GsonBuilder
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.FileDropEvent
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.actionSystem.EditorAction
import com.intellij.openapi.editor.actions.PasteAction
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.Producer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Image
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Production-independent real-IDE evidence for the accepted #150 / implemented #151 image-import contract. */
internal object NativeImageImportProbe {
    const val OUTPUT_PROPERTY = "markflow.nativeImageImportProbe.output"
    const val SELECTED_SURFACE = "PLATFORM_TEXT_EDITOR_NATIVE_IMAGE_IMPORT"

    private const val PLATFORM_TEXT_EDITOR_TYPE_ID = "text-editor"
    private val started = AtomicBoolean(false)

    suspend fun runIfRequested(project: Project): Boolean {
        val output = System.getProperty(OUTPUT_PROPERTY)?.takeIf(String::isNotBlank) ?: return false
        if (!started.compareAndSet(false, true)) return true
        withContext(Dispatchers.EDT) {
            Runner(Paths.get(output), project).run()
        }
        return true
    }

    private class Runner(
        private val output: Path,
        private val project: Project,
    ) {
        private val gson = GsonBuilder().setPrettyPrinting().create()
        private val cases = mutableListOf<CaseResult>()
        private val roots = mutableListOf<Path>()
        private val baselineEditors = EditorFactory.getInstance().allEditors.size
        private val progressOutput = output.resolveSibling("${output.fileName}.progress.log")

        suspend fun run() {
            ApplicationManager.getApplication().assertIsDispatchThread()
            milestone("probe START", reset = true)
            try {
                case("jcef-plugin-absent-import-path") {
                    val state = OptionalJcefProbeSupport.read()
                    check(!state.classPresent) { "JCEF class remained visible in #151 no-JCEF proof" }
                    check(!state.supported)
                    "jcefClassPresent=false jcefSupported=false"
                }
                case("authoritative-saved-local-document") {
                    withFixture("before\nslot\nafter\n") { fixture ->
                        check(fixture.file.isInLocalFileSystem)
                        check(FileDocumentManager.getInstance().getFile(fixture.document) === fixture.file)
                        check(fixture.editor.project === project)
                        "local=true fileBacked=true platformTextEditor=true"
                    }
                }
                case("chooser-single-multi-raster-matrix-and-order") { chooserAndRasterMatrixCase() }
                case("contained-link-and-unrepresentable-copy") { containedLinkCase() }
                case("collision-no-overwrite") { collisionCase() }
                case("clipboard-file-and-image-transferables") { clipboardCase() }
                case("file-drop-platform-caret-position") { fileDropCase() }
                case("validation-failures-source-stable") { validationFailureCase() }
                case("context-rejections-and-multicaret") { contextFailureCase() }
                case("hostile-authority-and-symlink-rejections") { hostileAuthorityCase() }
                case("vfs-and-source-failure-rollback") { rollbackCase() }
                case("rollback-failure-orphan-diagnostic") { rollbackDiagnosticCase() }
                case("undo-redo-assets-persist") { undoRedoCase() }
                case("reopen-rename-and-host-presentation-feed") { reopenPresentationCase() }
                case("final-lifecycle-stability") {
                    check(EditorFactory.getInstance().allEditors.size == baselineEditors) {
                        "editor leak: baseline=$baselineEditors current=${EditorFactory.getInstance().allEditors.size}"
                    }
                    "editors=$baselineEditors leak=false"
                }
            } finally {
                finish()
            }
        }

        private suspend fun chooserAndRasterMatrixCase(): String {
            val external = newRoot("sources-")
            val png = external.resolve("single.png").also { writeImage(it, "png", 9, 7) }
            val jpeg = external.resolve("photo.jpg").also { writeImage(it, "jpg", 8, 6) }
            val gif = external.resolve("anim.gif").also { writeImage(it, "gif", 7, 5) }
            val bmp = external.resolve("bitmap.bmp").also { writeImage(it, "bmp", 6, 4) }

            withFixture("single:\n") { fixture ->
                fixture.editor.caretModel.moveToOffset(fixture.document.textLength)
                val result = importChosenFiles(fixture.editor, listOf(vFile(png)))
                check(result is NativeImageImportResult.Success)
                check(result.markdownTargets == listOf("assets/single.png"))
                check(fixture.document.text.endsWith("![single](assets/single.png)"))
                check(NativeLocalImageResolver.resolve(fixture.path, "assets/single.png") is NativeLocalImageResult.Success)
            }

            withFixture("before\nREPLACE\nafter\n") { fixture ->
                val selectionStart = fixture.document.text.indexOf("REPLACE")
                val selectionEnd = selectionStart + "REPLACE".length
                fixture.editor.selectionModel.setSelection(selectionStart, selectionEnd)
                val chosen = listOf(png, jpeg, gif, bmp).map(::vFile)
                val result = importChosenFiles(fixture.editor, chosen)
                check(result is NativeImageImportResult.Success)
                check(result.markdownTargets == listOf(
                    "assets/single.png",
                    "assets/photo.jpg",
                    "assets/anim.gif",
                    "assets/bitmap.bmp",
                ))
                val expected = "before\n" + listOf(
                    "![single](assets/single.png)",
                    "![photo](assets/photo.jpg)",
                    "![anim](assets/anim.gif)",
                    "![bitmap](assets/bitmap.bmp)",
                ).joinToString("\n") + "\nafter\n"
                check(fixture.document.text == expected) { "chooser order/selection replacement changed lexical source" }
                result.markdownTargets.forEach { target ->
                    check(NativeLocalImageResolver.resolve(fixture.path, target) is NativeLocalImageResult.Success) {
                        "imported target does not feed #147: $target"
                    }
                }
            }
            return "chooserSingle=true chooserMulti=4 stableOrder=true formats=PNG,JPEG,GIF,BMP lexicalOutsideRegion=true"
        }

        private suspend fun containedLinkCase(): String = withFixture("# images\n") { fixture ->
            val images = fixture.root.resolve("images")
            Files.createDirectories(images)
            val inside = images.resolve("in project.png")
            writeImage(inside, "png", 5, 5)
            fixture.editor.caretModel.moveToOffset(fixture.document.textLength)
            val linked = NativeImageImportService.import(
                fixture.editor,
                listOf(NativeImageImportInput.LocalFile(inside)),
            )
            check(linked is NativeImageImportResult.Success)
            check(linked.markdownTargets == listOf("images/in%20project.png"))
            check(linked.createdRelativePaths.isEmpty())

            val awkward = fixture.root.resolve("bad%2ename.png")
            writeImage(awkward, "png", 4, 4)
            val encodedExisting = NativeImageImportPolicy.encodeRelativeTarget("bad%2ename.png")
            check(NativeLocalImageResolver.decodeRelativeTarget(encodedExisting) == null) {
                "unrepresentable contained fixture unexpectedly became #147-representable"
            }
            fixture.editor.caretModel.moveToOffset(fixture.document.textLength)
            val copied = NativeImageImportService.import(
                fixture.editor,
                listOf(NativeImageImportInput.LocalFile(awkward)),
            )
            check(copied is NativeImageImportResult.Success)
            check(copied.createdRelativePaths.size == 1)
            check(copied.markdownTargets.single().startsWith("assets/"))
            check(copied.markdownTargets.single() != encodedExisting)
            check(NativeLocalImageResolver.resolve(fixture.path, copied.markdownTargets.single()) is NativeLocalImageResult.Success)
            "containedLinked=true copiedWhenDecoderRejects=true createdForLink=0 finalTargetRoundTrip=true"
        }

        private suspend fun collisionCase(): String {
            val external = newRoot("collision-source-")
            val source = external.resolve("diagram.png").also { writeImage(it, "png", 5, 4) }
            return withFixture("# collision\n") { fixture ->
                val assets = fixture.root.resolve("assets")
                Files.createDirectories(assets)
                val existing = assets.resolve("diagram.png")
                writeImage(existing, "png", 2, 2)
                val existingBytes = Files.readAllBytes(existing)
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(assets)
                fixture.editor.caretModel.moveToOffset(fixture.document.textLength)
                val result = NativeImageImportService.import(
                    fixture.editor,
                    listOf(NativeImageImportInput.LocalFile(source)),
                )
                check(result is NativeImageImportResult.Success)
                check(result.markdownTargets == listOf("assets/diagram-2.png"))
                check(existingBytes.contentEquals(Files.readAllBytes(existing))) { "pre-existing collision target was overwritten" }
                check(NativeLocalImageResolver.resolve(fixture.path, "assets/diagram-2.png") is NativeLocalImageResult.Success)
                "suffix=-2 overwrite=false preexistingBytesStable=true"
            }
        }

        private suspend fun clipboardCase(): String {
            val external = newRoot("clipboard-source-")
            val first = external.resolve("clip-a.png").also { writeImage(it, "png", 4, 3) }
            val second = external.resolve("clip-b.jpg").also { writeImage(it, "jpg", 5, 4) }
            val provider = NativeImageImportPasteProvider()
            withFixture("files:\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val transferable = FileListTransferable(listOf(first.toFile(), second.toFile()))
                    check(provider.isPasteEnabled(pasteContext(fixture, editor, transferable))) {
                        "owned file-list provider did not accept the payload"
                    }
                    editor.caretModel.moveToOffset(fixture.document.textLength)
                    val before = fixture.document.text
                    executeEditorPaste("owned-file-list", fixture, editor, transferable) {
                        check(fixture.document.text == before && fixture.file.parent.findChild("assets") == null) {
                            "file-list paste created source or assets before its deferred command boundary"
                        }
                    }
                    check(fixture.document.text.endsWith(
                        "![clip-a](assets/clip-a.png)\n![clip-b](assets/clip-b.jpg)",
                    )) { "owned EditorPaste did not insert the ordered file-list references" }
                }
            }
            val image = BufferedImage(7, 6, BufferedImage.TYPE_INT_ARGB)
            val pixel = 0x804BA6E7.toInt()
            image.setRGB(1, 2, pixel)
            val transferable = ImageTransferable(image)

            // Exercise the actual bundled Markdown image paste on the same Document as an
            // owned editor. Use a fresh fixture so the bundled PNG cannot affect the owned
            // image-name collision and undo/redo evidence below.
            withFixture("fallback:\n") { fixture ->
                withMarkFlowEditor(fixture) {
                    val regular = fixture.editor
                    val before = fixture.document.text
                    val context = pasteContext(fixture, regular, transferable)
                    check(!provider.isPasteEnabled(context) && !provider.isPastePossible(context)) {
                        "MarkFlow claimed the bundled editor's raster clipboard"
                    }
                    provider.performPaste(context)
                    check(fixture.document.text == before && fixture.file.parent.findChild("assets") == null) {
                        "direct unowned provider call changed source or created MarkFlow assets"
                    }
                    regular.caretModel.moveToOffset(fixture.document.textLength)
                    executeEditorPaste("bundled-raster", fixture, regular, transferable)
                    check(fixture.document.text == before + "![img.png](img.png)") {
                        "bundled EditorPaste did not insert its own sibling PNG reference"
                    }
                    check(fixture.file.parent.findChild("assets") == null) {
                        "bundled EditorPaste incorrectly created MarkFlow assets"
                    }
                    val bundled = checkNotNull(fixture.file.parent.findChild("img.png")) {
                        "bundled EditorPaste did not create its sibling PNG"
                    }
                    bundled.inputStream.use { stream ->
                        val png = checkNotNull(ImageIO.read(stream)) { "bundled PNG cannot be decoded" }
                        check(png.width == 7 && png.height == 6 && png.getRGB(1, 2) == pixel) {
                            "bundled PNG dimensions or pixels differ from the active raster clipboard"
                        }
                    }
                }
            }

            withFixture("before\nREPLACE\nafter\n\n") { fixture ->
                val before = fixture.document.text

                // Both production providers are live for the exact same Document. The ordinary
                // editor must not be claimed even when a caller skips the action update.
                val regularContext = pasteContext(fixture, fixture.editor, transferable)
                val expectedAfterSave = "before\n![image](assets/image.png)\nafter\n\n![image](assets/image-2.png)\n"
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    check(!provider.isPasteEnabled(regularContext)) { "unowned raster provider enabled" }
                    check(!provider.isPastePossible(regularContext)) { "unowned raster provider possible" }
                    provider.performPaste(regularContext)
                    check(fixture.document.text == before) { "unowned provider changed source" }
                    check(fixture.file.parent.findChild("assets") == null) { "unowned provider created assets" }

                    val context = pasteContext(fixture, editor, transferable)
                    checkNotNull(editor.caretModel.addCaret(editor.offsetToVisualPosition(1))) { "secondary caret was not added" }
                    check(!provider.isPasteEnabled(context)) { "multicaret raster provider enabled" }
                    provider.performPaste(context)
                    check(fixture.document.text == before) { "multicaret provider changed source" }
                    check(fixture.file.parent.findChild("assets") == null) { "multicaret provider created assets" }
                    editor.caretModel.removeSecondaryCarets()

                    val insert = before.indexOf("REPLACE")
                    editor.selectionModel.setSelection(insert, insert + "REPLACE".length)
                    check(provider.isPasteEnabled(context)) { "single-caret owned raster provider disabled" }
                    try {
                        executeEditorPaste("owned-raster-selection", fixture, editor, transferable) {
                            check(fixture.document.text == before && fixture.file.parent.findChild("assets") == null) {
                                "raster paste created source or assets before its deferred command boundary"
                            }
                            // The queued transaction must already own the original bounded PNG.
                            CopyPasteManager.getInstance().setContents(StringSelection("later clipboard payload"))
                            image.setRGB(1, 2, pixel xor 0x00FFFFFF)
                        }
                    } finally {
                        image.setRGB(1, 2, pixel)
                    }
                    val afterFirstPaste = "before\n![image](assets/image.png)\nafter\n\n"
                    check(fixture.document.text == afterFirstPaste) { "owned EditorPaste did not replace the exact selection" }
                    val firstAsset = checkNotNull(fixture.file.parent.findChild("assets")?.findChild("image.png")) {
                        "owned raster EditorPaste did not create image.png"
                    }
                    val undo = UndoManager.getInstance(project)
                    check(undo.isUndoAvailable(owned)) { "owned clipboard command has no editor undo" }
                    milestone("owned-raster-selection Undo START")
                    undo.undo(owned)
                    milestone("owned-raster-selection Undo END")
                    check(fixture.document.text == before && firstAsset.isValid) { "owned clipboard undo changed the asset or wrong source" }
                    check(undo.isRedoAvailable(owned)) { "owned clipboard command has no editor redo" }
                    milestone("owned-raster-selection Redo START")
                    undo.redo(owned)
                    milestone("owned-raster-selection Redo END")
                    check(fixture.document.text == afterFirstPaste && firstAsset.isValid) { "owned clipboard redo changed the asset or wrong source" }
                    check(firstAsset.parent.children.map { it.name } == listOf("image.png")) { "owned clipboard redo recopied the asset" }

                    val secondImage = BufferedImage(7, 6, BufferedImage.TYPE_INT_ARGB)
                    secondImage.setRGB(1, 2, pixel xor 0x00FFFFFF)
                    editor.selectionModel.removeSelection()
                    editor.caretModel.moveToOffset(fixture.document.textLength)
                    executeEditorPaste("owned-raster-eof", fixture, editor, ImageTransferable(secondImage))
                    check(fixture.document.text == expectedAfterSave.dropLast(1)) {
                        "EOF paste must not introduce its own separator"
                    }
                }

                // Normal Save adds the final separator required by the project EditorConfig.
                val documentManager = FileDocumentManager.getInstance()
                milestone("clipboard Save START")
                documentManager.saveDocument(fixture.document)
                milestone("clipboard Save END")
                check(!documentManager.isDocumentUnsaved(fixture.document)) {
                    "clipboard fixture remained dirty after Save"
                }
                check(fixture.document.text == expectedAfterSave) {
                    "normal Save did not preserve clipboard source plus the required final newline"
                }
                val primary = fixture.file.parent.findChild("assets")?.findChild("image.png")
                    ?: error("first clipboard PNG is absent from VFS")
                val secondary = fixture.file.parent.findChild("assets")?.findChild("image-2.png")
                    ?: error("second clipboard PNG is absent from VFS")
                primary.inputStream.use { stream ->
                    check(ImageIO.read(stream).getRGB(1, 2) == pixel) { "first VFS clipboard PNG pixel differs" }
                }
                val primaryPath = primary.toNioPath()
                val secondaryPath = secondary.toNioPath()
                milestone("clipboard disk verification START")
                verifyClipboardFilesOnDisk(
                    mapOf(
                        fixture.path to expectedAfterSave.toByteArray(StandardCharsets.UTF_8),
                        primaryPath to primary.contentsToByteArray(),
                        secondaryPath to secondary.contentsToByteArray(),
                    ),
                )
                withContext(Dispatchers.IO) {
                    listOf(primaryPath to pixel, secondaryPath to (pixel xor 0x00FFFFFF)).forEach { entry ->
                        val path = entry.first
                        val color = entry.second
                        val png = ImageIO.read(path.toFile())
                        check(png.width == 7 && png.height == 6 && png.getRGB(1, 2) == color) {
                            "disk clipboard PNG dimensions or pixels differ: ${path.fileName}"
                        }
                    }
                }
                milestone("clipboard disk verification END")
                milestone("clipboard reopen START")
                fixture.reopen()
                milestone("clipboard reopen END")
                check(fixture.document.text == expectedAfterSave) { "plain editor reopen changed saved clipboard source" }
                check(NativeLocalImageResolver.resolve(fixture.path, "assets/image.png") is NativeLocalImageResult.Success) {
                    "first saved clipboard PNG is not resolvable"
                }
                check(NativeLocalImageResolver.resolve(fixture.path, "assets/image-2.png") is NativeLocalImageResult.Success) {
                    "second saved clipboard PNG is not resolvable"
                }
            }
            deferredClipboardRaceCases(external, transferable)
            guardedClipboardCases(transferable)
            clipboardPriorUndoCase(transferable)
            check(!NativeImageImportTransferable.isImageImportPayload(StringSelection("/tmp/looks-like-image.png"))) {
                "plain text incorrectly grants clipboard image authority"
            }
            return "activeFileTransferable=true activeImageTransferable=true imageMaterializedPng=true " +
                "plainTextAuthority=false sameDocumentOtherEditorDelegates=true editorPasteAction=true " +
                "multicaretCreatesNothing=true selectionReplaced=true collisionNoOverwrite=true " +
                "rasterEofPaste=true clipboardUndoRedoPreservesAsset=true " +
                "savedSourceAndPngPixelsVerified=true plainEditorReopenedExact=true " +
                "commandBoundaryDeferred=true clipboardSnapshotPreserved=true " +
                "staleCaretRejected=true staleSourceRejected=true staleOwnerRejected=true " +
                "staleClipboardFileRejected=true queuedStalePasteRejected=true priorUndoPreserved=true " +
                "editUndoRejected=true guardedSelectionRejected=true guardedInsertionRejected=true " +
                "guardAddedBeforeCommitRejected=true guardedBoundaryPreserved=true queuedReadOnlyRejected=true"
        }

        private suspend fun deferredClipboardRaceCases(external: Path, transferable: Transferable) {
            withFixture("stale-caret\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val before = fixture.document.text
                    editor.caretModel.moveToOffset(before.length)
                    executeEditorPaste("stale-caret", fixture, editor, transferable) {
                        editor.caretModel.moveToOffset(0)
                    }
                    check(fixture.document.text == before) { "stale caret paste changed source" }
                    checkNoClipboardAssets(fixture)
                }
            }
            withFixture("stale-source\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val before = fixture.document.text
                    editor.caretModel.moveToOffset(before.length)
                    executeEditorPaste("stale-source", fixture, editor, transferable) {
                        WriteCommandAction.writeCommandAction(project).withName("Probe Intervening Source Edit").run<RuntimeException> {
                            fixture.document.insertString(0, "intervening\n")
                        }
                    }
                    check(fixture.document.text == "intervening\n$before") { "stale paste changed the intervening source edit" }
                    checkNoClipboardAssets(fixture)
                }
            }
            withFixture("edit-undo-race\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val document = fixture.document as DocumentEx
                    val before = document.text
                    val stamp = document.modificationStamp
                    val sequence = document.modificationSequence
                    editor.caretModel.moveToOffset(before.length)
                    executeEditorPaste("edit-undo-race", fixture, editor, transferable) {
                        WriteCommandAction.writeCommandAction(project).withName("Probe Intervening Undoable Edit").run<RuntimeException> {
                            document.insertString(0, "intervening\n")
                        }
                        val undo = UndoManager.getInstance(project)
                        check(undo.isUndoAvailable(owned))
                        undo.undo(owned)
                        editor.selectionModel.removeSelection()
                        editor.caretModel.moveToOffset(before.length)
                        check(document.text == before && document.modificationStamp == stamp) {
                            "intervening Undo did not restore the original text and restorable stamp"
                        }
                        check(document.modificationSequence > sequence) { "intervening edits lost their monotonic sequence" }
                    }
                    check(document.text == before) { "paste committed after an intervening edit and Undo" }
                    checkNoClipboardAssets(fixture)
                }
            }
            withFixture("stale-owner\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val before = fixture.document.text
                    editor.caretModel.moveToOffset(before.length)
                    try {
                        executeEditorPaste("stale-owner", fixture, editor, transferable) {
                            NativeOwnedEditor.unregister(editor)
                        }
                        check(fixture.document.text == before) { "revoked owner paste changed source" }
                        checkNoClipboardAssets(fixture)
                    } finally {
                        NativeOwnedEditor.register(editor)
                    }
                }
            }
            withFixture("queued-paste:\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val before = fixture.document.text
                    editor.caretModel.moveToOffset(before.length)
                    executeEditorPaste("queued-first", fixture, editor, transferable) {
                        // Two gestures captured against the same pre-edit source. The first
                        // may commit; the second must not be silently applied at a stale caret.
                        fireEditorPaste("queued-second", fixture, editor, transferable)
                        check(fixture.document.text == before)
                        checkNoClipboardAssets(fixture)
                    }
                    check(fixture.document.text == before + "![image](assets/image.png)") {
                        "queued stale paste added the wrong payload"
                    }
                    val assets = checkNotNull(fixture.file.parent.findChild("assets"))
                    check(assets.children.map { it.name } == listOf("image.png")) {
                        "queued stale paste created an unexpected second asset"
                    }
                }
            }
            val changed = external.resolve("changed.png")
            val modified = withContext(Dispatchers.IO) {
                writeImage(changed, "png", 3, 4)
                Files.getLastModifiedTime(changed)
            }
            withFixture("stale-file\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val before = fixture.document.text
                    editor.caretModel.moveToOffset(before.length)
                    executeEditorPaste("stale-file", fixture, editor, FileListTransferable(listOf(changed.toFile()))) {
                        writeImage(changed, "png", 7, 5)
                        Files.setLastModifiedTime(changed, FileTime.fromMillis(modified.toMillis() + 2_000))
                    }
                    check(fixture.document.text == before) { "changed clipboard file paste modified source" }
                    checkNoClipboardAssets(fixture)
                }
            }
        }

        private suspend fun guardedClipboardCases(transferable: Transferable) {
            withFixture("guarded-selection\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val before = fixture.document.text
                    val guard = fixture.document.createGuardedBlock(3, 8)
                    try {
                        owned.editor.selectionModel.setSelection(1, 10)
                        check(fixture.document.getRangeGuard(1, 10) === guard)
                        executeEditorPaste("guarded-selection", fixture, owned.editor, transferable)
                        check(fixture.document.text == before) { "image paste changed a guarded selection" }
                        checkNoClipboardAssets(fixture)
                    } finally {
                        fixture.document.removeGuardedBlock(guard)
                    }
                }
            }
            withFixture("guarded-insertion\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val before = fixture.document.text
                    val guard = fixture.document.createGuardedBlock(2, 8)
                    try {
                        owned.editor.caretModel.moveToOffset(4)
                        check(fixture.document.getOffsetGuard(4) === guard)
                        executeEditorPaste("guarded-insertion", fixture, owned.editor, transferable)
                        check(fixture.document.text == before) { "image paste inserted inside a guarded fragment" }
                        checkNoClipboardAssets(fixture)
                    } finally {
                        fixture.document.removeGuardedBlock(guard)
                    }
                }
            }
            withFixture("late-guarded-insertion\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val document = fixture.document as DocumentEx
                    val before = document.text
                    val stamp = document.modificationStamp
                    val sequence = document.modificationSequence
                    owned.editor.caretModel.moveToOffset(4)
                    var guard: RangeMarker? = null
                    try {
                        executeEditorPaste("late-guarded-insertion", fixture, owned.editor, transferable) {
                            checkNoClipboardAssets(fixture)
                            guard = document.createGuardedBlock(2, 8)
                            check(document.getOffsetGuard(4) != null)
                            check(document.modificationStamp == stamp && document.modificationSequence == sequence) {
                                "guard-only change must exercise independent range revalidation"
                            }
                        }
                        check(document.text == before) { "image paste ignored a guard added before queued commit" }
                        checkNoClipboardAssets(fixture)
                    } finally {
                        guard?.let(document::removeGuardedBlock)
                    }
                }
            }
            withFixture("guard-boundary\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val document = fixture.document
                    val before = document.text
                    val guard = document.createGuardedBlock(0, 5)
                    guard.isGreedyToRight = false
                    try {
                        owned.editor.caretModel.moveToOffset(5)
                        check(document.getOffsetGuard(5) == null)
                        executeEditorPaste("unguarded-boundary", fixture, owned.editor, transferable)
                        val expected = before.substring(0, 5) + "![image](assets/image.png)" + before.substring(5)
                        check(document.text == expected) { "non-greedy unguarded boundary incorrectly rejected the image" }
                        check(document.text.substring(guard.startOffset, guard.endOffset) == before.substring(0, 5)) {
                            "boundary paste modified guarded source"
                        }
                        check(fixture.file.parent.findChild("assets")?.findChild("image.png")?.isValid == true)
                    } finally {
                        document.removeGuardedBlock(guard)
                    }
                }
            }
            withFixture("late-read-only\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val before = fixture.document.text
                    owned.editor.caretModel.moveToOffset(before.length)
                    try {
                        executeEditorPaste("late-read-only", fixture, owned.editor, transferable) {
                            fixture.document.setReadOnly(true)
                        }
                        check(fixture.document.text == before) { "queued clipboard paste edited a read-only document" }
                        checkNoClipboardAssets(fixture)
                    } finally {
                        fixture.document.setReadOnly(false)
                    }
                }
            }
        }

        private fun checkNoClipboardAssets(fixture: Fixture) {
            check(fixture.file.parent.findChild("assets") == null &&
                !Files.exists(fixture.root.resolve("assets"), LinkOption.NOFOLLOW_LINKS)
            ) {
                "rejected deferred clipboard paste created assets"
            }
        }

        private suspend fun clipboardPriorUndoCase(transferable: Transferable) {
            withFixture("prior\n") { fixture ->
                withMarkFlowEditor(fixture) { owned ->
                    val editor = owned.editor
                    val initial = fixture.document.text
                    WriteCommandAction.writeCommandAction(project).withName("Probe Preceding Source Edit").run<RuntimeException> {
                        fixture.document.insertString(0, "edit\n")
                    }
                    val beforePaste = "edit\n$initial"
                    check(fixture.document.text == beforePaste)
                    editor.caretModel.moveToOffset(beforePaste.length)
                    executeEditorPaste("prior-undo", fixture, editor, transferable)
                    val afterPaste = beforePaste + "![image](assets/image.png)"
                    check(fixture.document.text == afterPaste)
                    val asset = checkNotNull(fixture.file.parent.findChild("assets")?.findChild("image.png"))
                    val undo = UndoManager.getInstance(project)
                    check(undo.isUndoAvailable(owned))
                    undo.undo(owned)
                    check(fixture.document.text == beforePaste && asset.isValid) { "clipboard Undo consumed prior source edit or asset" }
                    check(undo.isUndoAvailable(owned))
                    undo.undo(owned)
                    check(fixture.document.text == initial && asset.isValid) { "prior independent Undo was lost" }
                    check(undo.isRedoAvailable(owned))
                    undo.redo(owned)
                    check(fixture.document.text == beforePaste && asset.isValid) { "prior independent Redo was lost" }
                    check(undo.isRedoAvailable(owned))
                    undo.redo(owned)
                    check(fixture.document.text == afterPaste && asset.isValid) { "clipboard Redo lost source or asset" }
                    check(asset.parent.children.map { it.name } == listOf("image.png")) { "independent clipboard Redo recopied asset" }
                }
            }
        }

        private suspend fun verifyClipboardFilesOnDisk(expected: Map<Path, ByteArray>) {
            // IntelliJ may defer VFS writes. Check an independent filesystem reader after the
            // normal Save action; do not use a test-only flush or treat cached VFS bytes as disk proof.
            withContext(Dispatchers.IO) {
                var pending = expected.entries.filterNot { (path, bytes) -> diskMatches(path, bytes) }
                val matched = withTimeoutOrNull(5.seconds) {
                    while (pending.isNotEmpty()) {
                        delay(25.milliseconds)
                        pending = expected.entries.filterNot { (path, bytes) -> diskMatches(path, bytes) }
                    }
                    true
                }
                check(matched == true) {
                    "disk content did not match after Save: " +
                        pending.joinToString { entry -> entry.key.fileName.toString() }
                }
            }
        }

        private fun diskMatches(path: Path, bytes: ByteArray): Boolean = try {
            Files.readAllBytes(path).contentEquals(bytes)
        } catch (_: IOException) {
            false
        }

        private inline fun <T> withMarkFlowEditor(fixture: Fixture, block: (MarkFlowOwnedNativeFileEditor) -> T): T {
            val provider = FileEditorProviderManager.getInstance()
                .getProvider(MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                ?: error("MarkFlow production editor provider unavailable")
            val editor = provider.createEditor(project, fixture.file)
            try {
                check(editor is MarkFlowOwnedNativeFileEditor) { "owned provider did not create a MarkFlow file editor" }
                check(editor.editor !== fixture.editor && editor.editor.document === fixture.document) {
                    "owned and bundled editors do not share exactly the fixture Document"
                }
                return block(editor)
            } finally {
                provider.disposeEditor(editor)
            }
        }

        private suspend fun executeEditorPaste(
            label: String,
            fixture: Fixture,
            editor: Editor,
            transferable: Transferable,
            afterActionReturned: () -> Unit = {},
        ) {
            fireEditorPaste(label, fixture, editor, transferable)
            afterActionReturned()

            // Both the real provider's post-command transaction and this FIFO barrier are
            // scheduled on EDT in the same modality. Do not poll or manufacture source edits.
            milestone("$label paste queue START")
            val drained = withTimeoutOrNull(10.seconds) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    ApplicationManager.getApplication().invokeLater({
                        if (continuation.isActive) continuation.resume(Unit)
                    }, ModalityState.current())
                }
                true
            }
            check(drained == true) { "registered EditorPaste queue did not drain" }
            milestone("$label paste queue END")
        }

        private fun fireEditorPaste(label: String, fixture: Fixture, editor: Editor, transferable: Transferable) {
            val clipboard = CopyPasteManager.getInstance()
            milestone("$label clipboard.setContents START")
            clipboard.setContents(transferable)
            milestone("$label clipboard.setContents END")
            milestone("$label clipboard.getContents START")
            val active = checkNotNull(clipboard.getContents()) { "active clipboard is empty after setting the fixture" }
            milestone("$label clipboard.getContents END")
            when {
                transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) -> {
                    check(active.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) { "active clipboard lost file-list flavor" }
                    check(active.getTransferData(DataFlavor.javaFileListFlavor) ==
                        transferable.getTransferData(DataFlavor.javaFileListFlavor)) { "active clipboard file order or contents differ" }
                }
                transferable.isDataFlavorSupported(DataFlavor.imageFlavor) -> {
                    check(active.isDataFlavorSupported(DataFlavor.imageFlavor)) { "active clipboard lost image flavor" }
                    check(active.getTransferData(DataFlavor.imageFlavor) is Image) { "active clipboard raster is not an Image" }
                }
                else -> error("unexpected clipboard probe flavor")
            }
            // Run the registered platform action, which owns the real document-aware command
            // and write boundaries. Do not wrap the raw handler in a synthetic write command.
            val action = ActionManager.getInstance().getAction(IdeActions.ACTION_EDITOR_PASTE) as? EditorAction
                ?: error("registered EditorPaste action is unavailable or is not an EditorAction")
            milestone("$label EditorPaste START")
            action.actionPerformed(editor, pasteContext(fixture, editor, active))
            milestone("$label EditorPaste END")
        }

        private suspend fun fileDropCase(): String {
            val external = newRoot("drop-source-")
            val source = external.resolve("dropped.png").also { writeImage(it, "png", 5, 5) }
            return withFixture("LEFT\nRIGHT\n") { fixture ->
                val insertion = "LEFT\n".length
                val files = listOf(source.toFile())
                val transferable = FileListTransferable(files)
                val before = fixture.document.text
                val handler = NativeImageFileDropHandler()
                withMarkFlowEditor(fixture) { owned ->
                    check(NativeOwnedEditor.owns(owned.editor) && !NativeOwnedEditor.owns(fixture.editor))
                    fixture.editor.caretModel.moveToOffset(insertion)
                    check(!handler.handleDrop(FileDropEvent(project, transferable, files, fixture.editor))) {
                        "MarkFlow must decline automatic drop in the live sibling ordinary editor"
                    }
                    check(fixture.document.text == before && fixture.file.parent.findChild("assets") == null)
                    owned.editor.caretModel.moveToOffset(insertion)
                    // Deterministically separate accepted target capture from processing, then edit
                    // through the live sibling's shared Document before the transaction starts.
                    val stale = checkNotNull(NativeImageDropTarget.capture(owned.editor))
                    val edited = "X$before"
                    WriteCommandAction.writeCommandAction(project).withName("Probe Intervening Drop Edit").run<RuntimeException> {
                        fixture.editor.document.insertString(0, "X")
                    }
                    check(fixture.document.text == edited)
                    val inputs = listOf(NativeImageImportInput.LocalFile(source))
                    fun proveStaleDropRejected(target: NativeImageDropTarget, expectedSource: String) {
                        val rejection = NativeImageImportService.importDrop(target, inputs)
                        check(rejection is NativeImageImportResult.Failure && rejection.code == NativeImageImportFailureCode.SOURCE_CHANGED)
                        check(handler.completeAcceptedDrop(target, files)) {
                            "stale accepted drop must remain consumed rather than falling through to platform handlers"
                        }
                        check(fixture.document.text == expectedSource && fixture.file.parent.findChild("assets") == null) {
                            "a stale accepted drop changed source or created assets"
                        }
                    }
                    proveStaleDropRejected(stale, edited)
                    val undo = UndoManager.getInstance(project)
                    check(undo.isUndoAvailable(owned))
                    undo.undo(owned)
                    check(fixture.document.text == before && stale.document.modificationStamp == stale.modificationStamp)
                    check(stale.document.modificationSequence > stale.modificationSequence) {
                        "intervening drop edit/Undo did not advance the monotonic sequence"
                    }
                    proveStaleDropRejected(stale, before)
                    owned.editor.caretModel.moveToOffset(insertion)
                    val staleCaret = checkNotNull(NativeImageDropTarget.capture(owned.editor))
                    owned.editor.caretModel.moveToOffset(0)
                    proveStaleDropRejected(staleCaret, before)
                    owned.editor.caretModel.moveToOffset(insertion)
                    check(handler.handleDrop(FileDropEvent(project, transferable, files, owned.editor)))
                    check(fixture.document.text == "LEFT\n![dropped](assets/dropped.png)RIGHT\n") {
                        "owned drop handler did not insert at the platform-resolved current caret"
                    }
                    check(undo.isUndoAvailable(owned))
                    undo.undo(owned)
                    check(fixture.document.text == before)
                }
                "handled=true platformCaretOffset=$insertion insertedAtResolvedCaret=true sameDocumentOtherEditorDelegates=true staleDropRejected=true staleCaretDropRejected=true editUndoDropRejected=true ownedDropUndo=true"
            }
        }

        private suspend fun validationFailureCase(): String {
            val external = newRoot("invalid-source-")
            val unsupported = external.resolve("vector.svg").also {
                Files.writeString(it, "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>")
            }
            val mismatch = external.resolve("mismatch.png").also { writeImage(it, "jpg", 4, 4) }
            val oversized = external.resolve("oversized.png").also {
                RandomAccessFile(it.toFile(), "rw").use { file -> file.setLength(NativeLocalImageResolver.MAX_FILE_BYTES + 1) }
            }
            val dimensionBomb = external.resolve("dimension.png").also {
                Files.write(it, pngHeader(NativeLocalImageResolver.MAX_DIMENSION + 1, 1))
            }
            val pixelBomb = external.resolve("pixels.png").also { Files.write(it, pngHeader(4097, 4097)) }

            return withFixture("stable\n") { fixture ->
                val before = fixture.document.text
                val cases = listOf(
                    unsupported to NativeImageImportFailureCode.UNSUPPORTED_MEDIA,
                    mismatch to NativeImageImportFailureCode.UNSUPPORTED_MEDIA,
                    oversized to NativeImageImportFailureCode.FILE_TOO_LARGE,
                    dimensionBomb to NativeImageImportFailureCode.DIMENSIONS_TOO_LARGE,
                    pixelBomb to NativeImageImportFailureCode.DIMENSIONS_TOO_LARGE,
                )
                cases.forEach { pathAndExpected ->
                    val path = pathAndExpected.first
                    val expected = pathAndExpected.second
                    val result = NativeImageImportService.import(
                        fixture.editor,
                        listOf(NativeImageImportInput.LocalFile(path)),
                    )
                    check(result is NativeImageImportResult.Failure && result.code == expected) {
                        "unexpected failure for ${path.fileName}: $result"
                    }
                    check(fixture.document.text == before)
                    check(fixture.file.parent.findChild("assets") == null)
                }
                "unsupported=true mismatch=true oversize=true dimensionBomb=true pixelBomb=true sourceStable=true filesCreated=0"
            }
        }

        private suspend fun contextFailureCase(): String {
            val external = newRoot("context-source-")
            val source = external.resolve("context.png").also { writeImage(it, "png", 3, 3) }

            withFixture("read only\n") { fixture ->
                fixture.document.setReadOnly(true)
                try {
                    val result = NativeImageImportService.import(fixture.editor, listOf(NativeImageImportInput.LocalFile(source)))
                    check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.READ_ONLY)
                    check(fixture.file.parent.findChild("assets") == null)
                } finally {
                    fixture.document.setReadOnly(false)
                }
            }

            withFixture("multi caret\n") { fixture ->
                checkNotNull(fixture.editor.caretModel.addCaret(fixture.editor.offsetToVisualPosition(1)))
                val result = NativeImageImportService.import(fixture.editor, listOf(NativeImageImportInput.LocalFile(source)))
                check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.MULTICARET_UNSUPPORTED)
                check(fixture.file.parent.findChild("assets") == null)
            }

            val unsavedDocument = EditorFactory.getInstance().createDocument("unsaved\n")
            val unsavedEditor = EditorFactory.getInstance().createEditor(unsavedDocument, project)
            try {
                val result = NativeImageImportService.import(unsavedEditor, listOf(NativeImageImportInput.LocalFile(source)))
                check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT)
            } finally {
                EditorFactory.getInstance().releaseEditor(unsavedEditor)
            }

            val nonLocal = LightVirtualFile("remote.md", "remote\n")
            check(!nonLocal.isInLocalFileSystem)
            val nonLocalDocument = FileDocumentManager.getInstance().getDocument(nonLocal)
                ?: error("LightVirtualFile did not expose a Document")
            val nonLocalEditor = EditorFactory.getInstance().createEditor(nonLocalDocument, project)
            try {
                val result = NativeImageImportService.import(nonLocalEditor, listOf(NativeImageImportInput.LocalFile(source)))
                check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.INVALID_DOCUMENT_CONTEXT)
            } finally {
                EditorFactory.getInstance().releaseEditor(nonLocalEditor)
            }
            return "readOnlyRejected=true unsavedRejected=true nonLocalRejected=true multicaretRejected=true filesCreated=0"
        }

        private suspend fun hostileAuthorityCase(): String {
            val external = newRoot("hostile-source-")
            val valid = external.resolve("valid.png").also { writeImage(it, "png", 3, 3) }
            return withFixture("hostile\n") { fixture ->
                check(!NativeImageImportTransferable.isImageImportPayload(StringSelection(valid.toString())))
                val link = fixture.root.resolve("source-link.png")
                var symlinkSupported = true
                try {
                    Files.createSymbolicLink(link, valid)
                } catch (_: UnsupportedOperationException) {
                    symlinkSupported = false
                } catch (_: SecurityException) {
                    symlinkSupported = false
                } catch (_: IOException) {
                    symlinkSupported = false
                }
                if (symlinkSupported) {
                    val sourceResult = NativeImageImportService.import(
                        fixture.editor,
                        listOf(NativeImageImportInput.LocalFile(link)),
                    )
                    check(sourceResult is NativeImageImportResult.Failure && sourceResult.code == NativeImageImportFailureCode.INVALID_SOURCE)
                    Files.deleteIfExists(link)

                    val outsideAssets = newRoot("outside-assets-")
                    val assetsLink = fixture.root.resolve("assets")
                    Files.createSymbolicLink(assetsLink, outsideAssets)
                    val destinationResult = NativeImageImportService.import(
                        fixture.editor,
                        listOf(NativeImageImportInput.LocalFile(valid)),
                    )
                    check(
                        destinationResult is NativeImageImportResult.Failure &&
                            destinationResult.code == NativeImageImportFailureCode.DESTINATION_UNAVAILABLE
                    )
                }
                check(fixture.document.text == "hostile\n")
                "plainTextAuthority=false symlinkSupported=$symlinkSupported symlinkSourceRejected=$symlinkSupported symlinkDestinationRejected=$symlinkSupported sourceStable=true"
            }
        }

        private suspend fun rollbackCase(): String {
            val external = newRoot("rollback-source-")
            val source = external.resolve("failure.png").also { writeImage(it, "png", 4, 4) }
            withFixture("copy failure\n") { fixture ->
                val before = fixture.document.text
                val result = NativeImageImportService.import(
                    fixture.editor,
                    listOf(NativeImageImportInput.LocalFile(source)),
                    hooks = NativeImageImportTestHooks(
                        beforeAssetContentWrite = { throw IOException("injected VFS write failure") },
                    ),
                )
                check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.COPY_FAILED)
                check(fixture.document.text == before)
                check(fixture.file.parent.findChild("assets") == null) { "partial VFS file/directory survived rollback" }
            }
            withFixture("source failure\n") { fixture ->
                val before = fixture.document.text
                val result = NativeImageImportService.import(
                    fixture.editor,
                    listOf(NativeImageImportInput.LocalFile(source)),
                    hooks = NativeImageImportTestHooks(
                        beforeSourceEdit = { throw IllegalStateException("injected source command failure") },
                    ),
                )
                check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.SOURCE_EDIT_FAILED)
                check(fixture.document.text == before)
                check(fixture.file.parent.findChild("assets") == null) { "asset survived failed source command rollback" }
            }
            withFixture("guarded source failure\n") { fixture ->
                val before = fixture.document.text
                fixture.editor.caretModel.moveToOffset(4)
                var guard: RangeMarker? = null
                try {
                    val result = NativeImageImportService.import(
                        fixture.editor,
                        listOf(NativeImageImportInput.LocalFile(source)),
                        hooks = NativeImageImportTestHooks(
                            beforeSourceEdit = {
                                check(fixture.file.parent.findChild("assets")?.findChild("failure.png")?.isValid == true) {
                                    "guard rollback must be exercised after asset creation"
                                }
                                guard = fixture.document.createGuardedBlock(2, 8)
                            },
                        ),
                    )
                    check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.READ_ONLY)
                    check(fixture.document.text == before)
                    checkNoClipboardAssets(fixture)
                } finally {
                    guard?.let(fixture.document::removeGuardedBlock)
                }
            }
            return "vfsWriteFailureRolledBack=true sourceCommandFailureRolledBack=true sourceStable=true partialAssets=false " +
                "guardedSourceRollback=true"
        }

        private suspend fun rollbackDiagnosticCase(): String {
            val external = newRoot("orphan-source-")
            val source = external.resolve("orphan.png").also { writeImage(it, "png", 4, 4) }
            return withFixture("orphan proof\n") { fixture ->
                val before = fixture.document.text
                val result = NativeImageImportService.import(
                    fixture.editor,
                    listOf(NativeImageImportInput.LocalFile(source)),
                    hooks = NativeImageImportTestHooks(
                        beforeSourceEdit = { throw IllegalStateException("injected source failure") },
                        beforeRollbackDelete = { target ->
                            if (target == "assets/orphan.png") throw IOException("injected cleanup failure")
                        },
                    ),
                )
                check(result is NativeImageImportResult.Failure && result.code == NativeImageImportFailureCode.ROLLBACK_FAILED)
                check(result.orphanRelativePaths == listOf("assets/orphan.png"))
                check(fixture.document.text == before)
                check(fixture.file.parent.findChild("assets")?.findChild("orphan.png")?.isValid == true)
                check(result.message.contains("cleanup", ignoreCase = true))
                "rollbackFailureVisible=true safeOrphan=assets/orphan.png sourceStable=true inconsistencySilent=false"
            }
        }

        private suspend fun undoRedoCase(): String {
            val external = newRoot("undo-source-")
            val source = external.resolve("undo.png").also { writeImage(it, "png", 5, 5) }
            return withFixture("before undo\n") { fixture ->
                val before = fixture.document.text
                fixture.editor.caretModel.moveToOffset(fixture.document.textLength)
                val result = NativeImageImportService.import(
                    fixture.editor,
                    listOf(NativeImageImportInput.LocalFile(source)),
                )
                check(result is NativeImageImportResult.Success)
                val after = fixture.document.text
                val asset = fixture.file.parent.findChild("assets")?.findChild("undo.png")
                    ?: error("imported VFS asset missing")
                val undo = UndoManager.getInstance(project)
                check(undo.isUndoAvailable(fixture.fileEditor))
                milestone("direct-import Undo START")
                undo.undo(fixture.fileEditor)
                milestone("direct-import Undo END")
                check(fixture.document.text == before)
                check(asset.isValid) { "editor undo deleted imported asset" }
                check(undo.isRedoAvailable(fixture.fileEditor))
                milestone("direct-import Redo START")
                undo.redo(fixture.fileEditor)
                milestone("direct-import Redo END")
                check(fixture.document.text == after)
                check(asset.isValid)
                check(fixture.file.parent.findChild("assets")?.findChild("undo-2.png") == null) { "redo recopied asset" }
                "undoMarkdownOnly=true redoSamePayload=true assetPersists=true recopy=false"
            }
        }

        private suspend fun reopenPresentationCase(): String {
            val external = newRoot("reopen-source-")
            val source = external.resolve("reopen.png").also { writeImage(it, "png", 6, 5) }
            return withFixture("reopen\n") { fixture ->
                fixture.editor.caretModel.moveToOffset(fixture.document.textLength)
                val result = NativeImageImportService.import(
                    fixture.editor,
                    listOf(NativeImageImportInput.LocalFile(source)),
                )
                check(result is NativeImageImportResult.Success) { "reopen fixture import failed: $result" }
                val target = result.markdownTargets.single()
                val fileDocumentManager = FileDocumentManager.getInstance()
                fileDocumentManager.saveDocument(fixture.document)
                check(!fileDocumentManager.isDocumentUnsaved(fixture.document)) {
                    "fixture Document remained dirty after explicit save before reopen"
                }
                val expectedSource = fixture.document.text
                fixture.reopen()
                check(fixture.document.text == expectedSource) { "reopened TextEditor did not retain exact saved Markdown source" }
                check(FileDocumentManager.getInstance().getFile(fixture.document) === fixture.file) {
                    "reopened TextEditor Document is no longer backed by the fixture VirtualFile"
                }
                val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(fixture.document, 1L))
                check(plan.status == ProjectionPlanStatus.READY) { "reopened source projection degraded: ${plan.status}" }
                val resources = NativeHostResourceProjectionPlanner.plan(plan)
                val imported = resources.singleOrNull { resource ->
                    resource.kind == NativeHostResourceKind.LOCAL_IMAGE && resource.target == target
                } ?: error("imported reference did not feed #147 host-resource projection: target=$target resources=$resources")
                check(imported.sourceRange.startOffset >= 0) { "projected image source range is invalid: ${imported.sourceRange}" }
                val reopenedResolution = NativeLocalImageResolver.resolve(fixture.file.toNioPath(), target)
                check(reopenedResolution is NativeLocalImageResult.Success) {
                    "imported target did not resolve after reopen: $reopenedResolution"
                }

                ApplicationManager.getApplication().runWriteAction {
                    fixture.file.rename(this, "renamed.md")
                }
                val renamedPath = fixture.file.toNioPath()
                check(fixture.document.text == expectedSource) { "same-parent rename rewrote source" }
                val renamedResolution = NativeLocalImageResolver.resolve(renamedPath, target)
                check(renamedResolution is NativeLocalImageResult.Success) {
                    "imported target did not resolve after same-parent Markdown rename: $renamedResolution"
                }
                "reopenSourceExact=true hostProjectionTarget=true resolverSuccess=true sameParentRenameSourceStable=true"
            }
        }

        private fun pasteContext(fixture: Fixture, editor: Editor, transferable: Transferable) =
            SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.EDITOR, editor)
                .add(CommonDataKeys.VIRTUAL_FILE, fixture.file)
                .add(PasteAction.TRANSFERABLE_PROVIDER, Producer { transferable })
                .build()

        private suspend fun <T> withFixture(source: String, block: suspend (Fixture) -> T): T {
            val root = newRoot("document-")
            val path = root.resolve("document.md")
            withContext(Dispatchers.IO) {
                Files.writeString(path, source, StandardCharsets.UTF_8)
            }
            val file = vFile(path)
            val document = ReadAction.computeBlocking<Document, RuntimeException> {
                FileDocumentManager.getInstance().getDocument(file)
                    ?: error("Markdown fixture did not expose a Document")
            }
            val provider = selectPlatformTextProvider(file)
            val created = provider.createEditor(project, file)
            check(created is TextEditor) { "platform text provider returned ${created.javaClass.name}" }
            check(created.editor.document === document) {
                "platform text provider did not bind the authoritative fixture Document"
            }
            val fixture = Fixture(root, path, file, document, project, provider, created, created.editor)
            return try {
                block(fixture)
            } finally {
                fixture.dispose()
            }
        }

        private fun selectPlatformTextProvider(file: VirtualFile): FileEditorProvider {
            val provider = FileEditorProviderManager.getInstance().getProvider(PLATFORM_TEXT_EDITOR_TYPE_ID)
                ?: error("platform text editor provider is unavailable")
            check(accepts(provider, file)) {
                "platform text editor provider did not accept #151 Markdown fixture"
            }
            return provider
        }

        private fun accepts(provider: FileEditorProvider, file: VirtualFile): Boolean = runCatching {
            if (provider.acceptRequiresReadAction()) {
                ReadAction.computeBlocking<Boolean, RuntimeException> { provider.accept(project, file) }
            } else {
                provider.accept(project, file)
            }
        }.getOrElse { false }

        private fun vFile(path: Path): VirtualFile =
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: error("VirtualFile unavailable for $path")

        private fun newRoot(prefix: String): Path {
            val base = project.basePath?.let(Paths::get) ?: error("#151 probe project base path unavailable")
            return Files.createTempDirectory(base, ".markflow-$prefix").also(roots::add)
        }

        private fun writeImage(path: Path, format: String, width: Int, height: Int) {
            val imageType = if (format.equals("png", true)) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
            val image = BufferedImage(width, height, imageType)
            check(ImageIO.write(image, format, path.toFile())) { "ImageIO writer unavailable for $format" }
        }

        private fun pngHeader(width: Int, height: Int): ByteArray {
            val output = ByteArrayOutputStream()
            DataOutputStream(output).use { data ->
                data.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                val ihdr = ByteArrayOutputStream()
                DataOutputStream(ihdr).use { chunk ->
                    chunk.writeInt(width)
                    chunk.writeInt(height)
                    chunk.writeByte(8)
                    chunk.writeByte(2)
                    chunk.writeByte(0)
                    chunk.writeByte(0)
                    chunk.writeByte(0)
                }
                writeChunk(data, "IHDR", ihdr.toByteArray())
            }
            return output.toByteArray()
        }

        private fun writeChunk(output: DataOutputStream, type: String, payload: ByteArray) {
            val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
            output.writeInt(payload.size)
            output.write(typeBytes)
            output.write(payload)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(payload)
            output.writeInt(crc.value.toInt())
        }

        // Fixed scenario labels only: no source text,
        // clipboard values, file paths, dialog text or credentials.
        // A separately closed write per milestone preserves the last completed boundary even
        // when the IDE is terminated before finish() can produce the authoritative evidence.
        private fun milestone(label: String, reset: Boolean = false) {
            val line = "${Instant.now()} native-image-import $label\n"
            System.out.print(line)
            System.out.flush()
            try {
                progressOutput.parent?.let(Files::createDirectories)
                val mode = if (reset) StandardOpenOption.TRUNCATE_EXISTING else StandardOpenOption.APPEND
                Files.writeString(progressOutput, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, mode)
            } catch (failure: IOException) {
                System.err.println("native-image-import milestone write failed: ${failure.javaClass.simpleName}")
                System.err.flush()
            }
        }

        private suspend fun case(id: String, block: suspend () -> String) {
            milestone("case $id START")
            val result = try {
                CaseResult(id, "PASS", block())
            } catch (failure: Throwable) {
                val frame = failure.stackTrace.firstOrNull { it.className.startsWith("com.algorist.markflow.") }
                val location = frame?.let { " at ${it.className}.${it.methodName}:${it.lineNumber}" }.orEmpty()
                CaseResult(id, "FAIL", "${failure.javaClass.simpleName}: ${failure.message ?: "no message"}$location")
            }
            cases += result
            milestone("case $id END ${result.outcome}")
        }

        private fun finish() {
            milestone("probe finish START")
            val verdict = if (cases.isNotEmpty() && cases.all { it.outcome == "PASS" }) "PASS" else "FAIL"
            val evidence = Evidence(
                schemaVersion = 1,
                selectedSurface = SELECTED_SURFACE,
                verdict = verdict,
                ideBuild = ApplicationInfo.getInstance().build.asString(),
                cases = cases.toList(),
            )
            try {
                output.parent?.let(Files::createDirectories)
                Files.writeString(output, gson.toJson(evidence), StandardCharsets.UTF_8)
                milestone("probe evidence written")
            } finally {
                roots.asReversed().forEach { root -> runCatching { root.toFile().deleteRecursively() } }
                milestone("probe exit START")
                ApplicationManager.getApplication().exit(true, true, false)
            }
        }
    }

    private class Fixture(
        val root: Path,
        val path: Path,
        val file: VirtualFile,
        var document: Document,
        private val project: Project,
        private val provider: FileEditorProvider,
        var fileEditor: TextEditor,
        var editor: Editor,
    ) {
        private var disposed = false
        private var owner = EditorOwner.PROVIDER

        fun reopen() {
            check(owner == EditorOwner.PROVIDER) { "fixture reopen requires the provider-owned initial editor" }
            // This probe is explicitly PLATFORM_TEXT_EDITOR_NATIVE_IMAGE_IMPORT. Opening through
            // FileEditorManager also instantiates MarkFlow's PLACE_BEFORE_DEFAULT_EDITOR provider
            // on IDEA 263, contaminating this platform-text-editor fixture and potentially closing
            // an unrelated preview tab. Recreate through the same platform provider instead.
            provider.disposeEditor(fileEditor)
            owner = EditorOwner.NONE

            val reopened = provider.createEditor(project, file)
            check(reopened is TextEditor) {
                "platform text provider did not recreate the fixture with a TextEditor"
            }
            fileEditor = reopened
            editor = reopened.editor
            document = editor.document
            owner = EditorOwner.PROVIDER
        }

        fun dispose() {
            if (disposed) return
            disposed = true
            if (owner == EditorOwner.PROVIDER) {
                provider.disposeEditor(fileEditor)
            }
            owner = EditorOwner.NONE
        }

        private enum class EditorOwner {
            PROVIDER,
            NONE,
        }
    }

    private class FileListTransferable(private val files: List<File>) : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.javaFileListFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.javaFileListFlavor
        override fun getTransferData(flavor: DataFlavor): Any {
            if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
            return files
        }
    }

    private class ImageTransferable(private val image: Image) : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor
        override fun getTransferData(flavor: DataFlavor): Any {
            if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
            return image
        }
    }

    private data class CaseResult(
        val id: String,
        val outcome: String,
        val detail: String,
    )

    private data class Evidence(
        val schemaVersion: Int,
        val selectedSurface: String,
        val verdict: String,
        val ideBuild: String,
        val cases: List<CaseResult>,
    )
}
