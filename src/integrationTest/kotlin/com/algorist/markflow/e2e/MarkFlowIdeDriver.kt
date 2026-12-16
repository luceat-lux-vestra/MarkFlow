package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.model.LockSemantics
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.Editor
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.findOpenFile
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.invokeActionByShortcut
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.waitFor
import java.awt.Point
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * MarkFlow-owned boundary around the experimental JetBrains Driver API.
 * Keep this adapter limited to behavior exercised by the current acceptance slice.
 */
class MarkFlowIdeDriver(private val driver: Driver) {
    private fun selectNativeMarkdown(fileName: String): JEditorUiComponent {
        // IntelliJ's Markdown editor is a TextEditorWithPreview. Its persisted layout can be
        // preview-only, in which case the authoritative platform Editor exists but its Swing
        // component is deliberately hidden. Select the exact file first, then use the maintained
        // EditorOnly layout action in that FileEditor context before locating EditorComponentImpl.
        driver.openFile(fileName, waitForCodeAnalysis = false, isTextEditor = false)
        val file = checkNotNull(driver.findOpenFile(fileName, isTextEditor = false)) {
            "opened Markdown file not found: $fileName"
        }
        val project = driver.singleProject()
        val manager = driver.service<FileEditorManagerRemote>(project)
        val selectedFileEditor = driver.withContext(OnDispatcher.EDT) {
            // Provider coexistence intentionally lets IntelliJ remember an alternative selection.
            // Product acceptance needs the MarkFlow surface itself, so select it through the
            // maintained FileEditorManager API instead of assuming whichever provider was restored.
            manager.setSelectedEditor(file, MARKFLOW_OWNED_EDITOR_TYPE_ID)
            manager.getSelectedEditor(file)
        }
        checkNotNull(selectedFileEditor) { "selected MarkFlow FileEditor unavailable: $fileName" }

        // Driver's remote Editor.getVirtualFile() is null for this manually-owned editor and
        // FileEditor.getComponent() is a root component rather than EditorComponentImpl. Resolve the
        // exact visible editor through the read-only production bridge: same Document-backed file
        // plus an attached owned presentation controller.
        val projection = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.ideFrame()
            .xx("//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
            .list()
            .firstOrNull { editor ->
                editor.isEditable() &&
                    driver.withContext(OnDispatcher.EDT) {
                        editor.component.isShowing() &&
                            projection.fileName(editor.editor) == fileName &&
                            projection.isAttached(editor.editor)
                    }
            }
            ?: error("selected MarkFlow FileEditor has no visible owned native component: $fileName")
    }

    fun openMarkdown(fileName: String): JEditorUiComponent = selectNativeMarkdown(fileName)

    fun closeMarkdown(editor: Editor, fileName: String) {
        // Cleanup must not touch the UI component again: switching to the bundled Preview or an
        // auxiliary A/B editor can already remove JEditorUiComponent from the visible hierarchy.
        // The caller retains the actual remote native Editor opened for this case, so close the
        // already-open VirtualFile and prove that exact Editor is disposed before the next case.
        val file = checkNotNull(driver.findOpenFile(fileName, isTextEditor = false)) {
            "opened Markdown file not found for lifecycle close: $fileName"
        }
        val manager = driver.service<FileEditorManagerRemote>(driver.singleProject())
        val remoteEditor = driver.cast(editor, EditorStateRemote::class)
        driver.withContext(OnDispatcher.EDT) {
            manager.closeFile(file)
        }
        waitFor(
            message = "Markdown FileEditor and native Editor lifecycle close: $fileName",
            timeout = 20.seconds,
            getter = {
                driver.withContext(OnDispatcher.EDT) {
                    !manager.isFileOpen(file) && remoteEditor.isDisposed()
                }
            },
            checker = { closed -> closed },
        )
    }

    fun source(editor: JEditorUiComponent): String = editor.document.getText()

    fun modificationStamp(editor: JEditorUiComponent): Long =
        driver.cast(editor.document, DocumentStampRemote::class).getModificationStamp()

    fun isDirty(editor: JEditorUiComponent): Boolean =
        driver.service<FileDocumentManagerRemote>().isDocumentUnsaved(editor.document)

    fun isIdeThemeDark(): Boolean {
        val manager = driver.service<LafManagerRemote>()
        return driver.withContext(OnDispatcher.EDT) {
            manager.getCurrentUIThemeLookAndFeel().isDark()
        }
    }

    fun ideThemeId(): String {
        val manager = driver.service<LafManagerRemote>()
        return driver.withContext(OnDispatcher.EDT) {
            manager.getCurrentUIThemeLookAndFeel().getId()
        }
    }

    /** Capture the original descriptor, avoiding internal theme lookup APIs. */
    fun captureIdeThemeRestorer(): () -> Unit {
        val manager = driver.service<LafManagerRemote>()
        val original = driver.withContext(OnDispatcher.EDT) {
            manager.getCurrentUIThemeLookAndFeel()
        }
        val id = driver.withContext(OnDispatcher.EDT) { original.getId() }
        return {
            driver.withContext(OnDispatcher.EDT) {
                if (manager.getCurrentUIThemeLookAndFeel().getId() != id) {
                    manager.setCurrentUIThemeLookAndFeel(original)
                    manager.updateUI()
                }
            }
            // The enclosing () -> Unit must not infer Unit as the SDK value type.
            waitFor<String>(
                message = "IntelliJ UI theme restores exact original id",
                timeout = 20.seconds,
                getter = { ideThemeId() },
                checker = { actual -> actual == id },
            )
        }
    }

    fun switchIdeTheme(dark: Boolean) {
        val manager = driver.service<LafManagerRemote>()
        driver.withContext(OnDispatcher.EDT) {
            val target = if (dark) {
                manager.getDefaultDarkLaf()
            } else {
                manager.getDefaultLightLaf()
            }
            checkNotNull(target) {
                "IntelliJ test host does not expose the requested " +
                    (if (dark) "dark" else "light") +
                    " default UI theme"
            }
            if (manager.getCurrentUIThemeLookAndFeel().isDark() != dark) {
                manager.setCurrentUIThemeLookAndFeel(target)
                manager.updateUI()
            }
        }
        waitFor(
            message = "IntelliJ UI theme switches to " + if (dark) "dark" else "light",
            timeout = 20.seconds,
            getter = { isIdeThemeDark() },
            checker = { actual -> actual == dark },
        )
    }

    fun synchronizeExternalChanges(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction("Synchronize", component = editor.component)
    }

    fun appendAtEnd(editor: JEditorUiComponent, text: String) {
        val sourceBefore = source(editor)
        val appendOffset = sourceBefore.length

        editor.setFocus()
        waitFor(
            message = "native editor owns keyboard focus before append",
            timeout = 10.seconds,
            getter = {
                driver.withContext(OnDispatcher.EDT) {
                    editor.component.isFocusOwner()
                }
            },
            checker = { focused -> focused },
        )

        // Moving a caret does not clear an existing IntelliJ selection. Collapse any selection
        // through real keyboard interaction first so this helper's contract remains append-only
        // even when the preceding acceptance step selected source text.
        editor.keyboard { right() }
        editor.moveCaretToOffset(appendOffset)
        waitFor(
            message = "primary caret reaches the exact append boundary",
            timeout = 10.seconds,
            getter = { primaryCaretOffset(editor) },
            checker = { offset -> offset == appendOffset },
        )
        waitFor(
            message = "native editor retains keyboard focus at append boundary",
            timeout = 10.seconds,
            getter = {
                driver.withContext(OnDispatcher.EDT) {
                    editor.component.isFocusOwner()
                }
            },
            checker = { focused -> focused },
        )

        editor.keyboard {
            typeText(text, delayBetweenCharsInMs = 20)
        }
        waitFor(
            message = "real editor input appends the exact requested source",
            timeout = 10.seconds,
            getter = { source(editor) },
            checker = { actual -> actual == sourceBefore + text },
        )
    }

    fun typeText(editor: JEditorUiComponent, text: String) {
        editor.setFocus()
        editor.keyboard {
            typeText(text, delayBetweenCharsInMs = 20)
        }
    }

    fun clickText(editor: JEditorUiComponent, text: String) {
        editor.setFocus()
        editor.clickOn(text)
    }

    fun resetToSingleCaret(editor: JEditorUiComponent, offset: Int) {
        editor.setFocus()
        driver.withContext(OnDispatcher.EDT) {
            driver.cast(editor.editor, EditorStateRemote::class).getCaretModel().removeSecondaryCarets()
        }
        // moveCaretToOffset does not clear an existing selection, so collapse it through the same
        // user-level keyboard path used by appendAtEnd before positioning the sole caret.
        editor.keyboard { right() }
        editor.moveCaretToOffset(offset)
    }

    fun selectRangeWithKeyboard(editor: JEditorUiComponent, startOffset: Int, length: Int) {
        require(length > 0) { "keyboard selection length must be positive" }
        val endOffset = startOffset + length

        editor.setFocus()
        // Collapse any previous selection, then position the primary caret at the exact source
        // boundary before extending it through IntelliJ's maintained keymap action. Driver's
        // invokeActionByShortcut resolves the current shortcut and emits a real keyboard gesture,
        // avoiding the JDK-25/EAP modifier-hold instability of raw SHIFT + repeated RIGHT events.
        editor.keyboard { right() }
        editor.moveCaretToOffset(startOffset)
        waitFor(
            message = "primary caret reaches keyboard-selection start",
            timeout = 10.seconds,
            getter = { primaryCaretOffset(editor) },
            checker = { offset -> offset == startOffset },
        )

        // A shortcut dispatch is not an acknowledgement that the editor consumed the event.
        // Observe each actual selection extension before issuing the next real shortcut.
        // Fail on a missing extension rather than replaying a potentially delayed key.
        for (index in 0 until length) {
            val expectedEnd = startOffset + index + 1
            editor.invokeActionByShortcut("EditorRightWithSelection")
            // Explicit value type prevents the enclosing Unit context from affecting SDK inference.
            waitFor<Pair<Int, Int>>(
                message = "keyboard selection acknowledges shortcut ${index + 1}/$length",
                timeout = 10.seconds,
                getter = { primarySelectionRange(editor) },
                checker = { (start, end) -> start == startOffset && end == expectedEnd },
            )
        }

        waitFor<Pair<Int, Int>>(
            message = "keyboard selection covers the exact requested source range",
            timeout = 10.seconds,
            getter = { primarySelectionRange(editor) },
            checker = { (start, end) -> start == startOffset && end == endOffset },
        )
    }

    fun invokeMarkdownBold(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction(
            "org.intellij.plugins.markdown.ui.actions.styling.ToggleBoldAction",
            component = editor.component,
        )
    }

    fun indentMarkdownListItem(editor: JEditorUiComponent) {
        editor.setFocus()
        editor.invokeActionByShortcut("EditorIndentSelection")
    }

    fun unindentMarkdownListItem(editor: JEditorUiComponent) {
        editor.setFocus()
        editor.invokeActionByShortcut("EditorUnindentSelection")
    }

    fun seedMarkdownClipboard(markdown: String, plain: String, singleSourceCaret: Boolean = false) {
        val bridge = driver.utility(NativeClipboardE2EBridgeRemote::class)
        driver.withContext(OnDispatcher.EDT) {
            check(bridge.seedMarkdownAndPlain(markdown, plain, singleSourceCaret)) {
                "native Markdown clipboard E2E seed failed"
            }
        }
    }

    fun clearClipboard() {
        val bridge = driver.utility(NativeClipboardE2EBridgeRemote::class)
        driver.withContext(OnDispatcher.EDT) {
            check(bridge.clear()) { "native Markdown clipboard E2E cleanup failed" }
        }
    }

    fun paste(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction("\$Paste", component = editor.component)
    }

    fun cloneCaretBelow(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction("EditorCloneCaretBelow", component = editor.component)
    }

    fun caretCount(editor: JEditorUiComponent): Int =
        driver.withContext(OnDispatcher.EDT) {
            driver.cast(editor.editor, EditorStateRemote::class).getCaretModel().getCaretCount()
        }

    fun primaryCaretOffset(editor: JEditorUiComponent): Int =
        driver.withContext(OnDispatcher.EDT) {
            driver.cast(editor.editor, EditorStateRemote::class)
                .getCaretModel()
                .getPrimaryCaret()
                .getOffset()
        }

    fun primarySelectionRange(editor: JEditorUiComponent): Pair<Int, Int> =
        driver.withContext(OnDispatcher.EDT, semantics = LockSemantics.READ_ACTION) {
            val caret = driver.cast(editor.editor, EditorStateRemote::class)
                .getCaretModel()
                .getPrimaryCaret()
            caret.getSelectionStart() to caret.getSelectionEnd()
        }

    fun removeSecondaryCarets(editor: JEditorUiComponent) {
        driver.withContext(OnDispatcher.EDT) {
            driver.cast(editor.editor, EditorStateRemote::class).getCaretModel().removeSecondaryCarets()
        }
    }

    fun isColumnMode(editor: JEditorUiComponent): Boolean =
        driver.withContext(OnDispatcher.EDT) {
            driver.cast(editor.editor, EditorStateRemote::class).isColumnMode()
        }

    fun setColumnMode(editor: JEditorUiComponent, enabled: Boolean) {
        editor.setFocus()
        if (isColumnMode(editor) != enabled) {
            driver.invokeAction("EditorToggleColumnMode", component = editor.component)
        }
        check(isColumnMode(editor) == enabled) { "failed to set editor column mode to $enabled" }
    }

    fun undo(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction("\$Undo", component = editor.component)
    }

    fun redo(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction("\$Redo", component = editor.component)
    }

    fun assertProductionProjectionAttached(editor: JEditorUiComponent) {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        driver.withContext(OnDispatcher.EDT) {
            check(bridge.isAttached(editor.editor)) {
                "production native MarkFlow projection was not attached by normal editor opening"
            }
        }
    }

    fun isNativeProjectionAttached(editor: JEditorUiComponent): Boolean {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) {
            bridge.isAttached(editor.editor)
        }
    }

    fun isNativeProjectionPlanReady(editor: JEditorUiComponent): Boolean {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) {
            bridge.planReady(editor.editor)
        }
    }

    fun assertProductionProjectionStillAttached(editor: JEditorUiComponent) {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        driver.withContext(OnDispatcher.EDT) {
            check(bridge.isAttached(editor.editor)) {
                "production native MarkFlow projection disappeared during the acceptance scenario"
            }
        }
    }

    fun hasProjection(
        editor: JEditorUiComponent,
        kind: String,
        startOffset: Int,
        endOffset: Int,
    ): Boolean {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) {
            bridge.hasProjection(editor.editor, kind, startOffset, endOffset)
        }
    }

    fun listOwnedInlays(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.listOwnedInlays(editor.editor) }
    }

    fun listOwnedFolds(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.listOwnedFolds(editor.editor) }
    }

    fun listFullyConcealed(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.listFullyConcealed(editor.editor) }
    }

    fun listMaxDepth(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.listMaxDepth(editor.editor) }
    }

    fun taskRows(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.listTaskRows(editor.editor) }
    }

    fun checkedTasks(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.listCheckedTasks(editor.editor) }
    }

    fun taskToggles(editor: JEditorUiComponent): Long {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.listTaskToggles(editor.editor) }
    }

    fun clickFirstTaskCheckbox(editor: JEditorUiComponent) {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        val x = driver.withContext(OnDispatcher.EDT) { bridge.taskListCheckboxCenterX(editor.editor) }
        val y = driver.withContext(OnDispatcher.EDT) { bridge.taskListCheckboxCenterY(editor.editor) }
        check(x >= 0 && y >= 0) { "native task-list checkbox is not visible in the editor viewport" }
        editor.setFocus()
        editor.click(Point(x, y))
    }

    fun tableModels(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.tableModels(editor.editor) }
    }

    fun tableOwnedInlays(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.tableOwnedInlays(editor.editor) }
    }

    fun tableOwnedFolds(editor: JEditorUiComponent): Int {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.tableOwnedFolds(editor.editor) }
    }

    fun tableMouseReveals(editor: JEditorUiComponent): Long {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.tableMouseReveals(editor.editor) }
    }

    fun clickNativeTableInlay(editor: JEditorUiComponent) {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        val x = driver.withContext(OnDispatcher.EDT) { bridge.tableInlayCenterX(editor.editor) }
        val y = driver.withContext(OnDispatcher.EDT) { bridge.tableInlayCenterY(editor.editor) }
        check(x >= 0 && y >= 0) { "native table inlay is not visible in the editor viewport" }
        editor.setFocus()
        editor.click(Point(x, y))
    }

    fun derivedMouseReveals(editor: JEditorUiComponent): Long {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        return driver.withContext(OnDispatcher.EDT) { bridge.derivedMouseReveals(editor.editor) }
    }

    fun clickNativeDerivedInlay(editor: JEditorUiComponent, sourceEndOffset: Int) {
        val bridge = driver.utility(NativeProjectionE2EBridgeRemote::class)
        val x = driver.withContext(OnDispatcher.EDT) {
            bridge.derivedInlayCenterX(editor.editor, sourceEndOffset)
        }
        val y = driver.withContext(OnDispatcher.EDT) {
            bridge.derivedInlayCenterY(editor.editor, sourceEndOffset)
        }
        check(x >= 0 && y >= 0) {
            "native derived inlay is not visible for source end $sourceEndOffset"
        }
        editor.setFocus()
        editor.click(Point(x, y))
    }

    fun isFoldCollapsed(editor: JEditorUiComponent, startOffset: Int, endOffset: Int): Boolean =
        driver.withContext(OnDispatcher.EDT) {
            val remoteEditor = driver.cast(editor.editor, FoldingEditorRemote::class)
            val region = remoteEditor.getFoldingModel().getFoldRegion(startOffset, endOffset)
                ?: return@withContext false
            region.isValid() && !region.isExpanded()
        }

    fun isFoldCollapsedCovering(editor: JEditorUiComponent, startOffset: Int, endOffset: Int): Boolean =
        driver.withContext(OnDispatcher.EDT) {
            val remoteEditor = driver.cast(editor.editor, FoldingEditorRemote::class)
            remoteEditor.getFoldingModel().getAllFoldRegions().any { region ->
                region.isValid() &&
                    !region.isExpanded() &&
                    region.getStartOffset() <= startOffset &&
                    region.getEndOffset() >= endOffset
            }
        }

    fun save(editor: JEditorUiComponent, fixturePath: Path, expectedSource: String) {
        val expectedBytes = expectedSource.toByteArray(StandardCharsets.UTF_8)
        driver.invokeAction("SaveAll", component = editor.component)
        // Since Platform 2026.2, VFS writes may complete after dirty tracking clears.
        // Observe the external file, not VFS's already-updated view. Do not force a
        // flush or repeat SaveAll: the product must persist naturally.
        waitFor(
            message = "SaveAll leaves a clean Document and persists exact Markdown bytes",
            timeout = 10.seconds,
            getter = {
                observeMarkdownSave(expectedBytes, Files.readAllBytes(fixturePath), isDirty(editor))
            },
            checker = { it.complete },
        )
        check(source(editor) == expectedSource) { "SaveAll changed the authoritative Markdown source" }
        check(!isDirty(editor)) { "SaveAll left the authoritative Document dirty" }
    }

    fun close(editor: JEditorUiComponent) {
        // UI CloseContent + JEditorUiComponent.waitNotFound() is not a valid lifecycle proof.
        // The Driver locator is frame-global, so another visible editor can keep that generic
        // JEditorUiComponent selector alive after the requested file has already closed.
        // Close the exact VirtualFile through FileEditorManager and prove the retained native
        // Editor is disposed instead.
        val remoteEditor = driver.cast(editor.editor, EditorStateRemote::class)
        // A MarkFlow-owned Editor is created from the authoritative Document and does not expose
        // Editor.getVirtualFile() through Driver. Resolve the exact opened file by the read-only
        // Document-backed bridge instead; never pass a null file into FileEditorManager.closeFile().
        val fileName = driver.withContext(OnDispatcher.EDT) {
            driver.utility(NativeProjectionE2EBridgeRemote::class).fileName(editor.editor)
        } ?: error("owned native editor has no authoritative file")
        val file = checkNotNull(driver.findOpenFile(fileName, isTextEditor = false)) {
            "opened Markdown file not found for close: $fileName"
        }
        val manager = driver.service<FileEditorManagerRemote>(driver.singleProject())
        driver.withContext(OnDispatcher.EDT) {
            manager.closeFile(file)
        }
        waitFor(
            message = "FileEditor/native Editor lifecycle closes: " + file.getName(),
            timeout = 20.seconds,
            getter = {
                driver.withContext(OnDispatcher.EDT) {
                    !manager.isFileOpen(file) && remoteEditor.isDisposed()
                }
            },
            checker = { closed -> closed },
        )
    }
}

private const val MARKFLOW_OWNED_EDITOR_TYPE_ID = "markflow-owned-native"

@Remote("com.intellij.openapi.fileEditor.FileEditorManager")
private interface FileEditorManagerRemote {
    fun setSelectedEditor(file: VirtualFile, providerId: String)
    fun getSelectedEditor(file: VirtualFile): FileEditorRemote?
    fun closeFile(file: VirtualFile)
    fun isFileOpen(file: VirtualFile): Boolean
}

@Remote("com.intellij.openapi.fileEditor.FileEditor")
private interface FileEditorRemote

@Remote("com.intellij.ide.ui.LafManager")
private interface LafManagerRemote {
    fun getCurrentUIThemeLookAndFeel(): UIThemeLookAndFeelInfoRemote
    fun getDefaultLightLaf(): UIThemeLookAndFeelInfoRemote?
    fun getDefaultDarkLaf(): UIThemeLookAndFeelInfoRemote?
    fun setCurrentUIThemeLookAndFeel(lookAndFeelInfo: UIThemeLookAndFeelInfoRemote)
    fun updateUI()
}

@Remote("com.intellij.ide.ui.laf.UIThemeLookAndFeelInfo")
private interface UIThemeLookAndFeelInfoRemote {
    fun getId(): String
    fun isDark(): Boolean
}

@Remote("com.intellij.openapi.fileEditor.FileDocumentManager")
private interface FileDocumentManagerRemote {
    fun isDocumentUnsaved(document: com.intellij.driver.sdk.Document): Boolean
}

@Remote("com.intellij.openapi.editor.Document")
private interface DocumentStampRemote {
    fun getModificationStamp(): Long
}

@Remote(value = "com.algorist.markflow.editor.native.NativeClipboardE2EBridge", plugin = "com.algorist.markflow")
private interface NativeClipboardE2EBridgeRemote {
    fun seedMarkdownAndPlain(markdown: String, plain: String, singleSourceCaret: Boolean): Boolean
    fun clear(): Boolean
}

@Remote(value = "com.algorist.markflow.editor.native.NativeProjectionE2EBridge", plugin = "com.algorist.markflow")
private interface NativeProjectionE2EBridgeRemote {
    fun fileName(editor: Editor): String?
    fun isAttached(editor: Editor): Boolean
    fun planReady(editor: Editor): Boolean
    fun hasProjection(editor: Editor, kind: String, startOffset: Int, endOffset: Int): Boolean
    fun listOwnedInlays(editor: Editor): Int
    fun listOwnedFolds(editor: Editor): Int
    fun listFullyConcealed(editor: Editor): Int
    fun listMaxDepth(editor: Editor): Int
    fun listTaskRows(editor: Editor): Int
    fun listCheckedTasks(editor: Editor): Int
    fun listTaskToggles(editor: Editor): Long
    fun taskListCheckboxCenterX(editor: Editor): Int
    fun taskListCheckboxCenterY(editor: Editor): Int
    fun tableModels(editor: Editor): Int
    fun tableOwnedInlays(editor: Editor): Int
    fun tableOwnedFolds(editor: Editor): Int
    fun tableMouseReveals(editor: Editor): Long
    fun tableInlayCenterX(editor: Editor): Int
    fun tableInlayCenterY(editor: Editor): Int
    fun derivedMouseReveals(editor: Editor): Long
    fun derivedInlayCenterX(editor: Editor, sourceEndOffset: Int): Int
    fun derivedInlayCenterY(editor: Editor, sourceEndOffset: Int): Int
}

@Remote("com.intellij.openapi.editor.Editor")
private interface EditorStateRemote {
    fun getCaretModel(): CaretModelRemote
    fun isColumnMode(): Boolean
    fun isDisposed(): Boolean
}

@Remote("com.intellij.openapi.editor.CaretModel")
private interface CaretModelRemote {
    fun getCaretCount(): Int
    fun getPrimaryCaret(): CaretRemote
    fun removeSecondaryCarets()
}

@Remote("com.intellij.openapi.editor.Caret")
private interface CaretRemote {
    fun getOffset(): Int
    fun getSelectionStart(): Int
    fun getSelectionEnd(): Int
}

@Remote("com.intellij.openapi.editor.Editor")
private interface FoldingEditorRemote {
    fun getFoldingModel(): FoldingModelRemote
}

@Remote("com.intellij.openapi.editor.FoldingModel")
private interface FoldingModelRemote {
    fun getFoldRegion(startOffset: Int, endOffset: Int): FoldRegionRemote?
    fun getAllFoldRegions(): Array<FoldRegionRemote>
}

@Remote("com.intellij.openapi.editor.FoldRegion")
private interface FoldRegionRemote {
    fun getStartOffset(): Int
    fun getEndOffset(): Int
    fun isValid(): Boolean
    fun isExpanded(): Boolean
}

/** Bounded, source-redacted evidence of external disk persistence, independent of VFS. */
internal data class MarkdownSaveObservation(
    val expectedSize: Int,
    val actualSize: Int,
    val firstMismatch: Int?,
    val dirty: Boolean,
) {
    val complete: Boolean get() = !dirty && firstMismatch == null
}

internal fun observeMarkdownSave(expected: ByteArray, actual: ByteArray, dirty: Boolean): MarkdownSaveObservation {
    val sharedSize = minOf(expected.size, actual.size)
    val mismatch = (0 until sharedSize).firstOrNull { expected[it] != actual[it] }
        ?: sharedSize.takeIf { expected.size != actual.size }
    return MarkdownSaveObservation(expected.size, actual.size, mismatch, dirty)
}

internal fun checkMarkdownSaveEvidenceControls() {
    val expected = "edited  \n".toByteArray(StandardCharsets.UTF_8)
    val stale = "before  \n".toByteArray(StandardCharsets.UTF_8)
    check(!observeMarkdownSave(expected, stale, false).complete)
    check(!observeMarkdownSave(expected, expected.copyOf(expected.size - 1), false).complete)
    check(!observeMarkdownSave(expected, expected + byteArrayOf(10), false).complete)
    check(!observeMarkdownSave(expected, expected, true).complete)
    check(observeMarkdownSave(expected, expected.copyOf(), false).complete)
}
