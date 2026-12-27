package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererRuntimeFactory
import com.google.gson.GsonBuilder
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.CommandEvent
import com.intellij.openapi.command.CommandListener
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.VisualPosition
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.actionSystem.TypedAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager
import com.intellij.openapi.fileEditor.ex.IdeDocumentHistory
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.JDOMUtil
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.accessibility.ScreenReader
import com.intellij.util.ui.update.Activatable
import com.intellij.util.ui.update.UiNotifyConnector
import org.jdom.Element
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.awt.Dimension
import java.awt.event.KeyEvent
import java.awt.Rectangle
import java.awt.event.InputMethodEvent
import java.awt.image.BufferedImage
import java.awt.font.TextHitInfo
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.text.AttributedString
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleText
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JEditorPane
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.JFrame
import javax.swing.JPanel

/**
 * Maintained real-IDE runtime evidence for the production MarkFlow-owned native FileEditor.
 *
 * The probe exercises the registered production provider over the same authoritative
 * FileDocumentManager Document as the bundled editor, including JCEF-enabled and plugin-absent
 * renderer boundaries. It is evidence for the current production shell, not a shell-selection proof.
 */
internal object OwnedNativeFileEditorRuntimeProbe {
    const val OUTPUT_PROPERTY = "markflow.ownedNativeFileEditorRuntimeProbe.output"
    const val EXPECT_JCEF_PROPERTY = "markflow.ownedNativeFileEditorRuntimeProbe.expectJcef"
    private const val HISTORY_PHASE_ENV = "MARKFLOW_OWNED_HISTORY_PHASE"
    private const val HISTORY_FIXTURE = "markflow-restart-fixture.md"

    private val started = AtomicBoolean(false)

    fun startIfRequested(project: Project): Boolean {
        val output = System.getProperty(OUTPUT_PROPERTY)?.takeIf(String::isNotBlank) ?: return false
        if (!started.compareAndSet(false, true)) return true
        val historyPhase = System.getenv(HISTORY_PHASE_ENV)
        val outputPath = Paths.get(output)
        AppExecutorUtil.getAppExecutorService().execute {
            Runner(
                output = if (historyPhase == "verify") outputPath.resolveSibling("evidence-history-restart.json") else outputPath,
                project = project,
                expectJcef = System.getProperty(EXPECT_JCEF_PROPERTY) == "true",
                historyPhase = historyPhase,
            ).run()
        }
        return true
    }

    private class Runner(
        private val output: Path,
        private val project: Project,
        private val expectJcef: Boolean,
        private val historyPhase: String?,
    ) {
        private val gson = GsonBuilder().setPrettyPrinting().create()
        private val cases = mutableListOf<CaseResult>()
        private val resourceSnapshots = mutableListOf<ResourceSnapshot>()
        // Bounded diagnostic ledger (one checkpoint per observed transition, not per poll).
        // Keep partial evidence even if the strict new screen-reader case fails.
        private val screenReaderCheckpoints = mutableListOf<ScreenReaderCheckpoint>()
        private val openedFiles = mutableListOf<VirtualFile>()
        private val directEditors = mutableListOf<Pair<FileEditorProvider, TextEditor>>()
        private var tempRoot: Path? = null

        fun run() {
            try {
                check(!project.isDefault) { "owned FileEditor runtime evidence requires a real opened project" }
                check(!project.isDisposed) { "owned FileEditor runtime evidence project is disposed" }
                check(historyPhase == null || !expectJcef && historyPhase in setOf("seed", "verify")) {
                    "unexpected owned FileEditor history phase"
                }
                if (historyPhase == "verify") {
                    case("history-process-restart") { verifyRestartedEditor() }
                    finish("PASS")
                    return
                }

                case("runtime-boundary") {
                    val state = OptionalJcefProbeSupport.read()
                    val factories = onEdt { DerivedRendererRuntimeFactory.EP_NAME.extensionList.size }
                    if (expectJcef) {
                        check(state.classPresent) { "JCEF class missing in enabled owned FileEditor runtime evidence" }
                        check(state.supported) { "JCEF runtime unsupported in enabled owned FileEditor runtime evidence" }
                        check(factories >= 1) { "retained derived renderer factory missing" }
                    } else {
                        check(!state.classPresent) { "JCEF class remained visible in plugin-absent owned FileEditor runtime evidence" }
                        check(!state.supported)
                        check(factories == 0) { "renderer factory registered without optional JCEF plugin" }
                    }
                    "expectJcef=$expectJcef classPresent=${state.classPresent} supported=${state.supported} rendererFactories=$factories"
                }

                // Research-branch-only reproduction. This uses a real bundled
                // plain-text editor before opening any MarkFlow-owned editor.
                platformFormerFoldSoftWrapResearch()

                val plain = createFixture("owned-runtime-plain.md", plainSource())
                resourceSnapshots += resourceSnapshot("baseline", openFiles = 0)

                val providers = caseValue("provider-coexistence-and-ordering") {
                    val list = onEdt {
                        FileEditorProviderManager.getInstance().getProviderList(project, plain.file)
                    }
                    val ownedProvider = list.singleOrNull {
                        it.editorTypeId == MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID
                    } ?: error("production MarkFlow owned FileEditor provider is not applicable")
                    check(ownedProvider.policy.name == "PLACE_BEFORE_DEFAULT_EDITOR")
                    val nonProof = list.filter { it !== ownedProvider }
                    check(nonProof.isNotEmpty()) { "MarkFlow owned provider displaced all IntelliJ providers" }
                    val platformTextPresent = nonProof.any { it.editorTypeId == PLATFORM_TEXT_EDITOR_TYPE_ID }
                    val markdownPresent = nonProof.any { it.javaClass.name.contains("markdown", ignoreCase = true) }
                    check(platformTextPresent || markdownPresent) {
                        "no IntelliJ text/Markdown provider coexists with MarkFlow owned provider"
                    }
                    val ids = list.map { it.editorTypeId }
                    ProviderEvidence(
                        ids = ids,
                        ownedProviderIndex = ids.indexOf(ownedProvider.editorTypeId),
                        platformTextPresent = platformTextPresent,
                    ) to
                        "providers=${ids.joinToString(",")} ownedPolicy=${ownedProvider.policy.name} " +
                        "platformTextPresent=$platformTextPresent markdownProviderPresent=$markdownPresent"
                }

                val plainEditors = openFile(plain.file)
                val owned = plainEditors.filterIsInstance<MarkFlowOwnedNativeFileEditor>().singleOrNull()
                    ?: error("FileEditorManager did not create exactly one MarkFlow-owned native editor")
                val platform = plainEditors.filterIsInstance<TextEditor>().firstOrNull {
                    it !is MarkFlowOwnedNativeFileEditor
                } ?: error("FileEditorManager did not retain an IntelliJ text/Markdown editor")

                case("same-authoritative-document") {
                    check(owned.editor.document === plain.document)
                    check(platform.editor.document === plain.document)
                    check(owned.editor !== platform.editor)
                    "sameDocument=true distinctEditors=true managerEditors=${plainEditors.size}"
                }

                var alternativeProviderId: String? = null
                case("provider-selection-and-default-order") {
                    val manager = project.getService(FileEditorManager::class.java)
                    val initialSelected = onEdt { manager.getSelectedEditor(plain.file) }
                    val initialMarkFlowSelected = initialSelected === owned

                    onEdt {
                        manager.setSelectedEditor(plain.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                    }
                    check(onEdt { manager.getSelectedEditor(plain.file) } === owned) {
                        "public setSelectedEditor could not select MarkFlow provider"
                    }

                    val alternatives = providers.ids.filter {
                        it != MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID
                    }
                    var selectedAlternative: String? = null
                    for (id in alternatives) {
                        onEdt { manager.setSelectedEditor(plain.file, id) }
                        if (onEdt { manager.getSelectedEditor(plain.file) } !== owned) {
                            selectedAlternative = id
                            break
                        }
                    }
                    check(selectedAlternative != null) {
                        "could not switch back to any coexisting IntelliJ editor provider"
                    }
                    alternativeProviderId = selectedAlternative
                    onEdt {
                        manager.setSelectedEditor(plain.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                    }
                    "markFlowSelectable=true intellijSelectable=true alternative=$selectedAlternative " +
                        "initialMarkFlowSelected=$initialMarkFlowSelected ownedProviderIndex=${providers.ownedProviderIndex}"
                }

                case("presentation-ownership-isolation") {
                    check(onEdt { NativeMarkFlowProductionLifecycle.ownedController(owned.editor) != null }) {
                        "MarkFlow-owned editor has no presentation owner"
                    }
                    val leaked = plainEditors.filterIsInstance<TextEditor>()
                        .filter { it !is MarkFlowOwnedNativeFileEditor }
                        .count { NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(it.editor) }
                    check(leaked == 0) { "MarkFlow presentation leaked into $leaked IntelliJ editor(s)" }
                    val derived = requireNotNull(
                        onEdt {
                            NativeMarkFlowProductionLifecycle.ownedController(owned.editor)?.derivedEvidenceSnapshot()
                        }
                    )
                    check(derived.derivedFragments == 0)
                    check(derived.renderRequests == 0L)
                    "ownedControllers=1 leakedControllers=0 ordinaryDerivedFragments=0 renderRequests=0"
                }

                case("bidirectional-native-editing") {
                    val before = plain.document.text
                    onEdt {
                        owned.editor.caretModel.moveToOffset(0)
                        TypedAction.getInstance().actionPerformed(owned.editor, 'M', DataContext.EMPTY_CONTEXT)
                    }
                    check(plain.document.text == "M$before")
                    check(platform.editor.document.text == plain.document.text)

                    val afterOwned = plain.document.text
                    onEdt {
                        platform.editor.caretModel.moveToOffset(platform.editor.document.textLength)
                        TypedAction.getInstance().actionPerformed(platform.editor, 'I', DataContext.EMPTY_CONTEXT)
                    }
                    check(plain.document.text == afterOwned + "I")
                    check(owned.editor.document.text == plain.document.text)
                    "markFlowToIntellij=true intellijToMarkFlow=true customSyncProtocol=false"
                }

                case("native-keymap-clipboard-multicaret") {
                    val editor = owned.editor
                    onEdt {
                        editor.caretModel.removeSecondaryCarets()
                        editor.selectionModel.removeSelection()
                        editor.caretModel.moveToOffset(0)
                        val extra = editor.caretModel.addCaret(
                            editor.offsetToVisualPosition((editor.document.textLength / 3).coerceAtLeast(2))
                        )
                        check(extra != null)
                        check(editor.caretModel.caretCount == 2)
                        editor.caretModel.removeSecondaryCarets()

                        editor.selectionModel.setSelection(0, 1)
                        val copied = editor.document.text.substring(0, 1)
                        EditorActionManager.getInstance()
                            .getActionHandler(IdeActions.ACTION_EDITOR_COPY)
                            .execute(editor, null, DataContext.EMPTY_CONTEXT)
                        editor.selectionModel.removeSelection()
                        editor.caretModel.moveToOffset(editor.document.textLength)
                        val beforePasteLength = editor.document.textLength
                        WriteCommandAction.writeCommandAction(project)
                            .withName("MarkFlow Owned Runtime Clipboard Paste Proof")
                            .run<RuntimeException> {
                                EditorActionManager.getInstance()
                                    .getActionHandler(IdeActions.ACTION_EDITOR_PASTE)
                                    .execute(editor, null, DataContext.EMPTY_CONTEXT)
                            }
                        check(editor.document.textLength == beforePasteLength + copied.length)
                        check(editor.document.text.endsWith(copied))
                    }
                    check(platform.editor.document.text == plain.document.text)

                    val keymap = KeymapManager.getInstance().activeKeymap
                    check(keymap.name.isNotBlank())
                    check(keymap.getShortcuts(IdeActions.ACTION_EDITOR_COPY).isNotEmpty())
                    check(keymap.getShortcuts(IdeActions.ACTION_EDITOR_PASTE).isNotEmpty())
                    "multicaret=true copy=true paste=true keymap=${keymap.name} sharedSource=true"
                }

                case("owned-split-lifecycle-isolation") {
                    val ownedProvider = requireNotNull(
                        onEdt {
                            FileEditorProviderManager.getInstance().getProvider(
                                MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID
                            )
                        }
                    )
                    val split = onEdt { ownedProvider.createEditor(project, plain.file) }
                    check(split is MarkFlowOwnedNativeFileEditor)
                    directEditors += ownedProvider to split
                    check(split.editor.document === plain.document)
                    check(split.editor !== owned.editor)
                    onEdt {
                        owned.editor.caretModel.moveToOffset(1)
                        split.editor.caretModel.moveToOffset((plain.document.textLength / 2).coerceAtLeast(2))
                    }
                    check(onEdt { owned.editor.caretModel.offset != split.editor.caretModel.offset })
                    check(onEdt { NativeMarkFlowProductionLifecycle.ownedController(owned.editor) != null })
                    check(onEdt { NativeMarkFlowProductionLifecycle.ownedController(split.editor) != null })
                    check(MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics >= 2)
                    onEdt {
                        // A separately created provider editor has not yet been shown.
                        // A later restore must supersede an earlier pending viewport,
                        // including history saved before that editor becomes visible.
                        check(!ApplicationManager.getApplication().isUnitTestMode &&
                            !initialViewportShowing(split.editor.contentComponent)) {
                            "deferred viewport fixture must exercise a hidden editor in a real IDE"
                        }
                    }
                    val pendingConnector = onEdt {
                        val content = split.editor.contentComponent
                        val before = content.hierarchyListeners.filterIsInstance<UiNotifyConnector>().toSet()
                        val snapshot = split.getState(FileEditorStateLevel.FULL) as MarkFlowOwnedNativeFileEditorState
                        split.setState(snapshot.copy(verticalScrollOffset = 120))
                        val first = content.hierarchyListeners.filterIsInstance<UiNotifyConnector>()
                            .single { it !in before }
                        split.setState(snapshot.copy(verticalScrollOffset = 240))
                        val second = content.hierarchyListeners.filterIsInstance<UiNotifyConnector>()
                            .single { it !in before }
                        check(second !== first && content.hierarchyListeners.none { it === first }) {
                            "a superseded hidden restore retained its notification owner"
                        }
                        val pending = split.getState(FileEditorStateLevel.FULL) as MarkFlowOwnedNativeFileEditorState
                        check(pending.verticalScrollOffset == 240)
                        check(pending.caretOffset == snapshot.caretOffset)
                        second
                    }
                    val splitContent = onEdt { split.editor.contentComponent }
                    // Disposing a never-shown editor must cancel its pending restore.
                    onEdt {
                        ownedProvider.disposeEditor(split)
                        check(splitContent.hierarchyListeners.none { it === pendingConnector }) {
                            "disposal retained the pending viewport notification owner"
                        }
                    }
                    check(onEdt { split.editor.isDisposed })
                    directEditors.remove(ownedProvider to split)
                    check(onEdt { NativeMarkFlowProductionLifecycle.ownedController(owned.editor) != null })
                    verifyViewportRestoreOnShow(ownedProvider, plain)
                    "sameDocument=true perEditorCaret=true perEditorPresentation=true splitDisposed=true " +
                        "hiddenRestoreSuperseded=true hiddenRestoreDisposed=true shownRestore=true visibleRestore=true"
                }

                case("file-editor-state") {
                    val target = (plain.document.textLength / 2).coerceAtLeast(1)
                    onEdt {
                        owned.editor.caretModel.moveToOffset(target)
                        owned.editor.selectionModel.setSelection(target - 1, target)
                        owned.editor.scrollingModel.disableAnimation()
                        try {
                            owned.editor.scrollingModel.scrollVertically(160)
                        } finally {
                            owned.editor.scrollingModel.enableAnimation()
                        }
                    }
                    val savedScroll = onEdt { owned.editor.scrollingModel.verticalScrollOffset }
                    check(savedScroll > 0) { "MarkFlow-owned editor could not establish scroll state" }
                    val state = onEdt { owned.getState(FileEditorStateLevel.FULL) }
                    onEdt {
                        owned.editor.caretModel.moveToOffset(0)
                        owned.editor.selectionModel.removeSelection()
                        owned.editor.scrollingModel.scrollVertically(0)
                        owned.setState(state)
                    }
                    onEdt {
                        check(owned.editor.caretModel.offset == target)
                        check(owned.editor.selectionModel.selectionStart == target - 1)
                        check(owned.editor.selectionModel.selectionEnd == target)
                    }
                    onEdt {
                        val editor = owned.editor as EditorEx
                        val originalColumnMode = editor.isColumnMode
                        editor.isColumnMode = true
                        try {
                            val line = editor.document.lineCount / 2
                            val end = editor.document.getLineEndOffset(line)
                            val visualEnd = editor.offsetToVisualPosition(end)
                            val caret = editor.caretModel.primaryCaret
                            caret.moveToOffset(end)
                            caret.setSelection(
                                VisualPosition(visualEnd.line, visualEnd.column + 1), end,
                                VisualPosition(visualEnd.line, visualEnd.column + 3), end,
                            )
                            check(caret.hasSelection() && caret.selectionStart == end && caret.selectionEnd == end) {
                                "the native column-mode fixture must have a purely virtual selection"
                            }
                            editor.scrollingModel.disableAnimation()
                            try {
                                editor.scrollingModel.scrollVertically(editor.visualLineToY(visualEnd.line))
                            } finally {
                                editor.scrollingModel.enableAnimation()
                            }
                            val scroll = editor.scrollingModel.verticalScrollOffset
                            check(scroll > 0) { "the virtual-selection fixture must have a non-default viewport" }
                            val provider = checkNotNull(FileEditorProviderManager.getInstance().getProvider(
                                MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID,
                            ))
                            val xml = Element("state")
                            provider.writeState(owned.getState(FileEditorStateLevel.FULL), project, xml)
                            val restored = provider.readState(JDOMUtil.load(JDOMUtil.writeElement(xml)), project, lazyOf(plain.file))
                            check(restored == MarkFlowOwnedNativeFileEditorState(end, -1, -1, scroll, line)) {
                                "an offset-empty virtual selection must not erase caret and viewport history"
                            }
                        } finally {
                            editor.selectionModel.removeSelection()
                            editor.isColumnMode = originalColumnMode
                        }
                    }
                    "caret=$target selection=${target - 1}..$target stateRoundTrip=true virtualSelectionKeepsCaretAndScroll=true"
                }

                case("ime-undo-redo-save") {
                    val editor = owned.editor
                    onEdt {
                        project.getService(FileEditorManager::class.java).setSelectedEditor(
                            plain.file,
                            MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID,
                        )
                        editor.caretModel.removeSecondaryCarets()
                        editor.selectionModel.removeSelection()
                        editor.caretModel.moveToOffset(1)
                    }
                    val compositionOffset = onEdt { editor.caretModel.offset }
                    val composing = inputMethodEvent(editor, "ㅎ", committedCharacterCount = 0)
                    onEdt {
                        WriteCommandAction.writeCommandAction(project)
                            .withName("MarkFlow Owned Runtime IME Composition Proof")
                            .run<RuntimeException> { editor.contentComponent.dispatchEvent(composing) }
                    }
                    check(composing.isConsumed)
                    check(plain.document.text.substring(compositionOffset, compositionOffset + 1) == "ㅎ")

                    val committed = inputMethodEvent(editor, "한", committedCharacterCount = 1)
                    onEdt {
                        WriteCommandAction.writeCommandAction(project)
                            .withName("MarkFlow Owned Runtime IME Commit Proof")
                            .run<RuntimeException> { editor.contentComponent.dispatchEvent(committed) }
                    }
                    check(committed.isConsumed)
                    check(plain.document.text.substring(compositionOffset, compositionOffset + 1) == "한")
                    check(platform.editor.document.text == plain.document.text)

                    val beforeUndoProof = plain.document.text
                    onEdt {
                        WriteCommandAction.writeCommandAction(project)
                            .withName("MarkFlow Owned Runtime Undo Proof")
                            .run<RuntimeException> { plain.document.insertString(0, "undo-proof\n") }
                    }
                    val edited = plain.document.text
                    val undo = UndoManager.getInstance(project)
                    check(onEdt { undo.isUndoAvailable(owned) })
                    onEdt { undo.undo(owned) }
                    check(plain.document.text == beforeUndoProof)
                    check(onEdt { undo.isRedoAvailable(owned) })
                    onEdt { undo.redo(owned) }
                    check(plain.document.text == edited)

                    onEdt { FileDocumentManager.getInstance().saveDocument(plain.document) }
                    check(!FileDocumentManager.getInstance().isDocumentUnsaved(plain.document))
                    plain.file.fileSystem.refresh(false)
                    check(Files.readString(plain.path, StandardCharsets.UTF_8) == plain.document.text)
                    "ime=true undo=true redo=true save=true sharedSource=true"
                }

                case("save-close-reopen") {
                    val fixture = createFixture(
                        "owned-runtime-reopen.md",
                        "# reopen\n\nsource survives native FileEditor recreation.\n",
                    )
                    val firstOpen = openFile(fixture.file)
                    val firstOwned = firstOpen.filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                    onEdt {
                        firstOwned.editor.caretModel.moveToOffset(firstOwned.editor.document.textLength)
                        TypedAction.getInstance().actionPerformed(
                            firstOwned.editor,
                            'R',
                            DataContext.EMPTY_CONTEXT,
                        )
                        FileDocumentManager.getInstance().saveDocument(fixture.document)
                    }
                    val expected = fixture.document.text
                    closeFile(fixture.file)
                    val reopened = openFile(fixture.file)
                    val reopenedOwned = reopened.filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                    check(reopenedOwned.editor.document === fixture.document)
                    check(reopenedOwned.editor.document.text == expected)
                    fixture.file.fileSystem.refresh(false)
                    check(Files.readString(fixture.path, StandardCharsets.UTF_8) == expected)
                    closeFile(fixture.file)
                    "sameDocumentAfterReopen=true sourceStable=true save=true"
                }

                case("reference-link-resolution-editor-lifecycle") { referenceResolutionEvidence() }
                case("empty-ragged-table-editor-lifecycle") { emptyRaggedTableEvidence() }
                case("literal-code-editor-lifecycle") { literalCodeEvidence() }

                case("history-state-reopen") {
                    val source = plainSource()
                    val fixture = createFixture("owned-runtime-history-state.md", source)
                    val first = openFile(fixture.file)
                        .filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                    val expected = onEdt {
                        val manager = project.getService(FileEditorManager::class.java)
                        manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                        check(manager.getSelectedEditor(fixture.file) === first)
                        val editor = first.editor
                        val target = editor.document.getLineStartOffset(editor.document.lineCount / 2) + 4
                        val targetLine = editor.offsetToVisualPosition(target).line
                        editor.caretModel.moveToOffset(target)
                        editor.selectionModel.setSelection(target - 4, target)
                        editor.scrollingModel.disableAnimation()
                        try {
                            editor.scrollingModel.scrollVertically(editor.visualLineToY(targetLine))
                        } finally {
                            editor.scrollingModel.enableAnimation()
                        }
                        val scroll = editor.scrollingModel.verticalScrollOffset
                        check(scroll > 0) { "history fixture must have a non-default viewport" }
                        MarkFlowOwnedNativeFileEditorState(
                            caretOffset = target,
                            selectionStart = target - 4,
                            selectionEnd = target,
                            verticalScrollOffset = scroll,
                            caretLine = editor.offsetToLogicalPosition(target).line,
                        )
                    }
                    closeFile(fixture.file)
                    check(onEdt { first.editor.isDisposed }) { "history fixture editor was not disposed" }

                    onEdt {
                        // Use the platform's saver, not a hand-built provider element. This also
                        // rejects old builds whose close/reopen history worked only in memory.
                        val history = EditorHistoryManager.getInstance(project)
                        val serialized = JDOMUtil.load(JDOMUtil.writeElement(history.state))
                        val entry = serialized.getChildren("entry")
                            .single { it.getAttributeValue("file") == fixture.file.url }
                            .getChildren("provider")
                            .single {
                                it.getAttributeValue("editor-type-id") ==
                                    MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID
                            }
                        check(entry.getChild("state") != null) { "IntelliJ did not serialize MarkFlow's history state" }
                        val provider = FileEditorProviderManager.getInstance().getProvider(
                            MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID,
                        ) ?: error("MarkFlow's provider was not registered")
                        // Reload the isolated probe project's history to exercise the IDE's real
                        // deserialization callback instead of selecting one overload ourselves.
                        history.loadState(serialized)
                        check(history.getState(fixture.file, provider) == expected) {
                            "persisted editor history dropped the caret, selection, or scroll"
                        }
                    }

                    val reopened = openFile(fixture.file)
                        .filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                    val scrollingFinished = CountDownLatch(1)
                    onEdt {
                        reopened.editor.scrollingModel.runActionOnScrollingFinished { scrollingFinished.countDown() }
                    }
                    check(scrollingFinished.await(10, TimeUnit.SECONDS)) {
                        "timed out waiting for the reopened editor's viewport"
                    }
                    onEdt {
                        check(reopened.editor !== first.editor)
                        check(reopened.editor.document === fixture.document)
                        val caret = reopened.editor.caretModel.primaryCaret
                        check(caret.offset == expected.caretOffset && caret.hasSelection())
                        check(caret.selectionStart == expected.selectionStart)
                        check(caret.selectionEnd == expected.selectionEnd)
                        val actualScroll = reopened.editor.scrollingModel.verticalScrollOffset
                        check(actualScroll == expected.verticalScrollOffset) {
                            "reopened viewport: expected=${expected.verticalScrollOffset} actual=$actualScroll"
                        }
                    }
                    // A previously longer file can leave valid serialized coordinates beyond
                    // its current end. Exercise real provider deserialization and setState on
                    // the already laid-out IDE editor, not an XML-only or mock-editor round trip.
                    onEdt {
                        val editor = reopened.editor as EditorEx
                        val scrollbar = editor.scrollPane.verticalScrollBar
                        val lastOffset = editor.document.textLength
                        val currentScrollLimit = scrollbar.maximum - scrollbar.visibleAmount
                        check(lastOffset > 4 && scrollbar.visibleAmount > 0 && currentScrollLimit > scrollbar.minimum) {
                            "clamping fixture requires a laid-out editor with scrollable content"
                        }
                        val stale = MarkFlowOwnedNativeFileEditorState(
                            caretOffset = lastOffset + 128,
                            selectionStart = lastOffset - 4,
                            selectionEnd = lastOffset + 256,
                            verticalScrollOffset = currentScrollLimit + 2048,
                            caretLine = editor.document.lineCount + 32,
                        )
                        val provider = checkNotNull(FileEditorProviderManager.getInstance().getProvider(
                            MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID,
                        ))
                        fun applyPersistedState(state: MarkFlowOwnedNativeFileEditorState) {
                            val xml = Element("state")
                            provider.writeState(state, project, xml)
                            val restored = provider.readState(JDOMUtil.load(JDOMUtil.writeElement(xml)), project, lazyOf(fixture.file))
                            check(restored == state)
                            reopened.setState(restored)
                        }
                        fun checkClampedViewport() {
                            val upper = scrollbar.maximum - scrollbar.visibleAmount
                            check(stale.verticalScrollOffset > upper) { "saved viewport must exceed current scroll limit" }
                            check(editor.scrollingModel.verticalScrollOffset == upper && scrollbar.value == upper) {
                                "clamped viewport: saved=${stale.verticalScrollOffset} upper=$upper " +
                                    "actual=${editor.scrollingModel.verticalScrollOffset} scrollbar=${scrollbar.value}"
                            }
                        }
                        editor.scrollingModel.disableAnimation()
                        try {
                            applyPersistedState(stale)
                            val caret = editor.caretModel.primaryCaret
                            check(caret.offset == lastOffset && caret.hasSelection())
                            check(caret.selectionStart == lastOffset - 4 && caret.selectionEnd == lastOffset)
                            check(caret.leadSelectionOffset == lastOffset - 4)
                            checkClampedViewport()

                            applyPersistedState(stale.copy(selectionStart = lastOffset + 64))
                            check(caret.offset == lastOffset && !caret.hasSelection())
                            check(caret.selectionStart == lastOffset && caret.selectionEnd == lastOffset)
                            checkClampedViewport()
                            check(editor.document.text == source) { "restoring stale state changed Markdown source" }
                        } finally {
                            editor.scrollingModel.enableAnimation()
                        }
                    }
                    check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
                    check(fixture.document.text == source)
                    closeFile(fixture.file)
                    "platformHistoryXml=true caretSelectionRestored=true persistedScroll=true sourceStable=true " +
                        "outOfRangeCaretSelectionClamped=true outOfRangeScrollClamped=true"
                }

                case("provider-selection-persistence-finding") {
                    val alternative = requireNotNull(alternativeProviderId) {
                        "no IntelliJ alternative provider was selected earlier"
                    }
                    val fixture = createFixture(
                        "owned-runtime-selection.md",
                        "# selection\n\nprovider selection persistence finding.\n",
                    )
                    val firstOpen = openFile(fixture.file)
                    check(firstOpen.any { it is MarkFlowOwnedNativeFileEditor })
                    val manager = project.getService(FileEditorManager::class.java)
                    onEdt { manager.setSelectedEditor(fixture.file, alternative) }
                    check(onEdt { manager.getSelectedEditor(fixture.file) } !is MarkFlowOwnedNativeFileEditor)
                    closeFile(fixture.file)

                    val reopened = openFile(fixture.file)
                    check(reopened.any { it is MarkFlowOwnedNativeFileEditor })
                    val rememberedAlternative =
                        onEdt { manager.getSelectedEditor(fixture.file) } !is MarkFlowOwnedNativeFileEditor
                    closeFile(fixture.file)
                    "alternative=$alternative rememberedAlternative=$rememberedAlternative " +
                        "publicSelectionApi=true"
                }

                resourceSnapshots += resourceSnapshot("production-owned-one", openFiles = 1)

                val derivedSource = derivedSource()
                val derivedFixture = createFixture("owned-runtime-derived.md", derivedSource)
                val rendererOwnerBaseline = onEdt {
                    MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics to
                        MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics
                }
                val derivedEditors = openFile(derivedFixture.file)
                val derivedOwned = derivedEditors.filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()

                case("lazy-derived-runtime-boundary") {
                    val controller = requireNotNull(
                        onEdt { NativeMarkFlowProductionLifecycle.ownedController(derivedOwned.editor) }
                    )
                    val evidence = captureEvidenceAtRequestBoundary(controller)
                    check(evidence.derivedFragments >= 2) {
                        "expected Mermaid + KaTeX derived fragments, got ${evidence.derivedFragments}"
                    }
                    val factories = onEdt { DerivedRendererRuntimeFactory.EP_NAME.extensionList.size }
                    if (expectJcef) {
                        check(factories >= 1)
                        check(evidence.renderRequests >= 1L) {
                            "JCEF-enabled derived source never reached retained renderer runtime"
                        }
                    } else {
                        check(factories == 0)
                        check(evidence.renderRequests == 0L)
                        check(evidence.rendererFailures >= evidence.derivedFragments.toLong()) {
                            "no-JCEF derived projections did not degrade locally"
                        }
                    }
                    check(derivedOwned.editor.document.text == derivedFixture.document.text)
                    "derivedFragments=${evidence.derivedFragments} renderRequests=${evidence.renderRequests} " +
                        "rendererFailures=${evidence.rendererFailures} rendererFactories=$factories sourceEditingAlive=true"
                }
                case("derived-runtime-completion-recovery") {
                    derivedRuntimeCompletionEvidence(derivedFixture, derivedOwned, derivedSource, rendererOwnerBaseline)
                }

                case("screen-reader-transition-two-editors") {
                    screenReaderTransitionEvidence()
                }

                case("resource-sweep-1-5-20") {
                    if (expectJcef) {
                        "mode=jcef-enabled oneFileSnapshot=true fullSweep=no-jcef-companion"
                    } else {
                        closeFile(plain.file)
                        val files = (1..20).map { index ->
                            createFixture(
                                "owned-runtime-resource-$index.md",
                                "# resource $index\n\nplain markdown $index\n",
                            )
                        }
                        files.take(1).forEach { openFile(it.file) }
                        resourceSnapshots += resourceSnapshot("production-owned-1", openFiles = 1)
                        files.drop(1).take(4).forEach { openFile(it.file) }
                        resourceSnapshots += resourceSnapshot("production-owned-5", openFiles = 5)
                        files.drop(5).take(15).forEach { openFile(it.file) }
                        resourceSnapshots += resourceSnapshot("production-owned-20", openFiles = 20)
                        check(MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics >= 20)
                        check(MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics >= 20)
                        files.asReversed().forEach { closeFile(it.file) }
                        check(MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics == 0)
                        check(MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics == 0)
                        resourceSnapshots += resourceSnapshot("after-resource-cleanup", openFiles = 0)
                        "openCounts=1,5,20 cleanup=true"
                    }
                }

                if (expectJcef) closeFile(plain.file)

                case("final-lifecycle") {
                    cleanupOpenedFiles()
                    cleanupDirectEditors()
                    check(MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics == 0)
                    check(MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics == 0)
                    val leaked = onEdt {
                        EditorFactory.getInstance().allEditors.count {
                            it.project === project &&
                                FileDocumentManager.getInstance().getFile(it.document)
                                    ?.path
                                    ?.contains(".markflow-owned-runtime-") == true
                        }
                    }
                    check(leaked == 0) { "owned runtime evidence editors leaked after cleanup: $leaked" }
                    "ownedEditors=0 ownedPresentationOwners=0 leakedEvidenceEditors=0"
                }

                if (historyPhase == "seed") {
                    case("history-platform-navigation-and-restart-seed") { seedRestartedEditor() }
                }
                finish("PASS")
            } catch (failure: Throwable) {
                if (cases.none { it.id == "probe-internal-failure" }) {
                    cases += CaseResult("probe-internal-failure", "INCOMPLETE", failureDetail(failure))
                }
                finish("INCOMPLETE")
            }
        }

        /**
         * #736: actual platform ScreenReader state in the isolated IDE, two production
         * FileEditor owners sharing the authoritative Document. Do not force plan refreshes.
         * The valid ordinary rich control is heading concealment and ordinary folds (a
         * native heading need not own a heading inlay), plus table presentation.
         */
        private fun screenReaderTransitionEvidence(): String {
            val initiallyActive = onEdt { ScreenReader.isActive() }
            check(!initiallyActive) { "isolated screen reader proof must start inactive" }
            return try {
                val leaseSafety = screenReaderFoldingLeaseSafetyEvidence()
                val initiallyWrapped = screenReaderSoftWrapGeometryDiagnostic()
                screenReaderFormerFoldSourceUsabilityDiagnostic()
                // The initial soft-wrap observation is deliberately separate from
                // successful actual source/caret/navigation/edit/Undo and reflow.
                // No claim is made that previously hidden long lines wrap immediately.
                val scopedGeometry = "foldingLeaseCaretGeometry=true foldingLeaseFormerFoldKeyboardEditUndo=true formerFoldNavigationReflow=true " +
                    "foldingLeaseConflictDeferred=true foldingLeaseSafeActivityRestored=true foldingLeaseTerminalConflictDisposed=true"
                observeScreenReaderTransitions(initiallyActive) + " $leaseSafety $scopedGeometry " +
                    "initialFormerFoldSoftWrapComplete=$initiallyWrapped"
            } finally {
                // Also restore if owner construction or the pre-toggle discriminator fails.
                onEdt { ScreenReader.setActive(initiallyActive) }
            }
        }

        /**
         * #747 research only: distinguish a missing platform view invalidation
         * from MarkFlow's projection, ScreenReader listener, or renderer. Use
         * a disposable real bundled text editor and only the maintained public
         * FoldingModelEx/EditorEx operations. Observe immediate raw geometry
         * in the same EDT turn, before any caret move, edit, resize or setting
         * change. A later genuine expansion of the fixture-owned fold is an
         * independent positive control, not a proposed application workaround.
         */
        private fun platformFormerFoldSoftWrapResearch() {
            val longLine = "visible word ".repeat(110).trimEnd()
            val source = listOf("plain top", "fold start", longLine, "fold end", longLine, "tail caret here")
                .joinToString("\n", postfix = "\n")
            val fixture = createFixture("platform-former-fold-soft-wrap.txt", source)
            val document = fixture.document
            var editorUnderTest: EditorEx? = null
            var witness: FoldRegion? = null
            var enabledBefore: Boolean? = null
            fun checkpoint(stage: String, valid: Boolean, detail: String) {
                screenReaderCheckpoints += ScreenReaderCheckpoint("research747 $stage", valid, emptyList(), detail)
                check(valid) { "platform former-fold soft-wrap research invalid: $stage / $detail" }
            }
            try {
                val editors = openFile(fixture.file)
                val bundled = editors.filterIsInstance<TextEditor>().single()
                check(bundled !is MarkFlowOwnedNativeFileEditor)
                val editor = bundled.editor as EditorEx
                editorUnderTest = editor
                val model = editor.foldingModel as FoldingModelEx
                val initialMode = onEdt { ScreenReader.isActive() }
                check(!initialMode)
                onEdt {
                    val providers = FileEditorProviderManager.getInstance().getProviderList(project, fixture.file)
                    check(providers.none { it.editorTypeId == MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID })
                    check(!NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(editor))
                    check(MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics == 0)
                    check(MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics == 0)
                    val manager = project.getService(FileEditorManager::class.java)
                    manager.setSelectedEditor(fixture.file, PLATFORM_TEXT_EDITOR_TYPE_ID)
                    check(manager.getSelectedEditor(fixture.file) === bundled)
                    check(editor.document === document)
                    // Only the disposable fixture's initial soft-wrap preference
                    // is set to establish the independent long-line controls.
                    editor.settings.isUseSoftWraps = true
                    editor.reinitSettings()
                    editor.contentComponent.requestFocusInWindow()
                }
                fun pair(position: VisualPosition): Pair<Int, Int> = position.line to position.column
                fun visualWraps(line: Int): Int =
                    editor.offsetToVisualPosition(document.getLineEndOffset(line) - 2).line -
                        editor.offsetToVisualPosition(document.getLineStartOffset(line)).line
                fun visibleWrapEntries(line: Int): Int =
                    editor.softWrapModel.getSoftWrapsForLine(line).count(editor.softWrapModel::isVisible)
                fun repairMaintainedView() {
                    model.rebuild()
                    editor.reinitSettings()
                    editor.repaint(0, document.textLength)
                    editor.contentComponent.revalidate()
                    editor.component.revalidate()
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                var ready = onEdt {
                    editor.contentComponent.isFocusOwner &&
                        visualWraps(2) > 0 && visualWraps(4) > 0 &&
                        visibleWrapEntries(2) > 0 && visibleWrapEntries(4) > 0
                }
                while (!ready && System.nanoTime() < deadline) {
                    Thread.sleep(75)
                    ready = onEdt {
                        editor.contentComponent.isFocusOwner &&
                            visualWraps(2) > 0 && visualWraps(4) > 0 &&
                            visibleWrapEntries(2) > 0 && visibleWrapEntries(4) > 0
                    }
                }
                checkpoint("bundled actual preflight", ready, onEdt {
                    "bundledOnly=true markFlowOwners=0 focus=${editor.contentComponent.isFocusOwner} " +
                        "hiddenLineBefore=${visualWraps(2)} visibleControlBefore=${visualWraps(4)} " +
                        "hiddenEntriesBefore=${visibleWrapEntries(2)} visibleEntriesBefore=${visibleWrapEntries(4)}"
                })
                onEdt {
                    enabledBefore = model.isFoldingEnabled
                    check(enabledBefore == true)
                    val stamp = document.modificationStamp
                    val foldStart = document.getLineStartOffset(1)
                    val foldEnd = document.getLineEndOffset(3)
                    val tail = document.getLineStartOffset(5) + 3
                    editor.caretModel.moveToOffset(tail)
                    editor.selectionModel.setSelection(tail, tail + 2)
                    val caret = editor.caretModel.primaryCaret
                    val selection = editor.selectionModel.selectionStart to editor.selectionModel.selectionEnd
                    val focus = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    val wrapsEnabled = editor.settings.isUseSoftWraps
                    model.runBatchFoldingOperationDoNotCollapseCaret {
                        witness = model.addFoldRegion(foldStart, foldEnd, "fixture-owned foreign fold")
                        requireNotNull(witness).isExpanded = false
                    }
                    val region = requireNotNull(witness)
                    fun sameRegion(): Boolean = region.isValid && !region.isExpanded &&
                        model.getFoldRegion(foldStart, foldEnd) === region
                    fun sourceAndOwnerStable(): Boolean =
                        document.text == source && document.modificationStamp == stamp &&
                            editor.document === document && editor.caretModel.primaryCaret === caret &&
                            editor.caretModel.offset == tail &&
                            (editor.selectionModel.selectionStart to editor.selectionModel.selectionEnd) == selection &&
                            editor.settings.isUseSoftWraps == wrapsEnabled &&
                            editor.contentComponent.isFocusOwner &&
                            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner === focus &&
                            ScreenReader.isActive() == initialMode &&
                            !NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(editor)
                    val foldedMapping = pair(editor.offsetToVisualPosition(tail))
                    val foldedHiddenWraps = visualWraps(2)
                    val foldedControlWraps = visualWraps(4)
                    val foldedHiddenEntries = visibleWrapEntries(2)
                    val foldedControlEntries = visibleWrapEntries(4)
                    val foldedViewportWidth = editor.scrollingModel.visibleArea.width
                    checkpoint("actual collapsed preflight",
                        sameRegion() && model.isOffsetCollapsed(document.getLineStartOffset(2)) &&
                            foldedHiddenWraps == 0 && foldedHiddenEntries == 0 &&
                            foldedControlWraps > 0 && foldedControlEntries > 0 && sourceAndOwnerStable() &&
                            pair(caret.visualPosition) == foldedMapping && foldedViewportWidth > 0,
                        "foreignExact=${sameRegion()} hiddenFolded=$foldedHiddenWraps visibleControl=$foldedControlWraps " +
                            "hiddenEntriesFolded=$foldedHiddenEntries visibleEntriesFolded=$foldedControlEntries " +
                            "foldedCaret=${foldedMapping.first},${foldedMapping.second} " +
                            "foldedViewportWidth=$foldedViewportWidth")

                    // No MarkFlow lease, presentation owner, or ScreenReader
                    // property change participates in this direct public API path.
                    model.setFoldingEnabled(false)
                    repairMaintainedView()
                    val cachedRaw = pair(caret.visualPosition)
                    val mappedRaw = pair(editor.offsetToVisualPosition(tail))
                    val formerWraps = visualWraps(2)
                    val controlWraps = visualWraps(4)
                    val formerEntries = visibleWrapEntries(2)
                    val controlEntries = visibleWrapEntries(4)
                    val accessible = accessibleSourceStatus(editor, source)
                    val rawViewportWidth = editor.scrollingModel.visibleArea.width
                    val valid = !model.isFoldingEnabled && sameRegion() && sourceAndOwnerStable() &&
                        cachedRaw == mappedRaw && mappedRaw.first > foldedMapping.first &&
                        accessible.safe && controlWraps > 0 && controlEntries > 0 &&
                        ((formerWraps == 0 && formerEntries == 0) || (formerWraps > 0 && formerEntries > 0))
                    checkpoint("immediate raw wrap observation", valid,
                        "reproduced=${formerWraps == 0 && formerEntries == 0} formerWraps=$formerWraps " +
                            "formerEntries=$formerEntries visibleWraps=$controlWraps visibleEntries=$controlEntries " +
                            "sourceSafe=${accessible.safe} sourceChars=${accessible.accessibleCharCount} " +
                            "cachedCaretExact=${cachedRaw == mappedRaw} foreignExact=${sameRegion()} " +
                            "sourceOwnerSettingsFocusStable=${sourceAndOwnerStable()} foldingSuspended=${!model.isFoldingEnabled} " +
                            "viewportWidthBefore=$foldedViewportWidth viewportWidthAfter=$rawViewportWidth " +
                            "viewportWidthChanged=${rawViewportWidth != foldedViewportWidth}")

                    model.setFoldingEnabled(true)
                    repairMaintainedView()
                    val restoredCached = pair(caret.visualPosition)
                    val restoredMapped = pair(editor.offsetToVisualPosition(tail))
                    val restoredHiddenWraps = visualWraps(2)
                    val restoredControlWraps = visualWraps(4)
                    val restoredHiddenEntries = visibleWrapEntries(2)
                    val restoredControlEntries = visibleWrapEntries(4)
                    val restoredViewportWidth = editor.scrollingModel.visibleArea.width
                    checkpoint("verified prior restoration",
                        model.isFoldingEnabled && sameRegion() &&
                            model.isOffsetCollapsed(document.getLineStartOffset(2)) && sourceAndOwnerStable() &&
                            restoredCached == restoredMapped && restoredMapped == foldedMapping &&
                            restoredHiddenWraps == foldedHiddenWraps && restoredControlWraps == foldedControlWraps &&
                            restoredHiddenEntries == foldedHiddenEntries && restoredControlEntries == foldedControlEntries &&
                            restoredViewportWidth == foldedViewportWidth,
                        "priorEnabled=${model.isFoldingEnabled} foreignExact=${sameRegion()} " +
                            "sourceOwnerSettingsFocusStable=${sourceAndOwnerStable()} " +
                            "restoredCached=${restoredCached.first},${restoredCached.second} " +
                            "restoredMapped=${restoredMapped.first},${restoredMapped.second} " +
                            "restoredHidden=$restoredHiddenWraps restoredControl=$restoredControlWraps " +
                            "restoredHiddenEntries=$restoredHiddenEntries restoredControlEntries=$restoredControlEntries " +
                            "restoredViewportWidth=$restoredViewportWidth")

                    // Separate control: genuine normal expansion of our own
                    // fixture region after restoration and immediate capture.
                    model.runBatchFoldingOperationDoNotCollapseCaret { region.isExpanded = true }
                    val expandedWraps = visualWraps(2)
                    val expandedEntries = visibleWrapEntries(2)
                    checkpoint("normal fixture expansion control",
                        region.isExpanded && model.getFoldRegion(foldStart, foldEnd) === region &&
                            expandedWraps > 0 && expandedEntries > 0 && sourceAndOwnerStable(),
                        "expandedWraps=$expandedWraps expandedEntries=$expandedEntries " +
                            "sameRegion=${model.getFoldRegion(foldStart, foldEnd) === region} " +
                            "sourceOwnerSettingsFocusStable=${sourceAndOwnerStable()}")
                    model.runBatchFoldingOperationDoNotCollapseCaret { region.isExpanded = false }
                    check(sameRegion() && sourceAndOwnerStable())
                }
            } finally {
                try {
                    val editor = editorUnderTest
                    if (editor != null && !editor.isDisposed) onEdt {
                        val model = editor.foldingModel as FoldingModelEx
                        val prior = enabledBefore
                        if (prior != null && model.isFoldingEnabled != prior) {
                            model.setFoldingEnabled(prior)
                            model.rebuild()
                            editor.reinitSettings()
                        }
                        val region = witness
                        if (region != null && region.isValid &&
                            model.getFoldRegion(region.startOffset, region.endOffset) === region
                        ) {
                            model.runBatchFoldingOperationDoNotCollapseCaret { model.removeFoldRegion(region) }
                        }
                        Unit
                    }
                } finally {
                    closeFile(fixture.file)
                }
            }
            val disposeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var disposed = onEdt { editorUnderTest?.isDisposed == true }
            while (!disposed && System.nanoTime() < disposeDeadline) {
                Thread.sleep(75)
                disposed = onEdt { editorUnderTest?.isDisposed == true }
            }
            checkpoint("bundled fixture cleanup", disposed && MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics == 0 &&
                MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics == 0,
                "disposed=$disposed markFlowOwners=${MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics}")
        }

        private fun accessibleSourceStatus(editor: Editor, expected: String): AccessibleSourceStatus {
            ApplicationManager.getApplication().assertIsDispatchThread()
            val doc = editor.document
            val text = requireNotNull(editor.contentComponent.accessibleContext.accessibleText) {
                "native editor accessible text API missing"
            }
            val count = text.charCount
            val textExact = count == expected.length && expected.indices.all { offset ->
                text.getAtIndex(AccessibleText.CHARACTER, offset) == expected.substring(offset, offset + 1)
            }
            val fullOffsetsVisible = expected.indices.none(editor.foldingModel::isOffsetCollapsed)
            val lineOffsets = (0 until doc.lineCount).map(doc::getLineStartOffset)
            val visualLines = lineOffsets.map { editor.offsetToVisualPosition(it).line }
            val lineMappingVisible = visualLines.zipWithNext().all { (before, after) -> after > before }
            val boundedOffsets = lineOffsets.filter { it < expected.length }
            val bounds = if (count == expected.length) boundedOffsets.map(text::getCharacterBounds) else emptyList()
            val characterBoundsVisible = bounds.size == boundedOffsets.size &&
                bounds.all { it != null && it.height > 0 } &&
                bounds.zipWithNext().all { (before, after) -> before != null && after != null && after.y > before.y }
            val caret = editor.caretModel.currentCaret
            val selection = editor.selectionModel
            val caretSelectionExact = text.caretPosition == caret.offset &&
                text.selectionStart == selection.selectionStart && text.selectionEnd == selection.selectionEnd &&
                text.selectedText == selection.selectedText
            return AccessibleSourceStatus(
                count, textExact, fullOffsetsVisible, lineMappingVisible, characterBoundsVisible, caretSelectionExact,
            )
        }

        private fun screenReaderFoldingLeaseSafetyEvidence(): String {
            check(!onEdt { ScreenReader.isActive() })
            val source = (0 until 12).joinToString("\n", postfix = "\n") { index ->
                "Plain source line $index with unobscured words."
            }
            val fixture = createFixture("screen-reader-lease-safety.md", source)
            val editors = openFile(fixture.file)
            val primary = editors.filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
            val bundled = editors.filterIsInstance<TextEditor>().first { it !is MarkFlowOwnedNativeFileEditor }
            val provider = onEdt {
                val manager = project.getService(FileEditorManager::class.java)
                manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                check(manager.getSelectedEditor(fixture.file) === primary)
                FileEditorProviderManager.getInstance().getProviderList(project, fixture.file).single {
                    it.editorTypeId == MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID
                }
            }
            val secondary = onEdt {
                (provider.createEditor(project, fixture.file) as MarkFlowOwnedNativeFileEditor).also {
                    directEditors += provider to it
                }
            }
            try {
                onEdt {
                    val first = primary.editor as EditorEx
                    val second = secondary.editor as EditorEx
                    val other = bundled.editor as EditorEx
                    val firstModel = first.foldingModel as FoldingModelEx
                    val secondModel = second.foldingModel as FoldingModelEx
                    val otherModel = other.foldingModel as FoldingModelEx
                    check(first.document === fixture.document && second.document === fixture.document &&
                        other.document === fixture.document) { "lease safety fixture document authority mismatch" }
                    check(firstModel.isFoldingEnabled && secondModel.isFoldingEnabled && otherModel.isFoldingEnabled) {
                        "lease safety fixture requires initially enabled independent editors"
                    }

                    fun checkpoint(stage: String, detail: String) {
                        screenReaderCheckpoints += ScreenReaderCheckpoint(stage, true, emptyList(), detail)
                    }
                    fun assertSource(stage: String, expected: String, vararg owned: Editor) {
                        val statuses = owned.map { accessibleSourceStatus(it, expected) }
                        val ok = statuses.all { it.safe }
                        screenReaderCheckpoints += ScreenReaderCheckpoint(stage, ok, emptyList(), statuses.toString())
                        check(ok) { "$stage actual accessible/visual source mismatch: $statuses" }
                    }
                    fun fold(model: FoldingModelEx, start: Int, end: Int, collapsed: Boolean): FoldRegion {
                        var witness: FoldRegion? = null
                        model.runBatchFoldingOperationDoNotCollapseCaret {
                            witness = model.addFoldRegion(start, end, "foreign source fold")
                            witness?.isExpanded = !collapsed
                        }
                        val region = requireNotNull(witness) { "fixture foreign fold could not be installed" }
                        check(region.isExpanded == !collapsed) { "fixture foreign fold state mismatch" }
                        return region
                    }
                    val doc = fixture.document
                    val firstStart = doc.getLineStartOffset(1)
                    val firstEnd = doc.getLineEndOffset(3)
                    val secondStart = doc.getLineStartOffset(5)
                    val secondEnd = doc.getLineEndOffset(7)
                    val tail = doc.getLineStartOffset(10) + 4
                    listOf(first, second, other).forEach {
                        it.caretModel.moveToOffset(tail)
                        it.selectionModel.setSelection(tail, tail + 3)
                    }
                    val collapsedForeign = fold(firstModel, firstStart, firstEnd, collapsed = true)
                    val expandedForeign = fold(firstModel, secondStart, secondEnd, collapsed = false)
                    val bundledForeign = fold(otherModel, firstStart, firstEnd, collapsed = true)
                    // The second independent owner starts this mode with the model already
                    // disabled by its prior policy, unlike the initially enabled primary.
                    secondModel.setFoldingEnabled(false)
                    secondModel.rebuild()
                    second.repaint(0, doc.textLength)

                    fun foreignExact(shift: Int) {
                        check(firstModel.getFoldRegion(firstStart + shift, firstEnd + shift) === collapsedForeign &&
                            firstModel.getFoldRegion(secondStart + shift, secondEnd + shift) === expandedForeign &&
                            otherModel.getFoldRegion(firstStart + shift, firstEnd + shift) === bundledForeign &&
                            collapsedForeign.isValid && expandedForeign.isValid && bundledForeign.isValid &&
                            !collapsedForeign.isExpanded && expandedForeign.isExpanded && !bundledForeign.isExpanded) {
                            "foreign fold identity/state changed, shift=$shift"
                        }
                    }
                    fun caretSelection(editor: Editor): List<Int> =
                        listOf(editor.caretModel.offset, editor.selectionModel.selectionStart, editor.selectionModel.selectionEnd)
                    val caretsBefore = listOf(first, second, other).map(::caretSelection)
                    val stampBefore = doc.modificationStamp
                    foreignExact(0)

                    fun visualPair(editor: Editor): Pair<Int, Int> =
                        editor.caretModel.primaryCaret.visualPosition.let { it.line to it.column }
                    fun mappedPair(editor: Editor): Pair<Int, Int> =
                        editor.offsetToVisualPosition(editor.caretModel.primaryCaret.offset).let { it.line to it.column }
                    val cachedFolded = visualPair(first)
                    val foldedMapping = mappedPair(first)
                    val cachedBaselineExact = cachedFolded == foldedMapping && firstModel.isOffsetCollapsed(firstStart + 2)
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "lease cached caret geometry preflight", cachedBaselineExact, emptyList(),
                        "before=$cachedFolded foldedMapping=$foldedMapping",
                    )
                    check(cachedBaselineExact) { "plain source cached folded caret baseline mismatch" }

                    // Existing accessible contexts observe the platform's synchronous
                    // text-change notification, separately from source readback. No
                    // notification is forged; actual assistive tech is not attached.
                    val accessibleContexts = listOf(first, second, other).map { it.contentComponent.accessibleContext }
                    val textEvents = IntArray(accessibleContexts.size)
                    val notificationListeners = accessibleContexts.mapIndexed { index, _ ->
                        java.beans.PropertyChangeListener { event ->
                            if (event.propertyName == AccessibleContext.ACCESSIBLE_TEXT_PROPERTY) textEvents[index]++
                        }
                    }
                    try {
                        accessibleContexts.zip(notificationListeners).forEach { (context, listener) ->
                            context.addPropertyChangeListener(listener)
                        }
                        ScreenReader.setActive(true)
                    } finally {
                        accessibleContexts.zip(notificationListeners).forEach { (context, listener) ->
                            context.removePropertyChangeListener(listener)
                        }
                    }
                    checkpoint("lease ON synchronous accessible notification observation",
                        "primary=${textEvents[0]} secondary=${textEvents[1]} bundled=${textEvents[2]}")
                    // Read the cached caret BEFORE other accessible/offset readbacks can
                    // provoke a layout refresh. Never move it to make the oracle pass.
                    val cachedOn = visualPair(first)
                    val mappedOn = mappedPair(first)
                    val geometryExact = cachedBaselineExact && cachedOn == mappedOn && mappedOn.first > foldedMapping.first
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "lease cached caret visual geometry", geometryExact, emptyList(),
                        "before=$cachedFolded foldedMapping=$foldedMapping actualON=$cachedOn expectedON=$mappedOn",
                    )
                    check(geometryExact) { "screen reader cached caret geometry did not match actual source mapping" }
                    check(!firstModel.isFoldingEnabled && !secondModel.isFoldingEnabled && otherModel.isFoldingEnabled) {
                        "lease must affect only the two owned views"
                    }
                    check(listOf(first, second, other).map(::caretSelection) == caretsBefore &&
                        doc.text == source && doc.modificationStamp == stampBefore) {
                        "lease ON changed caret, selection or source"
                    }
                    foreignExact(0)
                    assertSource("lease ON actual accessible and visual source", source, first, second)
                    val bundledNegative = accessibleSourceStatus(other, source)
                    check(!bundledNegative.textExact && !bundledNegative.noCollapsedOffsets) {
                        "bundled collapsed-fold negative control did not conceal source: $bundledNegative"
                    }
                    checkpoint("lease bundled negative control", bundledNegative.toString())

                    // Attempt an actual fold addition while the owned folding policy is
                    // suspended. Existing foreign objects remain in backing storage.
                    var denied: FoldRegion? = null
                    firstModel.runBatchFoldingOperationDoNotCollapseCaret {
                        denied = firstModel.addFoldRegion(doc.getLineStartOffset(8), doc.getLineEndOffset(9), "unexpected")
                    }
                    check(denied == null) { "disabled owned model admitted a new fold" }
                    foreignExact(0)
                    checkpoint("lease new fold rejected", "disabledAddRejected=true")

                    // A deliberately attempted collapse of a test-owned foreign region
                    // is a negative control; do not let it hide text or move selection.
                    firstModel.runBatchFoldingOperationDoNotCollapseCaret { expandedForeign.isExpanded = false }
                    check(caretSelection(first) == caretsBefore[0]) {
                        "collapse attempt moved accessible caret or selection"
                    }
                    assertSource("lease collapse attempt full source", source, first)
                    firstModel.runBatchFoldingOperationDoNotCollapseCaret { expandedForeign.isExpanded = true }
                    foreignExact(0)

                    // Edit before both foreign ranges while folding is disabled. Restoring
                    // the model must account for the shifted backing region offsets.
                    first.selectionModel.removeSelection()
                    first.caretModel.moveToOffset(0)
                    check(CommonDataKeys.PROJECT.getData(first.dataContext) === project)
                    check(first.processKeyTyped(
                        KeyEvent(first.contentComponent, KeyEvent.KEY_TYPED, System.currentTimeMillis(),
                            0, KeyEvent.VK_UNDEFINED, 'Z'),
                    )) { "lease keyboard edit was rejected" }
                    val edited = "Z$source"
                    check(doc.text == edited && second.document.text == edited && other.document.text == edited)
                    foreignExact(1)
                    assertSource("lease edited actual source", edited, first, second)

                    ScreenReader.setActive(false)
                    check(firstModel.isFoldingEnabled && !secondModel.isFoldingEnabled && otherModel.isFoldingEnabled) {
                        "lease OFF did not restore each prior folding policy"
                    }
                    foreignExact(1)
                    check(firstModel.isOffsetCollapsed(firstStart + 2)) {
                        "lease OFF did not restore original foreign collapsed visibility"
                    }
                    val undo = UndoManager.getInstance(project)
                    check(undo.isUndoAvailable(primary)) { "lease edited project command not undoable" }
                    undo.undo(primary)
                    check(doc.text == source && second.document.text == source && other.document.text == source)
                    foreignExact(0)
                    checkpoint("lease prior policy and edited undo restored", "primary=true secondary=false bundled=true foreignIdentity=true")

                    ScreenReader.setActive(true)
                    assertSource("lease repeated ON actual source", source, first, second)
                    // Actual production attachment while screen reader is active; then
                    // exercise the release path while its native editor is still alive.
                    val extra = provider.createEditor(project, fixture.file) as MarkFlowOwnedNativeFileEditor
                    directEditors += provider to extra
                    val extraModel = extra.editor.foldingModel as FoldingModelEx
                    check(!extraModel.isFoldingEnabled)
                    assertSource("lease initial ON actual source", source, extra.editor)
                    check(NativeMarkFlowProductionLifecycle.releaseOwned(extra.editor))
                    check(extraModel.isFoldingEnabled) { "initial ON released owner did not restore default prior mode" }
                    provider.disposeEditor(extra)
                    directEditors.removeAll { it.second === extra }

                    check(NativeMarkFlowProductionLifecycle.releaseOwned(first))
                    check(firstModel.isFoldingEnabled && !secondModel.isFoldingEnabled && otherModel.isFoldingEnabled) {
                        "releasing first ON owner did not restore its prior mode independently"
                    }
                    foreignExact(0)
                    check(NativeMarkFlowProductionLifecycle.releaseOwned(second))
                    check(!secondModel.isFoldingEnabled && otherModel.isFoldingEnabled) {
                        "releasing initially disabled ON owner did not preserve prior policy"
                    }
                    foreignExact(0)
                    checkpoint("lease independent ON disposal restored", "primary=true secondary=false bundled=true priorDefault=true")
                }
            } finally {
                onEdt { ScreenReader.setActive(false) }
                closeFile(fixture.file)
                val entry = directEditors.single { it.second === secondary }
                onEdt { entry.first.disposeEditor(secondary) }
                directEditors.remove(entry)
            }
            return "foldingLeaseSourceSafety=true foldingLeaseBundledControl=true foldingLeasePriorStateRestored=true"
        }

        /**
         * Actual cached caret/source/multicaret geometry is required. Keep the separate
         * strict immediate formerly-hidden line wrap observation, including a false result.
         * No workaround mutates inherited preferences or foreign fold state.
         */
        private fun screenReaderSoftWrapGeometryDiagnostic(): Boolean {
            check(!onEdt { ScreenReader.isActive() })
            val longLine = "visible word ".repeat(110).trimEnd()
            val source = listOf("plain top", "fold start", longLine, "fold end", longLine, "tail caret here")
                .joinToString("\n", postfix = "\n")
            val fixture = createFixture("screen-reader-soft-wrap-geometry.md", source)
            var priorEditor: EditorEx? = null
            var priorSoftWrap: Boolean? = null
            var priorLineNumbers: Boolean? = null
            val doc = fixture.document
            var initialWrapComplete: Boolean? = null
            try {
                val owned = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                val editor = owned.editor as EditorEx
                priorEditor = editor
                priorSoftWrap = onEdt { editor.settings.isUseSoftWraps }
                priorLineNumbers = onEdt { editor.settings.isLineNumbersShown }
                fun pair(position: VisualPosition): Pair<Int, Int> = position.line to position.column
                fun wraps(line: Int): Int =
                    editor.offsetToVisualPosition(doc.getLineEndOffset(line) - 2).line -
                        editor.offsetToVisualPosition(doc.getLineStartOffset(line)).line
                onEdt {
                    val manager = project.getService(FileEditorManager::class.java)
                    manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                    check(manager.getSelectedEditor(fixture.file) === owned)
                    editor.settings.isUseSoftWraps = true
                    // A local nondefault setting is a positive preservation control.
                    editor.settings.isLineNumbersShown = !checkNotNull(priorLineNumbers)
                    editor.reinitSettings()
                    editor.contentComponent.requestFocusInWindow()
                }
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                var wrapControl = onEdt { wraps(4) }
                while (wrapControl <= 0 && System.nanoTime() < limit) {
                    Thread.sleep(100)
                    wrapControl = onEdt { wraps(4) }
                }
                screenReaderCheckpoints += ScreenReaderCheckpoint(
                    "lease soft wrap preflight", wrapControl > 0, emptyList(),
                    "visibleControlWrapLines=$wrapControl",
                )
                check(wrapControl > 0) { "soft wrap control line did not reflow" }
                // A focus request is asynchronous; distinguish real focused-editor
                // preservation from observing an initially unfocused test editor.
                val focusDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var actualFocus = onEdt { editor.contentComponent.isFocusOwner }
                while (!actualFocus && System.nanoTime() < focusDeadline) {
                    Thread.sleep(75)
                    actualFocus = onEdt { editor.contentComponent.isFocusOwner }
                }
                screenReaderCheckpoints += ScreenReaderCheckpoint(
                    "lease actual editor focus preflight", actualFocus, emptyList(),
                    "editorFocused=$actualFocus",
                )
                check(actualFocus) { "soft wrap geometry editor did not receive focus" }
                onEdt {
                    val model = editor.foldingModel as FoldingModelEx
                    val foldStart = doc.getLineStartOffset(1)
                    val foldEnd = doc.getLineEndOffset(3)
                    val offset = doc.getLineStartOffset(5) + 3
                    editor.caretModel.moveToOffset(offset)
                    editor.selectionModel.setSelection(offset, offset + 2)
                    var witness: FoldRegion? = null
                    model.runBatchFoldingOperationDoNotCollapseCaret {
                        witness = model.addFoldRegion(foldStart, foldEnd, "foreign soft-wrap fold")
                        witness?.isExpanded = false
                    }
                    val foreign = requireNotNull(witness)
                    check(!foreign.isExpanded && model.isOffsetCollapsed(foldStart + 2))
                    val before = pair(editor.caretModel.primaryCaret.visualPosition)
                    val beforeMapped = pair(editor.offsetToVisualPosition(offset))
                    val stamp = doc.modificationStamp
                    val selection = editor.selectionModel.selectionStart to editor.selectionModel.selectionEnd
                    val initialFocus = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    val initialFocused = editor.contentComponent.isFocusOwner
                    check(before == beforeMapped) { "soft-wrap baseline cached caret mismatch before mode toggle" }

                    ScreenReader.setActive(true)
                    val cachedOn = pair(editor.caretModel.primaryCaret.visualPosition)
                    val mappedOn = pair(editor.offsetToVisualPosition(offset))
                    val hiddenWraps = wraps(2)
                    val visibleWraps = wraps(4)
                    val roundTripOffset = doc.getLineEndOffset(2) - 3
                    val roundTrip = editor.visualPositionToOffset(editor.offsetToVisualPosition(roundTripOffset))
                    val sourceStatus = accessibleSourceStatus(editor, source)
                    val focusOn = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner === initialFocus &&
                        editor.contentComponent.isFocusOwner == initialFocused
                    val scopedOnSafe = cachedOn == mappedOn && mappedOn.first > beforeMapped.first &&
                        visibleWraps > 0 && roundTrip == roundTripOffset &&
                        sourceStatus.safe && !model.isFoldingEnabled && editor.caretModel.offset == offset &&
                        (editor.selectionModel.selectionStart to editor.selectionModel.selectionEnd) == selection &&
                        doc.text == source && doc.modificationStamp == stamp &&
                        model.getFoldRegion(foldStart, foldEnd) === foreign && !foreign.isExpanded &&
                        focusOn && initialFocused
                    val onSafe = scopedOnSafe && hiddenWraps > 0
                    initialWrapComplete = hiddenWraps > 0
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "lease soft wrap ON actual geometry", onSafe, emptyList(),
                        "before=$before cachedON=$cachedOn mappedON=$mappedOn hiddenWrapLines=$hiddenWraps " +
                            "visibleWrapLines=$visibleWraps roundTrip=$roundTrip/$roundTripOffset source=$sourceStatus " +
                            "focusPreserved=$focusOn editorFocusedBefore=$initialFocused",
                    )
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "lease soft wrap ON scoped caret and source geometry", scopedOnSafe, emptyList(),
                        "initialFormerFoldSoftWrapComplete=${initialWrapComplete} hiddenWrapLines=$hiddenWraps",
                    )
                    check(scopedOnSafe) { "screen reader caret, source, focus or visible control geometry failed" }

                    ScreenReader.setActive(false)
                    val cachedOff = pair(editor.caretModel.primaryCaret.visualPosition)
                    val mappedOff = pair(editor.offsetToVisualPosition(offset))
                    val focusOff = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner === initialFocus &&
                        editor.contentComponent.isFocusOwner == initialFocused
                    val offSafe = cachedOff == mappedOff && mappedOff == beforeMapped &&
                        model.isFoldingEnabled && model.getFoldRegion(foldStart, foldEnd) === foreign &&
                        !foreign.isExpanded && model.isOffsetCollapsed(foldStart + 2) &&
                        editor.caretModel.offset == offset &&
                        (editor.selectionModel.selectionStart to editor.selectionModel.selectionEnd) == selection &&
                        doc.text == source && doc.modificationStamp == stamp && focusOff && initialFocused
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "lease soft wrap OFF actual geometry", offSafe, emptyList(),
                        "before=$before cachedOFF=$cachedOff mappedOFF=$mappedOff foreignRestored=${!foreign.isExpanded} " +
                            "focusPreserved=$focusOff editorFocusedBefore=$initialFocused",
                    )
                    check(offSafe) { "screen reader OFF actual geometry or focus did not restore" }

                    // A second distinct actual caret below the folded area, with an
                    // independent selection, must remain the same object and lead
                    // offset when the supported editor layout reinitialization runs.
                    val primaryCaret = editor.caretModel.primaryCaret
                    val secondOffset = doc.getLineStartOffset(4) + 11
                    val extraCaret = requireNotNull(editor.caretModel.addCaret(
                        editor.offsetToLogicalPosition(secondOffset), false,
                    )) { "multicaret geometry control could not add a distinct caret" }
                    extraCaret.setSelection(secondOffset, secondOffset + 4)
                    fun caretState(caret: com.intellij.openapi.editor.Caret): List<Int> =
                        listOf(caret.offset, caret.selectionStart, caret.selectionEnd, caret.leadSelectionOffset)
                    fun editorSettings(): List<Boolean> = listOf(
                        editor.settings.isUseSoftWraps, editor.settings.isLineNumbersShown,
                        editor.settings.isCaretRowShown, editor.settings.isVirtualSpace,
                    )
                    val beforeCarets = editor.caretModel.allCarets.toList()
                    val beforeStates = beforeCarets.map(::caretState)
                    val beforeSettings = editorSettings()
                    val beforeFont = editor.colorsScheme.editorFontSize
                    val focusBefore = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    val wasEditorFocused = editor.contentComponent.isFocusOwner
                    check(beforeCarets.size == 2 && beforeCarets.all { it.hasSelection() } &&
                        editor.caretModel.primaryCaret === primaryCaret && beforeCarets.all { it.isValid })
                    check(beforeSettings[0] && beforeSettings[1] == !checkNotNull(priorLineNumbers))
                    fun verifyMulti(stage: String, active: Boolean) {
                        // Read direct cached positions before offset mapping can refresh
                        // a view. Compare identities and selection direction, not just counts.
                        val actualCarets = editor.caretModel.allCarets
                        val cached = actualCarets.map { pair(it.visualPosition) }
                        val mapped = actualCarets.map { pair(editor.offsetToVisualPosition(it.offset)) }
                        val sameCarets = actualCarets.size == beforeCarets.size &&
                            beforeCarets.all { old -> actualCarets.any { it === old } && old.isValid }
                        val exactSelections = beforeCarets.map(::caretState) == beforeStates
                        val sameFocus = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner === focusBefore &&
                            editor.contentComponent.isFocusOwner == wasEditorFocused
                        val sameSettings = editorSettings() == beforeSettings &&
                            editor.colorsScheme.editorFontSize == beforeFont
                        val foreignExact = model.getFoldRegion(foldStart, foldEnd) === foreign && !foreign.isExpanded
                        val sourceExact = doc.text == source && doc.modificationStamp == stamp
                        val policyExact = model.isFoldingEnabled == !active
                        val selected = project.getService(FileEditorManager::class.java).getSelectedEditor(fixture.file) === owned
                        val raw = if (active) accessibleSourceStatus(editor, source) else null
                        val rawExact = raw == null || raw.textExact && raw.noCollapsedOffsets &&
                            raw.visualLineMapping && raw.characterBoundsVisible
                        val safe = sameCarets && exactSelections && cached == mapped &&
                            sameFocus && wasEditorFocused && sameSettings && foreignExact && sourceExact && policyExact &&
                            selected && rawExact && editor.caretModel.primaryCaret === primaryCaret
                        screenReaderCheckpoints += ScreenReaderCheckpoint(
                            stage, safe, emptyList(),
                            "carets=${actualCarets.size} identity=$sameCarets selections=$exactSelections " +
                                "cached=$cached mapped=$mapped focusPreserved=$sameFocus editorFocusedBefore=$wasEditorFocused " +
                                "settingsPreserved=$sameSettings selected=$selected foreign=$foreignExact source=$sourceExact " +
                                "primarySame=${editor.caretModel.primaryCaret === primaryCaret} rawExact=$rawExact " +
                                "policyCorrect=$policyExact",
                        )
                        check(safe) { "$stage failed actual multicaret/source/focus/settings preservation" }
                    }
                    ScreenReader.setActive(true)
                    verifyMulti("lease soft wrap multicaret ON", true)
                    ScreenReader.setActive(false)
                    verifyMulti("lease soft wrap multicaret OFF", false)
                }
            } finally {
                try {
                    onEdt {
                        ScreenReader.setActive(false)
                        val editor = priorEditor
                        val prior = priorSoftWrap
                        val lineNumbers = priorLineNumbers
                        if (editor != null && !editor.isDisposed && prior != null) {
                            editor.settings.isUseSoftWraps = prior
                            if (lineNumbers != null) editor.settings.isLineNumbersShown = lineNumbers
                            editor.reinitSettings()
                        }
                    }
                } finally {
                    closeFile(fixture.file)
                }
            }
            return checkNotNull(initialWrapComplete) { "missing immediate former-fold wrap observation" }
        }

        /**
         * Read/edit/Undo via actual keyboard and horizontal visibility of a previously
         * folded long line. This is a separate source usability requirement; it does not
         * overwrite or reinterpret the earlier initial soft-wrap observation.
         */
        private fun screenReaderFormerFoldSourceUsabilityDiagnostic() {
            check(!onEdt { ScreenReader.isActive() })
            val baselineOwners = onEdt {
                MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics to
                    MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics
            }
            val longLine = "ordinary words ".repeat(110).trimEnd()
            val source = listOf("plain top", "fold start", longLine, "fold end", longLine, "tail here")
                .joinToString("\n", postfix = "\n")
            val fixture = createFixture("screen-reader-former-fold-usability.md", source)
            val doc = fixture.document
            var cleanupEditor: EditorEx? = null
            var previousWrap: Boolean? = null
            var terminalFixtureClosed = false
            fun checkpoint(stage: String, reached: Boolean, detail: String) {
                screenReaderCheckpoints += ScreenReaderCheckpoint(stage, reached, emptyList(), detail)
            }
            try {
                val owned = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                val editor = owned.editor as EditorEx
                cleanupEditor = editor
                previousWrap = onEdt { editor.settings.isUseSoftWraps }
                fun wraps(line: Int): Int =
                    editor.offsetToVisualPosition(doc.getLineEndOffset(line) - 2).line -
                        editor.offsetToVisualPosition(doc.getLineStartOffset(line)).line
                onEdt {
                    val manager = project.getService(FileEditorManager::class.java)
                    manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                    check(manager.getSelectedEditor(fixture.file) === owned)
                    editor.settings.isUseSoftWraps = true
                    editor.reinitSettings()
                    editor.contentComponent.requestFocusInWindow()
                }
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                var ready = onEdt { editor.contentComponent.isFocusOwner && wraps(4) > 0 }
                while (!ready && System.nanoTime() < limit) {
                    Thread.sleep(75)
                    ready = onEdt { editor.contentComponent.isFocusOwner && wraps(4) > 0 }
                }
                checkpoint("former fold usability preflight", ready, onEdt {
                    "focused=${editor.contentComponent.isFocusOwner} visibleControlWraps=${wraps(4)}"
                })
                check(ready) { "formerly folded source usability preflight did not focus/wrap" }

                val rangeStart = doc.getLineStartOffset(1)
                val rangeEnd = doc.getLineEndOffset(3)
                // The character is well beyond a normal viewport width if unwrapped.
                val offset = doc.getLineEndOffset(2) - 8
                val (model, foreign) = onEdt {
                    val folds = editor.foldingModel
                    editor.caretModel.moveToOffset(doc.getLineStartOffset(5) + 2)
                    var region: FoldRegion? = null
                    folds.runBatchFoldingOperationDoNotCollapseCaret {
                        region = folds.addFoldRegion(rangeStart, rangeEnd, "foreign usability fold")
                        region?.isExpanded = false
                    }
                    val existing = requireNotNull(region)
                    check(!existing.isExpanded && folds.isOffsetCollapsed(rangeStart + 1))
                    ScreenReader.setActive(true)
                    check(!folds.isFoldingEnabled && doc.text == source && !existing.isExpanded &&
                        folds.getFoldRegion(rangeStart, rangeEnd) === existing)
                    editor.caretModel.moveToOffset(offset)
                    editor.selectionModel.removeSelection()
                    val context = editor.dataContext
                    check(CommonDataKeys.PROJECT.getData(context) === project)
                    EditorActionManager.getInstance().getActionHandler(IdeActions.ACTION_EDITOR_MOVE_CARET_RIGHT)
                        .execute(editor, null, context)
                    folds to existing
                }
                val target = offset + 1
                // Exercise the normal scrolling API, with animation disabled only in
                // this disposable fixture. A failed visibility observation is evidence,
                // not repaired by changing wrap settings or resizing the editor.
                onEdt {
                    editor.scrollingModel.disableAnimation()
                    try {
                        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
                    } finally {
                        editor.scrollingModel.enableAnimation()
                    }
                }
                val afterNavigation = onEdt {
                    val caret = editor.caretModel.primaryCaret
                    val actual = caret.visualPosition
                    val mapped = editor.offsetToVisualPosition(target)
                    val point = editor.visualPositionToXY(actual)
                    val viewport = editor.scrollingModel.visibleArea
                    val accessible = requireNotNull(editor.contentComponent.accessibleContext.accessibleText)
                    val bounds = accessible.getCharacterBounds(target)
                    val navigated = caret.offset == target && actual.line == mapped.line && actual.column == mapped.column &&
                        editor.visualPositionToOffset(mapped) == target && accessible.caretPosition == target &&
                        accessible.getAtIndex(AccessibleText.CHARACTER, target) == source.substring(target, target + 1) &&
                        bounds != null && bounds.height > 0
                    val viewportVisible = viewport.width > 0 && viewport.height > 0 && viewport.contains(point)
                    val foldExact = model.getFoldRegion(rangeStart, rangeEnd) === foreign && !foreign.isExpanded
                    val wrapsAfterNavigation = wraps(2)
                    val navigationSafe = navigated && viewportVisible && foldExact && wrapsAfterNavigation > 0 &&
                        doc.text == source && !model.isFoldingEnabled && ScreenReader.isActive()
                    checkpoint("former fold horizontal caret navigation", navigationSafe,
                        "navigated=$navigated viewportVisible=$viewportVisible foreign=$foldExact " +
                            "hiddenWrapLines=$wrapsAfterNavigation point=$point viewport=$viewport " +
                            "horizontalOffset=${editor.scrollingModel.horizontalScrollOffset} characterBounds=$bounds")
                    navigationSafe
                }
                check(afterNavigation) { "former-fold real navigation/viewport/source and reflow failed" }
                onEdt {
                    val context = editor.dataContext
                    check(CommonDataKeys.PROJECT.getData(context) === project)
                    val caret = editor.caretModel.primaryCaret
                    EditorActionManager.getInstance().getActionHandler(IdeActions.ACTION_EDITOR_MOVE_CARET_RIGHT_WITH_SELECTION)
                        .execute(editor, null, context)
                    val selected = caret.selectionStart == target && caret.selectionEnd == target + 1 &&
                        caret.selectedText == source.substring(target, target + 1)
                    checkpoint("former fold keyboard selection", selected,
                        "selected=$selected start=${caret.selectionStart} end=${caret.selectionEnd}")
                    check(selected) { "former-fold keyboard selection failed" }
                    val typed = editor.processKeyTyped(
                        KeyEvent(editor.contentComponent, KeyEvent.KEY_TYPED, System.currentTimeMillis(),
                            0, KeyEvent.VK_UNDEFINED, 'Z'),
                    )
                    val edited = source.replaceRange(target, target + 1, "Z")
                    val editedExact = typed && doc.text == edited && editor.caretModel.offset == target + 1 &&
                        model.getFoldRegion(rangeStart, rangeEnd) === foreign && !foreign.isExpanded &&
                        !model.isOffsetCollapsed(target)
                    val raw = accessibleSourceStatus(editor, edited)
                    val editSafe = editedExact && raw.textExact && raw.noCollapsedOffsets
                    checkpoint("former fold keyboard edit", editSafe,
                        "typed=$typed editedExact=$editedExact raw=${raw.textExact} hiddenWrapLines=${wraps(2)}")
                    check(editSafe) { "former-fold keyboard edit did not preserve accessible source and foreign identity" }
                    val undo = UndoManager.getInstance(project)
                    val available = undo.isUndoAvailable(owned)
                    check(available) { "formerly folded keyboard edit has no project Undo" }
                    val confirmationHandled = performFixtureUndoWithExactDialog(undo, owned, editor) {
                        ScreenReader.isActive() && doc.text == edited &&
                            model.getFoldRegion(rangeStart, rangeEnd) === foreign && !foreign.isExpanded &&
                            !model.isFoldingEnabled
                    }
                    val restored = available && doc.text == source && model.getFoldRegion(rangeStart, rangeEnd) === foreign &&
                        !foreign.isExpanded && !model.isOffsetCollapsed(target)
                    val restoredRaw = accessibleSourceStatus(editor, source)
                    val undoSafe = restored && restoredRaw.textExact && restoredRaw.noCollapsedOffsets &&
                        !model.isFoldingEnabled && ScreenReader.isActive()
                    checkpoint("former fold project undo", undoSafe,
                        "undoAvailable=$available restored=$restored raw=${restoredRaw.textExact} " +
                            "hiddenWrapLines=${wraps(2)} exactDialogResponded=$confirmationHandled")
                    check(undoSafe) { "former-fold actual project Undo did not restore exact accessible source and foreign identity" }
                }

                val controller = onEdt { requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)) }
                fun caretState(): List<List<Int>> = editor.caretModel.allCarets.map {
                    listOf(it.offset, it.selectionStart, it.selectionEnd, it.leadSelectionOffset)
                }
                fun deferredSource(expected: String, start: Int, end: Int): Boolean {
                    val raw = accessibleSourceStatus(editor, expected)
                    return !ScreenReader.isActive() && controller.restorationDeferredForDiagnostics() &&
                        !model.isFoldingEnabled && raw.safe && doc.text == expected &&
                        model.getFoldRegion(start, end) === foreign && !foreign.isExpanded &&
                        editor.caretModel.allCarets.all {
                            val actual = it.visualPosition
                            val mapped = editor.offsetToVisualPosition(it.offset)
                            actual.line == mapped.line && actual.column == mapped.column
                        }
                }
                // Exact V8 failure state: Undo has restored source; caret is still
                // inside the previously collapsed foreign range when OFF arrives.
                onEdt {
                    val before = caretState()
                    val stamp = doc.modificationStamp
                    val focus = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    check(before.any { it[0] > rangeStart && it[0] < rangeEnd })
                    ScreenReader.setActive(false)
                    val safe = deferredSource(source, rangeStart, rangeEnd) && caretState() == before &&
                        doc.modificationStamp == stamp &&
                        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner === focus
                    val refused = !NativeMarkFlowProductionLifecycle.releaseOwned(editor) &&
                        NativeMarkFlowProductionLifecycle.ownedController(editor) === controller
                    checkpoint("former fold OFF conflicting caret deferred", safe && refused,
                        "sourceSafe=$safe liveDetachRefused=$refused foreignIdentity=true noCaretMove=true")
                    check(safe && refused) { "OFF with a caret inside a foreign collapsed range did not safely defer" }
                    // Actual normal keyboard action is the user-controlled escape
                    // from the conflict, never a pre-OFF caret workaround.
                    val context = editor.dataContext
                    check(CommonDataKeys.PROJECT.getData(context) === project)
                    EditorActionManager.getInstance().getActionHandler(IdeActions.ACTION_EDITOR_TEXT_END)
                        .execute(editor, null, context)
                    check(editor.caretModel.offset == doc.textLength && !editor.selectionModel.hasSelection())
                }
                fun awaitRestored(stage: String, expectedCaret: Int) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    fun settled(): Boolean = onEdt {
                        model.isFoldingEnabled && !controller.restorationDeferredForDiagnostics() &&
                            editor.caretModel.offset == expectedCaret && !editor.selectionModel.hasSelection() &&
                            doc.text == source && model.getFoldRegion(rangeStart, rangeEnd) === foreign &&
                            !foreign.isExpanded && model.isOffsetCollapsed(rangeStart + 1)
                    }
                    var restored = settled()
                    while (!restored && System.nanoTime() < deadline) {
                        Thread.sleep(75)
                        restored = settled()
                    }
                    checkpoint(stage, restored, "priorPolicyRestored=$restored foreignIdentity=$restored exactSource=$restored")
                    check(restored) { "$stage did not settle from ordinary activity" }
                }
                awaitRestored("former fold keyboard safe exit restored", doc.textLength)

                // A second independent caret and an overlapping selection protect
                // source even when the primary caret itself is already outside.
                val extra = onEdt {
                    ScreenReader.setActive(true)
                    val primary = editor.caretModel.primaryCaret
                    check(primary.offset == doc.textLength)
                    primary.setSelection(rangeEnd - 3, rangeEnd + 1)
                    val extra = requireNotNull(editor.caretModel.addCaret(editor.offsetToLogicalPosition(offset), false))
                    extra.setSelection(offset - 1, offset + 1)
                    check(editor.caretModel.allCarets.size == 2 && editor.caretModel.primaryCaret === primary &&
                        primary.offset > rangeEnd && primary.selectionStart < rangeEnd && primary.selectionEnd > rangeStart &&
                        extra.offset > rangeStart && extra.offset < rangeEnd)
                    val before = caretState()
                    ScreenReader.setActive(false)
                    val safe = deferredSource(source, rangeStart, rangeEnd) && caretState() == before &&
                        editor.caretModel.allCarets.any { it === primary } && editor.caretModel.allCarets.any { it === extra }
                    checkpoint("former fold OFF multicaret selection deferred", safe,
                        "sourceSafe=$safe caretIdentities=$safe selectionsPreserved=$safe")
                    check(safe) { "OFF with multiple carets/overlapping selection did not safely defer" }
                    extra
                }
                fun awaitOrdinaryRefresh(before: Long) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    var reached = onEdt { controller.evidenceSnapshot().refreshesApplied > before }
                    while (!reached && System.nanoTime() < deadline) {
                        Thread.sleep(75)
                        reached = onEdt { controller.evidenceSnapshot().refreshesApplied > before }
                    }
                    check(reached) { "ordinary activity did not reach the deferred source reconciliation" }
                }
                var refreshBefore = onEdt {
                    val before = controller.evidenceSnapshot().refreshesApplied
                    editor.caretModel.removeCaret(extra)
                    before
                }
                awaitOrdinaryRefresh(refreshBefore)
                onEdt {
                    val primary = editor.caretModel.primaryCaret
                    val selectedOnly = editor.caretModel.allCarets.size == 1 && primary.offset > rangeEnd &&
                        primary.selectionStart < rangeEnd && primary.selectionEnd > rangeStart &&
                        deferredSource(source, rangeStart, rangeEnd)
                    checkpoint("former fold OFF overlapping selection alone deferred", selectedOnly, "selectedOnly=$selectedOnly sourceSafe=$selectedOnly")
                    check(selectedOnly) { "overlapping selection lost deferred source protection" }
                }

                // The captured foreign object is live, not a stale offset copy. Two
                // synthetic authoritative edits shift its range and the selection;
                // the ordinary document listener must preserve deferred visibility.
                refreshBefore = onEdt {
                    val before = controller.evidenceSnapshot().refreshesApplied
                    WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "X") }
                    before
                }
                awaitOrdinaryRefresh(refreshBefore)
                onEdt {
                    val primary = editor.caretModel.primaryCaret
                    val shifted = deferredSource("X$source", rangeStart + 1, rangeEnd + 1) &&
                        primary.hasSelection() && primary.selectionStart < rangeEnd + 1 && primary.selectionEnd > rangeStart + 1
                    checkpoint("former fold OFF deferred edit shifted foreign", shifted, "liveRegionShifted=$shifted rawExact=$shifted")
                    check(shifted) { "deferred restoration did not follow live foreign fold offsets" }
                }
                refreshBefore = onEdt {
                    val before = controller.evidenceSnapshot().refreshesApplied
                    WriteCommandAction.runWriteCommandAction(project) { doc.deleteString(0, 1) }
                    before
                }
                awaitOrdinaryRefresh(refreshBefore)
                val outsideCaret = onEdt {
                    val primary = editor.caretModel.primaryCaret
                    check(deferredSource(source, rangeStart, rangeEnd) && primary.hasSelection() &&
                        primary.selectionStart < rangeEnd && primary.selectionEnd > rangeStart)
                    val outside = primary.offset
                    check(outside >= rangeEnd)
                    // Clear the remaining selected source as an ordinary selection
                    // operation; this is independent of the interior-caret case.
                    editor.selectionModel.removeSelection()
                    check(editor.caretModel.offset == outside)
                    outside
                }
                awaitRestored("former fold selection safe exit restored", outsideCaret)

                // Separate actual terminal ownership test: no remaining live editor
                // may observe the unsafe enabled flag while this owner is destroyed.
                onEdt {
                    ScreenReader.setActive(true)
                    editor.caretModel.moveToOffset(offset)
                    ScreenReader.setActive(false)
                    check(deferredSource(source, rangeStart, rangeEnd))
                }
                closeFile(fixture.file)
                terminalFixtureClosed = true
                val terminal = onEdt {
                    editor.isDisposed && !NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(editor) &&
                        (MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics to
                            MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics) == baselineOwners
                }
                checkpoint("former fold conflicting terminal owner disposed", terminal, "exactEditorDisposed=$terminal ownersReleased=$terminal")
                check(terminal) { "conflicted terminal owner did not release its editor and presentation" }
            } finally {
                try {
                    onEdt {
                        ScreenReader.setActive(false)
                        val editor = cleanupEditor
                        val prior = previousWrap
                        if (editor != null && !editor.isDisposed && prior != null) {
                            editor.settings.isUseSoftWraps = prior
                            editor.reinitSettings()
                        }
                    }
                } finally {
                    if (!terminalFixtureClosed) closeFile(fixture.file)
                }
            }
        }

        /**
         * This actual synthetic keyboard edit may produce the IDE's normal Undo
         * confirmation. Respond only to that newly shown fixture-owned modal and
         * exact expected Undo description; never change product confirmation policy,
         * wrap the typed operation in an artificial command, or accept another modal.
         */
        private fun performFixtureUndoWithExactDialog(
            undo: UndoManager,
            owned: MarkFlowOwnedNativeFileEditor,
            editor: EditorEx,
            editedFixtureUnchanged: () -> Boolean,
        ): Boolean {
            ApplicationManager.getApplication().assertIsDispatchThread()
            check(editedFixtureUnchanged())
            val owner = checkNotNull(SwingUtilities.getWindowAncestor(editor.contentComponent))
            val originalWindows = Window.getWindows().toSet()
            // The isolated actual IDE probe explicitly selects English. Avoid
            // depending on the platform's internal localization bundle in the plugin.
            check(java.util.Locale.getDefault().language == "en") { "fixture Undo dialog requires the pinned English runtime" }
            val title = "Undo"
            // Pinned platform UndoRedo.askUser uses "undo.command"
            // with the full command name plus '?'; the public description is
            // ActionsBundle "action.undo.description" with that same name.
            val description = undo.getUndoActionNameAndDescription(owned).second + "?"
            val ok = Messages.getOkButton()
            val cancel = Messages.getCancelButton()
            var handled = false
            var lastDiagnostic = "no new single modal"
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val timer = Timer(40, null)
            timer.addActionListener {
                if (System.nanoTime() >= deadline || handled) {
                    if (!handled) System.err.println("Former-fold fixture Undo confirmation not accepted: $lastDiagnostic")
                    timer.stop()
                } else {
                    val newModalWindows = Window.getWindows().filterIsInstance<JDialog>()
                        .filter { it.isShowing && it.isModal && it !in originalWindows }
                    val dialog = newModalWindows.singleOrNull()
                    if (dialog != null && editedFixtureUnchanged()) {
                        val wrapper = DialogWrapper.findInstance(dialog)
                        val belongsToFixture = generateSequence(dialog.owner) { it.owner }.any { it === owner }
                        val components = fixtureDialogComponents(dialog.contentPane)
                        val messages = components.filterIsInstance<JEditorPane>()
                            .filter { it.isShowing && !it.isEditable }
                            .map { it.document.getText(0, it.document.length).trim() }
                        val buttons = components.filterIsInstance<JButton>().filter { it.isShowing && it.isEnabled }
                        val match = nativeFixtureUndoConfirmationMatches(
                            belongsToFixture && wrapper?.window === dialog,
                            wrapper?.title ?: dialog.title, title, messages, description,
                            buttons.map { it.text }, ok, cancel,
                        )
                        // Bounded diagnostic only: never include window text or source.
                        lastDiagnostic = "owner=$belongsToFixture wrapper=${wrapper?.window === dialog} " +
                            "title=${(wrapper?.title ?: dialog.title) == title} " +
                            "message=${messages.count { it == description }} buttons=${buttons.size} " +
                            "ok=${buttons.count { it.text == ok }} cancel=${buttons.count { it.text == cancel }}"
                        if (match) {
                            val button = buttons.single { it.text == ok }
                            handled = true
                            timer.stop()
                            System.err.println("Former-fold fixture Undo exact confirmation accepted")
                            button.doClick(0)
                        }
                    }
                }
            }
            try {
                timer.start()
                undo.undo(owned)
            } finally {
                timer.stop()
            }
            return handled
        }

        private fun fixtureDialogComponents(root: Component): List<Component> =
            listOf(root) + if (root is Container) root.components.flatMap(::fixtureDialogComponents) else emptyList()

        private fun observeScreenReaderTransitions(initiallyActive: Boolean): String {
            val baselineOwners = onEdt {
                MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics to
                    MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics
            }
            val source = derivedSource().replace(
                "Display math:",
                "Ordinary **strong** text.\n\n| left | right |\n| --- | --- |\n| a | b |\n\nDisplay math:",
            )

            fun openOwners(fixture: Fixture): Pair<MarkFlowOwnedNativeFileEditor, MarkFlowOwnedNativeFileEditor> = onEdt {
                val primary = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                val manager = project.getService(FileEditorManager::class.java)
                manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                check(manager.getSelectedEditor(fixture.file) === primary) {
                    "screen reader fixture ${fixture.file.name}: primary production editor was not selected"
                }
                val provider = FileEditorProviderManager.getInstance().getProviderList(project, fixture.file).single {
                    it.editorTypeId == MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID
                }
                val split = provider.createEditor(project, fixture.file)
                check(split is MarkFlowOwnedNativeFileEditor) {
                    "screen reader fixture ${fixture.file.name}: second owner was not production editor"
                }
                directEditors += provider to split
                check(primary.editor !== split.editor && primary.editor.document === fixture.document &&
                    split.editor.document === fixture.document) {
                    "screen reader fixture ${fixture.file.name}: owners do not share the exact authoritative document"
                }
                listOf(primary, split).forEachIndexed { index, owned ->
                    owned.editor.selectionModel.removeSelection()
                    owned.editor.caretModel.moveToOffset(source.indexOf("Tail caret.") + 2 + index)
                }
                primary to split
            }

            fun closeOwners(fixture: Fixture, pair: Pair<MarkFlowOwnedNativeFileEditor, MarkFlowOwnedNativeFileEditor>) {
                closeFile(fixture.file)
                val entry = directEditors.single { it.second === pair.second }
                onEdt { entry.first.disposeEditor(pair.second) }
                directEditors.remove(entry)
                onEdt {
                    check(pair.first.editor.isDisposed && pair.second.editor.isDisposed) {
                        "screen reader fixture ${fixture.file.name}: owner disposal failed " +
                            "primary=${pair.first.editor.isDisposed} secondary=${pair.second.editor.isDisposed}"
                    }
                }
            }

            fun sample(
                fixture: Fixture,
                pair: Pair<MarkFlowOwnedNativeFileEditor, MarkFlowOwnedNativeFileEditor>,
                stamp: Long,
                active: Boolean,
                stage: String,
                expectedSource: String = source,
                deferredOwnerIndex: Int? = null,
            ): List<ScreenReaderObservation> = onEdt {
                check(ScreenReader.isActive() == active) {
                    "$stage: screen reader state expected=$active actual=${ScreenReader.isActive()}"
                }
                check(fixture.document.text == expectedSource && fixture.document.modificationStamp == stamp) {
                    "$stage: authoritative source/stamp differs sourceEqual=${fixture.document.text == expectedSource} " +
                        "expectedStamp=$stamp actualStamp=${fixture.document.modificationStamp}"
                }
                listOf(pair.first, pair.second).mapIndexed { index, owned ->
                    val controller = requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(owned.editor)) {
                        "$stage owner=$index: missing production presentation controller"
                    }
                    val ordinary = controller.evidenceSnapshot()
                    val table = controller.tableEvidenceSnapshot()
                    val derived = requireNotNull(controller.derivedEvidenceSnapshot()) {
                        "$stage owner=$index: missing derived presentation evidence"
                    }
                    val identity = requireNotNull(ordinary.planIdentity) {
                        "$stage owner=$index: missing ordinary plan identity"
                    }
                    check(identity.source == expectedSource && identity.modificationStamp == stamp &&
                        ordinary.planStatus == ProjectionPlanStatus.READY &&
                        table.planIdentity == identity && derived.planIdentity == identity) {
                        "$stage owner=$index: plan identity mismatch " +
                            "sourceEqual=${identity.source == expectedSource} stampEqual=${identity.modificationStamp == stamp} " +
                            "status=${ordinary.planStatus} tableEqual=${table.planIdentity == identity} " +
                            "derivedEqual=${derived.planIdentity == identity}"
                    }
                    check(ordinary.headingModels > 0 && table.tableModels == 1 && derived.derivedFragments == 2) {
                        "$stage owner=$index: unexpected models heading=${ordinary.headingModels} " +
                            "table=${table.tableModels} derived=${derived.derivedFragments}"
                    }
                    val foldingEnabled = (owned.editor.foldingModel as FoldingModelEx).isFoldingEnabled
                    val sourceStatus = if (active || index == deferredOwnerIndex) accessibleSourceStatus(owned.editor, expectedSource) else null
                    ScreenReaderObservation(
                        owned.editor.caretModel.offset,
                        ordinary.collapsedFolds, ordinary.headingInlays, ordinary.headingFullyConcealed,
                        table.ownedInlays, table.ownedFolds,
                        derived.pendingRequests, derived.decodedArtifacts, derived.ownedInlays,
                        derived.ownedFolds, derived.collapsedFolds, derived.ownedErrorInlays,
                        derived.renderRequests, derived.staleResultsRejected, derived.rendererFailures,
                        foldingEnabled, sourceStatus,
                    )
                }
            }

            fun rich(values: List<ScreenReaderObservation>) = values.all {
                it.foldingEnabled && it.ordinaryCollapsed > 0 && it.headingConcealed > 0 && it.tableInlays == 1 &&
                    it.tableFolds > 0 && it.pending == 0 && if (expectJcef) {
                        it.decoded == 2 && it.derivedInlays == 2 && it.derivedFolds == 2 &&
                            it.derivedCollapsed == 2
                    } else {
                        it.requests == 0L && it.decoded == 0 && it.derivedInlays == 0 &&
                            it.derivedFolds == 0 && it.rendererFailures >= 2L
                    }
            }

            fun fallback(values: List<ScreenReaderObservation>) = values.all {
                !it.foldingEnabled && it.sourceStatus?.safe == true &&
                    it.ordinaryCollapsed == 0 && it.headingInlays == 0 && it.headingConcealed == 0 &&
                    it.tableInlays == 0 && it.tableFolds == 0 && it.pending == 0 && it.decoded == 0 &&
                    it.derivedInlays == 0 && it.derivedFolds == 0 && it.derivedCollapsed == 0 && it.errorInlays == 0
            }

            fun awaitObservation(
                stage: String,
                seconds: Long,
                observe: () -> List<ScreenReaderObservation>,
                predicate: (List<ScreenReaderObservation>) -> Boolean,
            ): List<ScreenReaderObservation> {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
                var result = observe()
                while (!predicate(result) && System.nanoTime() < deadline) {
                    Thread.sleep(100)
                    result = observe()
                }
                val reached = predicate(result)
                screenReaderCheckpoints += ScreenReaderCheckpoint(stage, reached, result)
                check(reached) { "$stage not reached: $result" }
                return result
            }

            // A conflicted owned editor remains raw after global ScreenReader OFF,
            // while a separate owner of the same Document restores its own rich
            // behavior. Include actual host image and raw HTML positive controls;
            // no network resources or foreign editor state are altered.
            val deferredAsset = "screen-reader-deferred-local.png"
            val deferredSource = source + "\n![local]($deferredAsset)\n\nBefore <span>safe content</span> after.\n"
            val deferredFixture = createFixture("screen-reader-deferred-rich-owners.md", deferredSource)
            val assetPath = deferredFixture.path.resolveSibling(deferredAsset)
            val pixels = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB)
            pixels.setRGB(0, 0, java.awt.Color.BLUE.rgb)
            check(javax.imageio.ImageIO.write(pixels, "png", assetPath.toFile()))
            val deferredOwners = openOwners(deferredFixture)
            try {
                val primaryEditor = deferredOwners.first.editor as EditorEx
                val secondaryEditor = deferredOwners.second.editor as EditorEx
                val primaryController = onEdt { requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(primaryEditor)) }
                val secondaryController = onEdt { requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(secondaryEditor)) }
                val foldStart = source.indexOf("Tail caret.")
                val foldEnd = foldStart + "Tail caret.".length
                val deferredStamp = onEdt { deferredFixture.document.modificationStamp }
                val foreign = onEdt {
                    primaryEditor.selectionModel.removeSelection()
                    primaryEditor.caretModel.moveToOffset(deferredSource.length)
                    var region: FoldRegion? = null
                    primaryEditor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                        region = primaryEditor.foldingModel.addFoldRegion(foldStart, foldEnd, "foreign deferred rich control")
                        region?.isExpanded = false
                    }
                    requireNotNull(region).also { check(!it.isExpanded) }
                }
                fun resourceRich(controller: NativePresentationController): Boolean = onEdt {
                    val host = requireNotNull(controller.hostResourceEvidenceSnapshot())
                    val raw = requireNotNull(controller.rawHtmlEvidenceSnapshot())
                    host.localImages == 1 && host.pendingImageLoads == 0 && host.decodedImages == 1 &&
                        host.ownedImageInlays == 1 && host.ownedImageFolds == 1 &&
                        raw.fragments == 1 && raw.pendingRequests == 0 && raw.decodedArtifacts == 1 &&
                        raw.ownedInlays == 1 && raw.ownedFolds == 1
                }
                fun resourceFallback(controller: NativePresentationController): Boolean = onEdt {
                    val host = requireNotNull(controller.hostResourceEvidenceSnapshot())
                    val raw = requireNotNull(controller.rawHtmlEvidenceSnapshot())
                    host.localImages == 1 && host.pendingImageLoads == 0 && host.decodedImages == 0 &&
                        host.ownedImageInlays == 0 && host.ownedImageFolds == 0 &&
                        raw.fragments == 1 && raw.pendingRequests == 0 && raw.decodedArtifacts == 0 &&
                        raw.ownedInlays == 0 && raw.ownedFolds == 0
                }
                awaitObservation("deferred rich owner positive controls", 180, {
                    sample(deferredFixture, deferredOwners, deferredStamp, false, "deferred rich owner positive controls", deferredSource)
                }) { values -> rich(values) && resourceRich(primaryController) && resourceRich(secondaryController) }
                onEdt { ScreenReader.setActive(true) }
                val on = awaitObservation("deferred rich owners ON source", 10, {
                    sample(deferredFixture, deferredOwners, deferredStamp, true, "deferred rich owners ON source", deferredSource)
                }) { values -> fallback(values) && resourceFallback(primaryController) && resourceFallback(secondaryController) }
                val target = foldStart + 3
                onEdt {
                    primaryEditor.caretModel.moveToOffset(target)
                    check(primaryEditor.caretModel.offset == target)
                    ScreenReader.setActive(false)
                    check(primaryController.restorationDeferredForDiagnostics() && !secondaryController.restorationDeferredForDiagnostics())
                }
                awaitObservation("deferred conflicting owner raw sibling rich", 180, {
                    sample(deferredFixture, deferredOwners, deferredStamp, false,
                        "deferred conflicting owner raw sibling rich", deferredSource, deferredOwnerIndex = 0).also {
                        check(fallback(listOf(it.first())) && resourceFallback(primaryController) &&
                            it.first().requests == on.first().requests && it.first().caret == target &&
                            onEdt { primaryController.restorationDeferredForDiagnostics() }) {
                            "deferred owner exposed rich content, moved its caret or started fresh renderer work"
                        }
                    }
                }) { values -> rich(listOf(values.last())) && resourceRich(secondaryController) }
                onEdt {
                    check(primaryEditor.foldingModel.getFoldRegion(foldStart, foldEnd) === foreign && !foreign.isExpanded)
                    val blocked = !NativeMarkFlowProductionLifecycle.releaseOwned(primaryEditor)
                    check(blocked && NativeMarkFlowProductionLifecycle.ownedController(primaryEditor) === primaryController)
                    EditorActionManager.getInstance().getActionHandler(IdeActions.ACTION_EDITOR_TEXT_END)
                        .execute(primaryEditor, null, primaryEditor.dataContext)
                    check(primaryEditor.caretModel.offset == deferredSource.length)
                }
                awaitObservation("deferred rich ordinary user exit restored", 180, {
                    sample(deferredFixture, deferredOwners, deferredStamp, false,
                        "deferred rich ordinary user exit restored", deferredSource).also {
                        check(it.first().caret == deferredSource.length)
                    }
                }) { values -> rich(values) && resourceRich(primaryController) && resourceRich(secondaryController) }
                onEdt {
                    check(!primaryController.restorationDeferredForDiagnostics() &&
                        primaryEditor.foldingModel.getFoldRegion(foldStart, foldEnd) === foreign && !foreign.isExpanded)
                    val detached = NativeMarkFlowProductionLifecycle.releaseOwned(primaryEditor)
                    check(detached && !NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(primaryEditor) &&
                        primaryEditor.foldingModel.isFoldingEnabled && !primaryEditor.isDisposed)
                    screenReaderCheckpoints += ScreenReaderCheckpoint("deferred live owner release after safe exit", true, emptyList())
                }
            } finally {
                closeOwners(deferredFixture, deferredOwners)
                onEdt { ScreenReader.setActive(initiallyActive) }
            }

            val idle = createFixture("screen-reader-idle.md", source)
            val idleOwners = openOwners(idle)
            val idleStamp = onEdt { idle.document.modificationStamp }
            try {
                val before = awaitObservation(
                    "idle rich control", 180, { sample(idle, idleOwners, idleStamp, false, "idle rich control") }, ::rich,
                )
                if (expectJcef) check(before.all { it.rendererFailures == 0L }) {
                    "idle rich control: unexpected renderer failures ${before.map { it.rendererFailures }}"
                }
                val carets = before.map { it.caret }
                onEdt { ScreenReader.setActive(true) }
                val revealed = awaitObservation(
                    "idle ON source", 10, { sample(idle, idleOwners, idleStamp, true, "idle ON source") }, ::fallback,
                )
                check(revealed.map { it.caret } == carets) {
                    "idle ON source: carets expected=$carets actual=${revealed.map { it.caret }}"
                }
                onEdt { ScreenReader.setActive(false) }
                val restored = awaitObservation(
                    "idle OFF rich", 120, { sample(idle, idleOwners, idleStamp, false, "idle OFF rich") }, ::rich,
                )
                check(restored.map { it.caret } == carets) {
                    "idle OFF rich: carets expected=$carets actual=${restored.map { it.caret }}"
                }
                if (expectJcef) check(restored.zip(before).all { (after, old) -> after.requests > old.requests }) {
                    "idle OFF rich: expected fresh requests before=${before.map { it.requests }} " +
                        "after=${restored.map { it.requests }}"
                }

                // Keyboard selection/edit/undo follows the source-only transition; it must
                // not accidentally provide the refresh that made the idle oracle green.
                onEdt { ScreenReader.setActive(true) }
                awaitObservation(
                    "keyboard source", 10, { sample(idle, idleOwners, idleStamp, true, "keyboard source") }, ::fallback,
                )
                onEdt {
                    val editor = idleOwners.first.editor as EditorEx
                    val context = editor.dataContext
                    // EditorImpl's production key-typed path derives this context from
                    // the actual editor, including its project. EMPTY_CONTEXT starts
                    // DefaultRawTypedHandler's command with no project and cannot
                    // qualify this project's undo stack, even if text was changed.
                    val emptyProjectMissing = CommonDataKeys.PROJECT.getData(DataContext.EMPTY_CONTEXT) == null
                    val editorProjectMatches = editor.project === project
                    val contextProjectMatches = CommonDataKeys.PROJECT.getData(context) === project
                    val correctContext = emptyProjectMissing && editorProjectMatches && contextProjectMatches
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "keyboard project context", correctContext, emptyList(),
                        "emptyProjectMissing=$emptyProjectMissing editorProjectMatches=$editorProjectMatches " +
                            "contextProjectMatches=$contextProjectMatches",
                    )
                    check(correctContext) { "keyboard production editor context does not carry the exact project" }

                    val offset = source.indexOf("Tail caret.") + 2
                    editor.selectionModel.removeSelection()
                    editor.caretModel.moveToOffset(offset)
                    EditorActionManager.getInstance().getActionHandler(IdeActions.ACTION_EDITOR_MOVE_CARET_RIGHT_WITH_SELECTION)
                        .execute(editor, null, context)
                    check(editor.selectionModel.selectionStart == offset && editor.selectionModel.selectionEnd == offset + 1) {
                        "keyboard selection: expected=$offset..${offset + 1} actual=" +
                            "${editor.selectionModel.selectionStart}..${editor.selectionModel.selectionEnd}"
                    }
                    screenReaderCheckpoints += ScreenReaderCheckpoint("keyboard selection", true, emptyList())
                    // Observe the actual typed command, but never supply an artificial
                    // outer write command or bypass the production keyboard/undo path.
                    var projectCommands = 0
                    var nullProjectCommands = 0
                    var otherProjectCommands = 0
                    val connection = ApplicationManager.getApplication().messageBus.connect()
                    val typed = try {
                        connection.subscribe(CommandListener.TOPIC, object : CommandListener {
                            override fun commandStarted(event: CommandEvent) {
                                when {
                                    event.project === project -> projectCommands++
                                    event.project == null -> nullProjectCommands++
                                    else -> otherProjectCommands++
                                }
                            }
                        })
                        editor.processKeyTyped(
                            KeyEvent(editor.contentComponent, KeyEvent.KEY_TYPED, System.currentTimeMillis(),
                                0, KeyEvent.VK_UNDEFINED, 'Z'),
                        )
                    } finally {
                        connection.disconnect()
                    }
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "keyboard production key event", typed, emptyList(),
                        "projectCommands=$projectCommands nullProjectCommands=$nullProjectCommands " +
                            "otherProjectCommands=$otherProjectCommands",
                    )
                    check(typed) { "keyboard production editor rejected the typed key event" }
                    check(idle.document.text == source.replaceRange(offset, offset + 1, "Z") &&
                        idleOwners.second.editor.document.text == idle.document.text) {
                        "keyboard typed edit: authoritative edit matched=" +
                            "${idle.document.text == source.replaceRange(offset, offset + 1, "Z")} " +
                            "shared edit matched=${idleOwners.second.editor.document.text == idle.document.text}"
                    }
                    screenReaderCheckpoints += ScreenReaderCheckpoint("keyboard typed edit", true, emptyList())
                    val undo = UndoManager.getInstance(project)
                    check(undo.isUndoAvailable(idleOwners.first)) {
                        "keyboard undo unavailable for primary owner " +
                            "projectCommands=$projectCommands nullProjectCommands=$nullProjectCommands " +
                            "otherProjectCommands=$otherProjectCommands"
                    }
                    undo.undo(idleOwners.first)
                    check(idle.document.text == source) { "keyboard undo did not restore exact source" }
                    screenReaderCheckpoints += ScreenReaderCheckpoint("keyboard undo", true, emptyList())
                }
            } finally {
                closeOwners(idle, idleOwners)
                onEdt { ScreenReader.setActive(initiallyActive) }
            }

            val pendingMode = if (expectJcef) {
                val fixture = createFixture("screen-reader-pending.md", source)
                val (pair, stamp, before) = onEdt {
                    val editors = openOwners(fixture)
                    val sourceStamp = fixture.document.modificationStamp
                    val initial = sample(fixture, editors, sourceStamp, false, "pending initial")
                    screenReaderCheckpoints += ScreenReaderCheckpoint(
                        "pending initial", initial.all { it.pending == 2 && it.requests >= 2 }, initial,
                    )
                    check(initial.all { it.pending == 2 && it.requests >= 2 }) {
                        "pending renderer discriminator not reached in both owners: $initial"
                    }
                    // The property transition occurs in this same EDT turn, before delivery.
                    ScreenReader.setActive(true)
                    Triple(editors, sourceStamp, initial)
                }
                try {
                    val carets = before.map { it.caret }
                    val on = awaitObservation(
                        "pending ON source", 10, { sample(fixture, pair, stamp, true, "pending ON source") }, ::fallback,
                    )
                    check(on.map { it.caret } == carets) {
                        "pending ON source: carets expected=$carets actual=${on.map { it.caret }}"
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < deadline) {
                        Thread.sleep(100)
                        val observed = sample(fixture, pair, stamp, true, "pending late observation")
                        if (!fallback(observed) || observed.map { it.caret } != carets) {
                            screenReaderCheckpoints += ScreenReaderCheckpoint("pending late observation", false, observed)
                        }
                        check(fallback(observed) && observed.map { it.caret } == carets) {
                            "late renderer completion reinstalled rich presentation while ON: $observed"
                        }
                    }
                    screenReaderCheckpoints += ScreenReaderCheckpoint("pending late observation", true, emptyList())
                    onEdt { ScreenReader.setActive(false) }
                    val restored = awaitObservation(
                        "pending OFF rich", 120, { sample(fixture, pair, stamp, false, "pending OFF rich") }, ::rich,
                    )
                    check(restored.map { it.caret } == carets &&
                        restored.zip(before).all { (after, old) -> after.requests > old.requests }) {
                        "pending OFF rich: carets expected=$carets actual=${restored.map { it.caret }} " +
                            "beforeRequests=${before.map { it.requests }} afterRequests=${restored.map { it.requests }}"
                    }
                } finally {
                    closeOwners(fixture, pair)
                    onEdt { ScreenReader.setActive(initiallyActive) }
                }
                val lateFixture = createFixture("screen-reader-late-decode.md", source)
                val (latePair, lateStamp, holds) = onEdt {
                    val pair = openOwners(lateFixture)
                    val stamp = lateFixture.document.modificationStamp
                    val gates = listOf(pair.first, pair.second).map { owned ->
                        requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(owned.editor))
                            .armArtifactDecodeHoldForDiagnostics()
                    }
                    Triple(pair, stamp, gates)
                }
                try {
                    val stage = "dispatched actual backend artifact held"
                    val preOn = awaitObservation(stage, 180, {
                        onEdt { sample(lateFixture, latePair, lateStamp, false, stage) }
                    }) { observations ->
                        onEdt { holds.all { it.witness != null } } &&
                            observations.all { it.requests >= 2 && it.rendererFailures == 0L }
                    }
                    val carets = preOn.map { it.caret }
                    val baseline = onEdt {
                        val witnesses = holds.map { requireNotNull(it.witness) }
                        check(witnesses.all { it.width > 0 && it.height > 0 })
                        val exactBefore = sample(lateFixture, latePair, lateStamp, false, "actual renderer artifacts captured")
                        check(exactBefore.map { it.caret } == carets && exactBefore.all { it.rendererFailures == 0L })
                        screenReaderCheckpoints += ScreenReaderCheckpoint(
                            "actual renderer artifacts captured", true, exactBefore, witnesses.toString(),
                        )
                        ScreenReader.setActive(true)
                        val beforeRelease = sample(lateFixture, latePair, lateStamp, true, "late decode ON before release")
                        val safe = fallback(beforeRelease) && beforeRelease.map { it.caret } == carets
                        screenReaderCheckpoints += ScreenReaderCheckpoint("late decode ON before release", safe, beforeRelease)
                        check(safe) { "source not revealed before actual held decode release: $beforeRelease" }
                        // These are the two actual backend artifacts, submitted to the ordinary
                        // production decode executor only after ON revoked their generations.
                        holds.forEach(NativeArtifactDecodeHold::release)
                        beforeRelease
                    }
                    val completed = awaitObservation(
                        "actual late decode rejected while ON", 30,
                        {
                            sample(lateFixture, latePair, lateStamp, true, "actual late decode rejected while ON").also {
                                if (!fallback(it) || it.map { observed -> observed.caret } != carets) {
                                    screenReaderCheckpoints += ScreenReaderCheckpoint("late decode source violation", false, it)
                                }
                                check(fallback(it) && it.map { observed -> observed.caret } == carets) {
                                    "actual late decode interrupted source fallback: $it"
                                }
                            }
                        },
                    ) { observations ->
                        fallback(observations) && observations.map { it.caret } == carets &&
                            observations.zip(baseline).all { (after, before) -> after.staleRejected > before.staleRejected } &&
                            onEdt { holds.all { it.released && it.staleRejected } }
                    }
                    onEdt {
                        val acknowledged = holds.all { it.released && it.staleRejected }
                        screenReaderCheckpoints += ScreenReaderCheckpoint(
                            "actual held decode exact rejection acknowledgments", acknowledged, completed,
                            holds.joinToString { "released=${it.released} staleRejected=${it.staleRejected}" },
                        )
                        check(acknowledged)
                    }
                    check(completed.zip(baseline).all { (after, before) -> after.staleRejected > before.staleRejected })
                    onEdt { ScreenReader.setActive(false) }
                    val restored = awaitObservation(
                        "late decode OFF rich", 120,
                        { sample(lateFixture, latePair, lateStamp, false, "late decode OFF rich") }, ::rich,
                    )
                    check(restored.map { it.caret } == carets &&
                        restored.zip(preOn).all { (after, old) -> after.requests > old.requests })
                } finally {
                    closeOwners(lateFixture, latePair)
                    onEdt { ScreenReader.setActive(initiallyActive) }
                }
                "pendingOnFallback=true noLateRich=true pendingOffRich=true freshRequests=true " +
                    "realBackendDecodeHeldBoth=true lateDecodedBothRejected=true lateDecodeOffRich=true"
            } else {
                "pendingNotApplicableNoJcef=true"
            }
            onEdt {
                check(ScreenReader.isActive() == initiallyActive) {
                    "final screen reader state expected=$initiallyActive actual=${ScreenReader.isActive()}"
                }
                check(MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics == baselineOwners.first &&
                    MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics == baselineOwners.second) {
                    "final owner counts expected=$baselineOwners " +
                        "actual=${MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics}/" +
                        "${MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics}"
                }
            }
            return "twoOwnedEditors=true sameDocument=true ordinaryHeadingFoldControl=true idleOnFallback=true " +
                "idleOffRich=true idleSourceStampCaretStable=true keyboardSelectionEditUndo=true " +
                "screenReaderStateRestored=true ownersReleased=true deferredRichOwnerIsolation=true deferredLiveDetachSafety=true $pendingMode"
        }

        private fun historyFixturePath(): Path =
            Paths.get(checkNotNull(project.basePath)).resolve(HISTORY_FIXTURE)

        private fun historyExpectedPath(): Path = output.resolveSibling("history-restart-expected.json")

        private fun historyFixtureSource(): String = buildString {
            repeat(220) { line ->
                if (line == 55) append("markdown ".repeat(180)) else append("line #$line native source")
                append('\n')
            }
        }

        @Suppress("DEPRECATION")
        private fun seedRestartedEditor(): String {
            val path = historyFixturePath()
            val source = historyFixtureSource()
            Files.writeString(path, source, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            val expected = onEdt {
                val manager = project.getService(FileEditorManager::class.java)
                // Deliberately not tracked for close/cleanup: the normal IDE exit must save this selected tab.
                manager.openFile(file, true)
                manager.setSelectedEditor(file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                val owned = manager.getSelectedEditor(file) as? MarkFlowOwnedNativeFileEditor
                    ?: error("restart fixture did not select the owned provider")
                check(manager.selectedFiles.firstOrNull() == file)
                val editor = owned.editor
                check(editor.document === FileDocumentManager.getInstance().getDocument(file))
                val caret = editor.caretModel.primaryCaret
                val history = IdeDocumentHistory.getInstance(project)
                val lineStart = editor.document.getLineStartOffset(55)
                val first = lineStart + 3
                val near = lineStart + 8
                val farOnSameLine = lineStart + 600
                val distant = editor.document.getLineStartOffset(150) + 4
                check(editor.document.getLineNumber(first) == editor.document.getLineNumber(farOnSameLine))
                fun jump(offset: Int) {
                    CommandProcessor.getInstance().executeCommand(project, {
                        history.includeCurrentCommandAsNavigation()
                        caret.moveToOffset(offset)
                        history.setCurrentCommandHasMoves()
                    }, "MarkFlow Probe Navigation", Any())
                    check(caret.offset == offset)
                }
                caret.moveToOffset(first)
                history.clearHistory()
                jump(near)
                jump(farOnSameLine)
                jump(distant)
                history.back()
                check(caret.offset == farOnSameLine) { "first Back lost the distant same-line jump" }
                history.back()
                check(caret.offset == near && !history.isBackAvailable) { "nearby history did not coalesce" }
                history.forward()
                check(caret.offset == farOnSameLine) { "first Forward lost the distant same-line jump" }
                history.forward()
                check(caret.offset == distant && !history.isForwardAvailable) { "second Forward lost the distant line" }

                val anchor = distant + 4
                caret.setSelection(distant, anchor)
                check(caret.offset == distant && caret.leadSelectionOffset == anchor)
                editor.scrollingModel.disableAnimation()
                try {
                    editor.scrollingModel.scrollVertically(editor.visualLineToY(editor.offsetToVisualPosition(distant).line))
                } finally {
                    editor.scrollingModel.enableAnimation()
                }
                val scroll = editor.scrollingModel.verticalScrollOffset
                check(scroll > 0 && editor.document.text == source)
                HistoryRestartExpected(ProcessHandle.current().pid(), distant, anchor, scroll)
            }
            check(Files.readString(path, StandardCharsets.UTF_8) == source)
            Files.writeString(historyExpectedPath(), gson.toJson(expected), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            return "seedPid=${expected.pid} platformBackForward=true nearbyCoalesced=true sourceStable=true"
        }

        private fun emptyRaggedTableEvidence(): String {
            val longLeft = "left column text long enough to flex"
            val longMiddle = "middle column text long enough to flex"
            val longRight = "right column text long enough to flex"
            val source = """# Before table

A *rich* paragraph.

||B|C|
|:---|:---:|---:|
|left||right|
|one|two|
|$longLeft|$longMiddle|$longRight|overflow|
|a\|b| |**strong**|

**Tail** [known].

[known]: https://example.invalid/table-control
""".trimIndent() + "\n"
            val filledSource = source.replace("|left||right|", "|left|filled|right|")
            check(filledSource != source)
            val fixture = createFixture("owned-runtime-empty-ragged-table.md", source)
            val provider = requireNotNull(onEdt {
                FileEditorProviderManager.getInstance().getProvider(MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
            })
            val primary = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
            val manager = project.getService(FileEditorManager::class.java)
            fun select(editor: MarkFlowOwnedNativeFileEditor) = onEdt {
                manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                check(manager.getSelectedEditor(fixture.file) === editor)
            }
            select(primary)
            val split = onEdt { provider.createEditor(project, fixture.file) }
            check(split is MarkFlowOwnedNativeFileEditor)
            directEditors += provider to split
            val frame = onEdt { JFrame("MarkFlow Table Width and Paint Proof") }
            val reserve = onEdt { JPanel().apply { preferredSize = Dimension(0, 0) } }
            fun controller(owned: MarkFlowOwnedNativeFileEditor) =
                requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(owned.editor))
            fun modelFor(owned: MarkFlowOwnedNativeFileEditor): NativeTableModel =
                NativeTableProjectionPlanner.plan(requireNotNull(controller(owned).currentPlan)).single()
            fun verifyInactive(editors: List<MarkFlowOwnedNativeFileEditor>, filled: Boolean) = onEdt {
                val expected = if (filled) filledSource else source
                val stamp = fixture.document.modificationStamp
                check(fixture.document.text == expected)
                editors.forEach { owned ->
                    val editor = owned.editor
                    check(editor.document === fixture.document)
                    // Read the document listener's exact plan before changing caret/activity.
                    val plan = requireNotNull(controller(owned).currentPlan)
                    check(plan.status == ProjectionPlanStatus.READY && plan.identity.source == expected &&
                        plan.identity.modificationStamp == stamp) { "table projection is stale" }
                    val model = NativeTableProjectionPlanner.plan(plan).single()
                    check(model.rows.map { row -> row.cells.map { it.displayText } } == listOf(
                        listOf("", "B", "C"),
                        listOf("left", if (filled) "filled" else "", "right"),
                        listOf("one", "two", ""),
                        listOf(longLeft, longMiddle, longRight),
                        listOf("a|b", "", "strong"),
                    ))
                    check(model.alignments == listOf(NativeTableAlignment.LEFT, NativeTableAlignment.CENTER, NativeTableAlignment.RIGHT))
                    val leading = model.rows[0].cells[0]
                    check(leading.sourceRange == null && leading.sourceAnchorOffset == expected.indexOf("||B|C|") + 1 &&
                        model.firstContentOffset == leading.sourceAnchorOffset)
                    val middle = model.rows[1].cells[1]
                    if (filled) {
                        val range = requireNotNull(middle.sourceRange)
                        check(expected.substring(range.startOffset, range.endOffset) == "filled")
                    } else {
                        check(middle.sourceRange == null && middle.sourceAnchorOffset == expected.indexOf("|left||right|") + 6)
                    }
                    val padding = model.rows[2].cells[2]
                    check(padding.sourceRange == null && padding.sourceAnchorOffset == null)
                    check(model.rows[4].cells[1].sourceRange != null &&
                        model.rows[4].cells[2].displayRuns.single().style == NativeTableInlineStyle.STRONG)
                    check(expected.substring(model.rows[3].sourceRange.startOffset, model.rows[3].sourceRange.endOffset).contains("|overflow|"))
                    check(plan.projections.any { it.kind == NativeProjectionKind.HEADING } &&
                        plan.projections.any { it.kind == NativeProjectionKind.EMPHASIS } &&
                        plan.projections.any { it.kind == NativeProjectionKind.STRONG })
                    // Exercise the independently adopted #741 reference contract across the table plan.
                    check(NativeHostResourceProjectionPlanner.plan(plan).single { it.kind == NativeHostResourceKind.EXTERNAL_LINK }
                        .target == "https://example.invalid/table-control")
                    editor.selectionModel.removeSelection()
                    editor.caretModel.moveToOffset(expected.indexOf("**Tail**") + 3)
                    val evidence = controller(owned).tableEvidenceSnapshot()
                    check(evidence.planIdentity == plan.identity && evidence.tableModels == 1 &&
                        evidence.ownedInlays == 1 && evidence.ownedFolds == 2)
                    val inlay = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                        .single { it.renderer is NativeTableInlayRenderer }
                    val renderer = inlay.renderer as NativeTableInlayRenderer
                    check(renderer.sourceRange == model.sourceRange && renderer.firstContentOffset == model.firstContentOffset)
                }
                check(fixture.document.text == expected && fixture.document.modificationStamp == stamp)
            }
            fun awaitViewport(predicate: (Int) -> Boolean): Int {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (System.nanoTime() < deadline) {
                    val width = onEdt { split.editor.scrollingModel.visibleArea.width }
                    if (predicate(width)) return width
                    // Wait for actual native layout delivery in this private proof window.
                    val barrier = CountDownLatch(1)
                    onEdt { ApplicationManager.getApplication().invokeLater({ barrier.countDown() }, ModalityState.current()) }
                    check(barrier.await(1, TimeUnit.SECONDS)) { "table viewport layout barrier did not drain" }
                    Thread.sleep(20)
                }
                error("table viewport did not reach the requested geometry")
            }
            fun paintAndMeasure(): Int = onEdt {
                val editor = split.editor
                check(editor.contentComponent.isShowing && editor.scrollingModel.visibleArea.width > 0)
                val inlay = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                    .single { it.renderer is NativeTableInlayRenderer }
                inlay.update()
                val renderer = inlay.renderer as NativeTableInlayRenderer
                val chrome = NativePresentationLayoutPolicy(editor).tableChrome()
                val columns = renderer.columnWidths()
                val width = inlay.widthInPixels
                val height = inlay.heightInPixels
                check(columns.size == 3 && columns.all { it >= chrome.minimumColumnWidth } &&
                    width == chrome.gridWidth(columns) && height == chrome.gridHeight(5))
                check(renderer.columnWidths(chrome, width) == columns)
                // Invoke the actual installed inlay renderer with the editor's live scheme and
                // measured geometry. This is deterministic paint evidence, not a screen capture.
                val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
                val graphics = image.createGraphics()
                try {
                    renderer.paint(inlay, graphics as java.awt.Graphics, Rectangle(0, 0, width, height), TextAttributes())
                    check(image.getRGB(0, 0) == editor.colorsScheme.defaultForeground.rgb)
                    check(image.getRGB(columns.first() / 2, chrome.rowHeight / 2) == editor.colorsScheme.defaultBackground.rgb)
                } finally {
                    graphics.dispose()
                }
                width
            }
            var splitDisposed = false
            try {
                val pair = listOf(primary, split)
                check(primary.editor !== split.editor && primary.editor.document === split.editor.document)
                val initialStamp = fixture.document.modificationStamp
                verifyInactive(pair, false)
                onEdt {
                    val table = modelFor(primary)
                    primary.editor.caretModel.moveToOffset(table.firstContentOffset)
                    val active = controller(primary).tableEvidenceSnapshot()
                    check(active.ownedInlays == 0 && active.ownedFolds == 0)
                    val inactive = controller(split).tableEvidenceSnapshot()
                    check(inactive.ownedInlays == 1 && inactive.ownedFolds == 2)
                    primary.editor.caretModel.moveToOffset(table.sourceRange.endOffset)
                    check(controller(primary).tableEvidenceSnapshot().ownedInlays == 1) { "half-open table end must be inactive" }
                    check(fixture.document.text == source && fixture.document.modificationStamp == initialStamp)
                }
                verifyInactive(pair, false)
                onEdt {
                    val chrome = NativePresentationLayoutPolicy(split.editor).tableChrome()
                    frame.setAutoRequestFocus(false)
                    frame.contentPane.add(split.getComponent(), BorderLayout.CENTER)
                    frame.contentPane.add(reserve, BorderLayout.EAST)
                    frame.contentPane.preferredSize = Dimension(chrome.maximumColumnWidth * 3 + 100, 500)
                    frame.pack()
                    frame.isVisible = true
                    frame.validate()
                }
                val colors = EditorColorsManager.getInstance()
                val light = requireNotNull(colors.getScheme(EditorColorsManager.getDefaultSchemeName()))
                val dark = colors.allSchemes.first { ColorUtil.isDark(it.defaultBackground) }
                check(!ColorUtil.isDark(light.defaultBackground))
                val originalScheme = onEdt { split.editor.colorsScheme }
                try {
                    listOf(light, dark).forEachIndexed { index, scheme ->
                        val broadFloor = onEdt {
                            (split.editor as EditorEx).setColorsScheme(scheme)
                            check(ColorUtil.isDark(split.editor.colorsScheme.defaultBackground) == (index == 1))
                            reserve.preferredSize = Dimension(0, 0)
                            frame.contentPane.invalidate()
                            frame.validate()
                            check(controller(split).refreshNow() == ProjectionApplyResult.APPLIED)
                            val chrome = NativePresentationLayoutPolicy(split.editor).tableChrome()
                            chrome.minimumColumnWidth * 3 + chrome.viewportInset * 2 + 100
                        }
                        val broadViewport = awaitViewport { it >= broadFloor }
                        verifyInactive(pair, false)
                        val broadWidth = paintAndMeasure()
                        val narrowLimit = onEdt {
                            val chrome = NativePresentationLayoutPolicy(split.editor).tableChrome()
                            val reserved = broadViewport - chrome.minimumColumnWidth * 2
                            check(reserved > 0)
                            reserve.preferredSize = Dimension(reserved, 0)
                            frame.contentPane.invalidate()
                            frame.validate()
                            chrome.minimumColumnWidth * 3 + chrome.viewportInset * 2
                        }
                        val narrowViewport = awaitViewport { it in 1 until narrowLimit }
                        val narrowWidth = paintAndMeasure()
                        check(broadViewport > narrowViewport && broadWidth > narrowWidth)
                        check(fixture.document.text == source && fixture.document.modificationStamp == initialStamp)
                    }
                } finally {
                    onEdt {
                        (split.editor as EditorEx).setColorsScheme(originalScheme)
                        check(controller(split).refreshNow() == ProjectionApplyResult.APPLIED)
                    }
                }
                select(primary)
                val anchor = onEdt { requireNotNull(modelFor(primary).rows[1].cells[1].sourceAnchorOffset) }
                onEdt {
                    primary.editor.caretModel.moveToOffset(anchor)
                    check(controller(primary).tableEvidenceSnapshot().ownedInlays == 0)
                    WriteCommandAction.writeCommandAction(project).withName("MarkFlow empty table cell edit")
                        .run<RuntimeException> { fixture.document.insertString(anchor, "filled") }
                }
                verifyInactive(pair, true)
                val undo = UndoManager.getInstance(project)
                check(onEdt { undo.isUndoAvailable(primary) })
                onEdt { undo.undo(primary) }
                verifyInactive(pair, false)
                check(onEdt { undo.isRedoAvailable(primary) })
                onEdt { undo.redo(primary) }
                verifyInactive(pair, true)
                onEdt { undo.undo(primary) }
                verifyInactive(pair, false)
                onEdt { FileDocumentManager.getInstance().saveDocument(fixture.document) }
                check(!FileDocumentManager.getInstance().isDocumentUnsaved(fixture.document))
                check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
                onEdt {
                    frame.contentPane.remove(split.getComponent())
                    frame.dispose()
                    provider.disposeEditor(split)
                }
                directEditors.remove(provider to split)
                splitDisposed = true
                closeFile(fixture.file)
                val reopened = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                check(reopened.editor !== primary.editor && reopened.editor.document === fixture.document)
                select(reopened)
                verifyInactive(listOf(reopened), false)
                check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
                return "tableRows=5 tableColumns=3 alignment=true explicitEmptyAnchors=true virtualPadding=true overflowIgnored=true " +
                    "unrelatedMarkdown=true parserReferencePreserved=true activeReveal=true halfOpenEnd=true independentEditors=true " +
                    "realWideNarrowViewport=true editorSchemes=light,dark gridPaint=true editUndoRedo=true automaticRefresh=true tableSaveReopen=true tableSourceStable=true"
            } finally {
                if (!splitDisposed) onEdt {
                    try {
                        frame.contentPane.remove(split.getComponent())
                    } finally {
                        try { frame.dispose() } finally {
                            provider.disposeEditor(split)
                            directEditors.remove(provider to split)
                        }
                    }
                }
                closeFile(fixture.file)
            }
        }

        private fun literalCodeEvidence(): String {
            val ordinaryLiteral = "\$hidden-ordinary\$ ![literal](literal-missing.png) [literal](https://example.invalid/literal)"
            val nestedLiteral = "\$hidden-nested\$ ![nested](nested-missing.png) [nested](https://example.invalid/nested)"
            val ordinary = "    $ordinaryLiteral\n\nTail caret.\n"
            val imageInline = "\$image-inline\$"
            val imageReference = "\$image-reference\$"
            val imageOuter = "\$image-outer\$"
            val localAsset = "literal-control.png"
            val delimiter = 96.toChar()
            val ambiguousImage = "![${delimiter}](a.png (${delimiter}](b(c.png))"
            val mixed = """
                > Quoted paragraph.
                >
                >     $nestedLiteral

                - List item.

                      $nestedLiteral

                ```text
                $ordinaryLiteral
                ```

                Inline `$ordinaryLiteral`.

                ![Inline `$imageInline`]($localAsset)

                ![Reference `$imageReference`][literal-image]

                [![Enclosing `$imageOuter`]($localAsset)](https://example.invalid/outer)

                $ambiguousImage

                Real ${'$'}x+1${'$'} [ordinary](https://example.invalid/ordinary) [real][actual].

                [actual]: https://example.invalid/reference
                [literal-image]: $localAsset

                Tail caret.
            """.trimIndent() + "\n"
            val expectedTargets = listOf(
                localAsset, localAsset, "https://example.invalid/outer",
                "https://example.invalid/ordinary", "https://example.invalid/reference",
            )

            // Exercise the production owned FileEditor and its actual presentation owners, not
            // an independently constructed planner/controller. No external navigation gesture is
            // performed. Positive image intents use a generated fixture-local image only.
            for ((index, source) in listOf(ordinary, mixed).withIndex()) {
                val mixedCase = index == 1
                val fixture = createFixture("owned-runtime-literal-$index.md", source)
                if (mixedCase) {
                    // The only permitted positive host image is an inert fixture-local PNG.
                    val pixelImage = BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB)
                    check(javax.imageio.ImageIO.write(pixelImage, "png", fixture.path.resolveSibling(localAsset).toFile()))
                }
                val manager = project.getService(FileEditorManager::class.java)
                fun select(owned: MarkFlowOwnedNativeFileEditor) = onEdt {
                    manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                    check(manager.getSelectedEditor(fixture.file) === owned)
                }
                fun controller(owned: MarkFlowOwnedNativeFileEditor) =
                    requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(owned.editor))
                fun verify(owned: MarkFlowOwnedNativeFileEditor, expected: String) = onEdt {
                    val editor = owned.editor
                    check(editor.document === fixture.document && fixture.document.text == expected)
                    val stamp = fixture.document.modificationStamp
                    val current = controller(owned)
                    val plan = requireNotNull(current.currentPlan)
                    check(plan.status == ProjectionPlanStatus.READY &&
                        plan.identity.source == expected && plan.identity.modificationStamp == stamp) {
                        "literal projection did not automatically reflect the current document"
                    }
                    // Unambiguous fixtures: verify the parser actually owns the literal regions.
                    val codeBlocks = plan.projections.filter { it.kind == NativeProjectionKind.CODE_BLOCK }
                    if (mixedCase) {
                        val occurrences = Regex("hidden-nested").findAll(expected).map { it.range.first }.toList()
                        check(occurrences.size == 2 && occurrences.all { offset ->
                            codeBlocks.any { it.sourceRange.contains(offset) }
                        }) { "nested quote/list literal fixture must remain parser-proven CODE_BLOCK" }
                        check(plan.projections.any { it.kind == NativeProjectionKind.CODE_FENCE } &&
                            plan.projections.any { it.kind == NativeProjectionKind.INLINE_CODE })
                    } else {
                        check(codeBlocks.size == 1 &&
                            codeBlocks.single().sourceRange.contains(expected.indexOf("hidden-ordinary")))
                    }
                    val derived = NativeDerivedProjectionPlanner.plan(plan)
                    val resources = NativeHostResourceProjectionPlanner.plan(plan)
                    check(derived.map { it.source } == if (mixedCase) listOf("x+1") else emptyList()) {
                        "literal code leaked derived intent or valid prose was lost: $derived"
                    }
                    check(resources.map { it.target } == if (mixedCase) expectedTargets else emptyList()) {
                        "literal code leaked host intent or parser-owned prose reference was lost: $resources"
                    }
                    val literal = SourceRangeExclusions(plan.literalCodeRanges())
                    check(derived.none { literal.intersects(it.sourceRange) })
                    if (mixedCase) {
                        val embeddedCode = listOf("image-inline", "image-reference", "image-outer")
                        check(embeddedCode.all { marker ->
                            val offset = expected.indexOf(marker)
                            check(offset >= 0)
                            literal.covering(offset) != null &&
                                plan.projections.none { projection ->
                                    projection.kind == NativeProjectionKind.INLINE_CODE && projection.sourceRange.contains(offset)
                                }
                        })
                        val ambiguousStart = expected.indexOf(ambiguousImage)
                        check(ambiguousStart >= 0)
                        val ambiguousRange = ProjectionRange(ambiguousStart, ambiguousStart + ambiguousImage.length)
                        check(ambiguousRange in plan.parserOwnedImageRanges)
                        val chosenDestination = requireNotNull(plan.parserInlineDestinationRanges[ambiguousRange])
                        check(expected.substring(chosenDestination.startOffset, chosenDestination.endOffset) == "b(c.png)")
                        check(resources.none { it.sourceRange.intersects(ambiguousRange.startOffset, ambiguousRange.endOffset) })
                        val containingResources = resources.filter { literal.intersects(it.sourceRange) }
                        check(containingResources.map { it.target } == expectedTargets.take(3))
                        check(containingResources.take(2).all {
                            it.kind == NativeHostResourceKind.LOCAL_IMAGE && it.sourceRange in plan.parserOwnedImageRanges
                        } && containingResources.last().kind == NativeHostResourceKind.EXTERNAL_LINK &&
                            plan.projections.any {
                                it.kind == NativeProjectionKind.LINK && it.sourceRange == containingResources.last().sourceRange
                            })
                    } else {
                        check(resources.none { literal.intersects(it.sourceRange) })
                    }
                    val derivedEvidence = requireNotNull(current.derivedEvidenceSnapshot())
                    val hostEvidence = requireNotNull(current.hostResourceEvidenceSnapshot())
                    check(derivedEvidence.planIdentity == plan.identity && hostEvidence.planIdentity == plan.identity)
                    check(hostEvidence.imageFailures == 0L && hostEvidence.navigationAccepted == 0L)
                    if (mixedCase) {
                        check(hostEvidence.localImages == 2 && hostEvidence.pendingImageLoads <= 2 &&
                            hostEvidence.decodedImages <= 2 && hostEvidence.externalLinks == 3)
                    } else {
                        check(hostEvidence.localImages == 0 && hostEvidence.pendingImageLoads == 0 &&
                            hostEvidence.decodedImages == 0 && hostEvidence.externalLinks == 0)
                    }
                    if (mixedCase) {
                        check(derivedEvidence.derivedFragments == 1)
                        if (expectJcef) {
                            check(derivedEvidence.renderRequests >= 1L)
                        } else {
                            check(derivedEvidence.renderRequests == 0L && derivedEvidence.rendererFailures >= 1L)
                        }
                    } else {
                        check(derivedEvidence.derivedFragments == 0 && derivedEvidence.renderRequests == 0L &&
                            derivedEvidence.pendingRequests == 0 && derivedEvidence.rendererFailures == 0L)
                    }
                    check(fixture.document.text == expected && fixture.document.modificationStamp == stamp)
                }

                val owned = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                try {
                    select(owned)
                    onEdt {
                        owned.editor.caretModel.moveToOffset(source.indexOf("Tail caret.") + 2)
                    }
                    verify(owned, source)
                    // Both actual editor colour schemes; change nothing outside the fixture.
                    onEdt {
                        val editor = owned.editor as EditorEx
                        val originalScheme = editor.colorsScheme
                        val colors = EditorColorsManager.getInstance()
                        val light = requireNotNull(colors.getScheme(EditorColorsManager.getDefaultSchemeName()))
                        val dark = colors.allSchemes.first { ColorUtil.isDark(it.defaultBackground) }
                        check(!ColorUtil.isDark(light.defaultBackground))
                        try {
                            listOf(light, dark).forEachIndexed { schemeIndex, scheme ->
                                editor.setColorsScheme(scheme)
                                check(ColorUtil.isDark(editor.colorsScheme.defaultBackground) == (schemeIndex == 1))
                                check(controller(owned).refreshNow() == ProjectionApplyResult.APPLIED)
                                verify(owned, source)
                                if (!mixedCase) {
                                    val ordinaryEvidence = controller(owned).evidenceSnapshot()
                                    check(ordinaryEvidence.indentedCodeModels == 1 &&
                                        ordinaryEvidence.indentedCodeInlays == 1 &&
                                        ordinaryEvidence.indentedCodeFullyConcealed == 1)
                                    val stamp = fixture.document.modificationStamp
                                    editor.caretModel.moveToOffset(source.indexOf("hidden-ordinary") + 3)
                                    val active = controller(owned).evidenceSnapshot()
                                    check(active.indentedCodeModels == 1 && active.indentedCodeInlays == 0 &&
                                        active.indentedCodeFolds == 0) { "active indented code did not reveal exact source" }
                                    check(fixture.document.text == source && fixture.document.modificationStamp == stamp)
                                    editor.caretModel.moveToOffset(source.indexOf("Tail caret.") + 2)
                                    check(controller(owned).evidenceSnapshot().indentedCodeInlays == 1)
                                }
                            }
                        } finally {
                            editor.setColorsScheme(originalScheme)
                            check(controller(owned).refreshNow() == ProjectionApplyResult.APPLIED)
                        }
                    }

                    val editOffset = source.indexOf(if (mixedCase) "nested-missing.png" else "literal-missing.png") + 6
                    val edited = source.substring(0, editOffset) + "X" + source.substring(editOffset)
                    onEdt {
                        owned.editor.caretModel.moveToOffset(editOffset)
                        WriteCommandAction.writeCommandAction(project)
                            .withName("MarkFlow literal code edit")
                            .run<RuntimeException> { fixture.document.insertString(editOffset, "X") }
                    }
                    verify(owned, edited)
                    val undo = UndoManager.getInstance(project)
                    check(onEdt { undo.isUndoAvailable(owned) })
                    onEdt { undo.undo(owned) }
                    verify(owned, source)
                    check(onEdt { undo.isRedoAvailable(owned) })
                    onEdt { undo.redo(owned) }
                    verify(owned, edited)
                    onEdt { undo.undo(owned) }
                    verify(owned, source)
                    onEdt { FileDocumentManager.getInstance().saveDocument(fixture.document) }
                    check(!FileDocumentManager.getInstance().isDocumentUnsaved(fixture.document))
                    check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
                    closeFile(fixture.file)
                    val reopened = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                    check(reopened.editor !== owned.editor && reopened.editor.document === fixture.document)
                    select(reopened)
                    verify(reopened, source)
                    check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
                } finally {
                    closeFile(fixture.file)
                }
            }
            return "literalContexts=indent,quote,list,fence,inline ordinaryMixed=true editorSchemes=light,dark " +
                "standaloneReveal=true zeroLiteralDerivedRequests=true zeroLiteralImageWork=true " +
                "ordinaryMathReferencePreserved=true imageDescriptionLiteral=true outerImageHostPreserved=true " +
                "enclosingLinkHostPreserved=true parserDestinationAgreement=true noNavigation=true editUndoRedo=true automaticRefresh=true " +
                "saveReopen=true sourceStable=true"
        }

        private fun referenceResolutionEvidence(): String {
            val literal = listOf("[unknown-short]", "[shown][unknown-full]", "[unknown-collapsed][]", "[fenced-only]", "[tab-only]")
            val known = listOf("[known-short]", "[known-full][KNOWN-TARGET]", "[known-collapsed][]", "[ordinary](https://example.invalid/inline)")
            val knownTargets = listOf("https://example.invalid/short", "https://example.invalid/full", "https://example.invalid/collapsed", "https://example.invalid/inline")
            val changing = "[changing-visible][changing]"
            val source = """
                [unknown-short]

                [shown][unknown-full]

                [unknown-collapsed][]

                [fenced-only]

                [tab-only]

                [known-short]

                [known-full][KNOWN-TARGET]

                [known-collapsed][]

                [ordinary](https://example.invalid/inline)

                [changing-visible][changing]

                Inline `[code-reference][known-target]`.

                ```text
                [fenced-only]: /not-a-definition
                [fenced-reference][known-target]
                ```

                ${'\t'}[tab-only]: https://example.invalid/literal-tab
                ${'\t'}[known-target]: https://example.invalid/literal-conflict

                [known-short]: https://example.invalid/short
                [known-target]: <https://example.invalid/full>
                [known-collapsed]: https://example.invalid/collapsed

                Tail caret.
            """.trimIndent() + "\n"
            val definition = "\n[changing]: https://example.invalid/added\n"
            val fixture = createFixture("owned-runtime-reference-resolution.md", source)
            val ownedProvider = requireNotNull(onEdt {
                FileEditorProviderManager.getInstance().getProvider(
                    MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID
                )
            })
            val primary = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
            val manager = project.getService(FileEditorManager::class.java)
            fun select(editor: MarkFlowOwnedNativeFileEditor) = onEdt {
                manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                check(manager.getSelectedEditor(fixture.file) === editor)
            }
            select(primary)
            val split = onEdt { ownedProvider.createEditor(project, fixture.file) }
            check(split is MarkFlowOwnedNativeFileEditor)
            directEditors += ownedProvider to split

            fun controller(editor: MarkFlowOwnedNativeFileEditor) =
                requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor.editor))
            fun sourceRange(text: String, raw: String): ProjectionRange {
                val standaloneReference = "$raw\n\n"
                val start = text.indexOf(standaloneReference)
                check(start >= 0 && (start == 0 || text[start - 1] == '\n') &&
                    text.indexOf(standaloneReference, start + standaloneReference.length) == -1) {
                    "reference fixture must identify exactly one standalone reference for $raw"
                }
                return ProjectionRange(start, start + raw.length)
            }
            fun collapsedOverlap(editor: Editor, range: ProjectionRange): Boolean =
                editor.foldingModel.allFoldRegions.any { fold ->
                    fold.isValid && !fold.isExpanded && fold.startOffset < range.endOffset &&
                        fold.endOffset > range.startOffset
                }
            fun linkOverlay(editor: Editor, range: ProjectionRange): Boolean =
                editor.markupModel.allHighlighters.any { highlighter ->
                    highlighter.isValid && highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 1 &&
                        highlighter.startOffset < range.endOffset && highlighter.endOffset > range.startOffset
                }
            fun rangeText(text: String, range: ProjectionRange) =
                text.substring(range.startOffset, range.endOffset)
            fun verifyInactive(editors: List<MarkFlowOwnedNativeFileEditor>, defined: Boolean) = onEdt {
                val expectedSource = if (defined) source + definition else source
                val expectedLinks = if (defined) known + changing else known
                val expectedTargets = if (defined) knownTargets + "https://example.invalid/added" else knownTargets
                val expectedLiteral = if (defined) literal else literal + changing
                check(fixture.document.text == expectedSource)
                val stamp = fixture.document.modificationStamp
                editors.forEach { owned ->
                    val editor = owned.editor
                    check(editor.document === fixture.document)
                    val plan = requireNotNull(controller(owned).currentPlan)
                    // Read exact automatic-refresh identity before caret reconciliation.
                    check(plan.status == ProjectionPlanStatus.READY && plan.identity.source == expectedSource &&
                        plan.identity.modificationStamp == stamp) { "reference projection is stale" }
                    editor.selectionModel.removeSelection()
                    editor.caretModel.moveToOffset(expectedSource.indexOf("Tail caret.") + 2)

                    val links = plan.projections.filter { it.kind == NativeProjectionKind.LINK }
                    check(links.map { rangeText(expectedSource, it.sourceRange) } == expectedLinks) {
                        "resolved reference identity differs from the fixture"
                    }
                    val hostLinks = NativeHostResourceProjectionPlanner.plan(plan)
                        .filter { resource -> resource.kind == NativeHostResourceKind.EXTERNAL_LINK }
                    check(hostLinks.map { resource -> resource.target } == expectedTargets &&
                        hostLinks.map { resource -> rangeText(expectedSource, resource.sourceRange) } == expectedLinks) {
                        "reference navigation authority differs from parser-selected definitions"
                    }
                    val hostEvidence = requireNotNull(controller(owned).hostResourceEvidenceSnapshot())
                    check(hostEvidence.planIdentity == plan.identity &&
                        hostEvidence.externalLinks == expectedTargets.size && hostEvidence.navigationAccepted == 0L) {
                        "owned host resource authority did not match the current plan"
                    }
                    links.forEach { link ->
                        check(link.syntaxRanges.isNotEmpty() && link.syntaxRanges.all { range ->
                            editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset)
                                ?.isExpanded == false
                        }) { "resolved reference syntax was not concealed" }
                        val content = link.contentRanges.single()
                        check(editor.markupModel.allHighlighters.any { highlighter ->
                            highlighter.isValid && highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 1 &&
                                highlighter.startOffset == content.startOffset && highlighter.endOffset == content.endOffset
                        }) { "resolved link overlay missing" }
                    }
                    expectedLiteral.forEach { raw ->
                        val range = sourceRange(expectedSource, raw)
                        check(!collapsedOverlap(editor, range) && !linkOverlay(editor, range)) {
                            "unresolved reference received link concealment or overlay"
                        }
                    }
                    check(plan.projections.any { it.kind == NativeProjectionKind.INLINE_CODE } &&
                        plan.projections.any { it.kind == NativeProjectionKind.CODE_FENCE }) {
                        "literal code contexts lost their independent projection"
                    }
                }
                check(fixture.document.text == expectedSource && fixture.document.modificationStamp == stamp) {
                    "reference presentation changed authoritative source"
                }
            }

            var splitDisposed = false
            try {
                val pair = listOf(primary, split)
                check(primary.editor !== split.editor && primary.editor.document === split.editor.document)
                val initialStamp = fixture.document.modificationStamp
                verifyInactive(pair, false)
                onEdt {
                    val linkRange = sourceRange(source, known.first())
                    val unresolvedRange = sourceRange(source, literal.first())
                    primary.editor.caretModel.moveToOffset(linkRange.startOffset + 2)
                    check(!collapsedOverlap(primary.editor, linkRange) && !linkOverlay(primary.editor, linkRange))
                    check(collapsedOverlap(split.editor, linkRange) && linkOverlay(split.editor, linkRange)) {
                        "active source reveal leaked into the second owned editor"
                    }
                    primary.editor.caretModel.moveToOffset(unresolvedRange.startOffset + 2)
                    check(!collapsedOverlap(primary.editor, unresolvedRange) &&
                        !linkOverlay(primary.editor, unresolvedRange))
                    check(collapsedOverlap(primary.editor, linkRange))
                    check(fixture.document.text == source && fixture.document.modificationStamp == initialStamp)
                }
                verifyInactive(pair, false)

                // Real light/dark editor schemes, confined to the fixture editor only.
                onEdt {
                    val editor = primary.editor as EditorEx
                    val originalScheme = editor.colorsScheme
                    val colors = EditorColorsManager.getInstance()
                    val light = requireNotNull(colors.getScheme(EditorColorsManager.getDefaultSchemeName()))
                    val dark = colors.allSchemes.first { ColorUtil.isDark(it.defaultBackground) }
                    check(!ColorUtil.isDark(light.defaultBackground))
                    try {
                        listOf(light, dark).forEachIndexed { index, scheme ->
                            editor.setColorsScheme(scheme)
                            check(ColorUtil.isDark(editor.colorsScheme.defaultBackground) == (index == 1))
                            check(controller(primary).refreshNow() == ProjectionApplyResult.APPLIED)
                            verifyInactive(pair, false)
                        }
                    } finally {
                        editor.setColorsScheme(originalScheme)
                        check(controller(primary).refreshNow() == ProjectionApplyResult.APPLIED)
                    }
                    check(fixture.document.text == source && fixture.document.modificationStamp == initialStamp)
                }

                // Each subsequent onEdt invocation observes the queued document listener refresh,
                // not a manually installed projection plan.
                onEdt {
                    WriteCommandAction.writeCommandAction(project)
                        .withName("MarkFlow reference definition add")
                        .run<RuntimeException> { fixture.document.insertString(fixture.document.textLength, definition) }
                }
                verifyInactive(pair, true)
                val undo = UndoManager.getInstance(project)
                check(onEdt { undo.isUndoAvailable(primary) })
                onEdt { undo.undo(primary) }
                verifyInactive(pair, false)
                check(onEdt { undo.isRedoAvailable(primary) })
                onEdt { undo.redo(primary) }
                verifyInactive(pair, true)
                onEdt {
                    WriteCommandAction.writeCommandAction(project)
                        .withName("MarkFlow reference definition remove")
                        .run<RuntimeException> {
                            fixture.document.deleteString(source.length, source.length + definition.length)
                        }
                }
                verifyInactive(pair, false)
                onEdt { FileDocumentManager.getInstance().saveDocument(fixture.document) }
                check(!FileDocumentManager.getInstance().isDocumentUnsaved(fixture.document))
                check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
                onEdt { ownedProvider.disposeEditor(split) }
                directEditors.remove(ownedProvider to split)
                splitDisposed = true
                closeFile(fixture.file)
                val reopened = openFile(fixture.file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
                check(reopened.editor !== primary.editor && reopened.editor.document === fixture.document)
                select(reopened)
                verifyInactive(listOf(reopened), false)
                check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
                return "resolvedControls=4 literalControls=6 literalCodeContexts=true hostReferenceAuthority=true activeReveal=true " +
                    "independentSplit=true editorSchemes=light,dark definitionAddRemove=true undoRedo=true " +
                    "automaticRefresh=true saveReopen=true sourceStable=true"
            } finally {
                if (!splitDisposed) {
                    onEdt { ownedProvider.disposeEditor(split) }
                    directEditors.remove(ownedProvider to split)
                }
                closeFile(fixture.file)
            }
        }

        @Suppress("DEPRECATION")
        private fun verifyRestartedEditor(): String {
            val path = historyFixturePath()
            val expected = Files.newBufferedReader(historyExpectedPath()).use {
                gson.fromJson(it, HistoryRestartExpected::class.java)
            }
            val pid = ProcessHandle.current().pid()
            check(pid != expected.pid && expected.pid > 0) { "history did not cross IDE processes" }
            val source = historyFixtureSource()
            check(Files.readString(path, StandardCharsets.UTF_8) == source)
            val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
            // Do not open or select the file, set state, or reload history here: startup must do it.
            while (System.nanoTime() < deadline) {
                val restored = onEdt {
                    val manager = project.getService(FileEditorManager::class.java)
                    val opened = manager.getSelectedEditor(file) as? MarkFlowOwnedNativeFileEditor
                    if (manager.selectedFiles.firstOrNull() != file || opened == null) return@onEdt false
                    val editor = opened.editor
                    val caret = editor.caretModel.primaryCaret
                    editor.document === FileDocumentManager.getInstance().getDocument(file) &&
                        editor.document.text == source && caret.offset == expected.caret &&
                        caret.hasSelection() && caret.selectionStart == expected.caret &&
                        caret.selectionEnd == expected.anchor && caret.leadSelectionOffset == expected.anchor &&
                        editor.scrollingModel.verticalScrollOffset == expected.scroll
                }
                if (restored) {
                    check(Files.readString(path, StandardCharsets.UTF_8) == source)
                    return "seedPid=${expected.pid} restoredPid=$pid selectedTab=true caretSelectionRestored=true " +
                        "persistedScroll=true sourceStable=true"
                }
                Thread.sleep(100)
            }
            // Capture the actual mismatch only after the original deadline. Never open,
            // select, focus, or restore an editor during observation.
            val observed = runCatching {
                onEdt {
                    val manager = project.getService(FileEditorManager::class.java)
                    val selected = manager.getSelectedEditor(file)
                    val owned = manager.getEditors(file).filterIsInstance<MarkFlowOwnedNativeFileEditor>().singleOrNull()
                    val provider = when (selected) {
                        null -> "none"
                        is MarkFlowOwnedNativeFileEditor -> "owned"
                        else -> "other"
                    }
                    val editor = owned?.editor
                    val caret = editor?.caretModel?.primaryCaret
                    "tab=${manager.selectedFiles.firstOrNull() == file} provider=$provider " +
                        "owned=${owned != null} caret=${caret?.offset} selection=${caret?.selectionStart}:${caret?.selectionEnd} " +
                        "lead=${caret?.leadSelectionOffset} scroll=${editor?.scrollingModel?.verticalScrollOffset} " +
                        "viewportHeight=${editor?.scrollingModel?.visibleArea?.height} " +
                        "sameDocument=${editor != null && editor.document === FileDocumentManager.getInstance().getDocument(file)} " +
                        "sourceStable=${editor?.document?.text == source}"
                }
            }.getOrElse { "observationUnavailable=${it.javaClass.simpleName}" }
            error(
                "IDE startup did not restore owned history: expected caret=${expected.caret} " +
                    "anchor=${expected.anchor} scroll=${expected.scroll}; observed $observed"
            )
        }

        private fun createFixture(name: String, source: String): Fixture {
            val root = tempRoot ?: run {
                val projectBase = project.basePath?.let(Paths::get)
                    ?: error("owned FileEditor runtime evidence project has no basePath")
                Files.createTempDirectory(projectBase, ".markflow-owned-runtime-").also { tempRoot = it }
            }
            val path = root.resolve(name)
            Files.writeString(path, source, StandardCharsets.UTF_8)
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: error("VirtualFile unavailable for $path")
            val document = onEdt {
                FileDocumentManager.getInstance().getDocument(file)
                    ?: error("Document unavailable for $path")
            }
            check(document.text == source)
            return Fixture(path, file, document)
        }

        @Suppress("DEPRECATION")
        private fun openFile(file: VirtualFile): List<FileEditor> {
            val editors = onEdt {
                val manager = project.getService(FileEditorManager::class.java)
                manager.openFile(file, false)
                manager.getEditors(file).toList()
            }
            if (file !in openedFiles) openedFiles += file
            return editors
        }

        private fun closeFile(file: VirtualFile) {
            if (openedFiles.remove(file)) {
                onEdt { project.getService(FileEditorManager::class.java).closeFile(file) }
            }
        }

        private fun cleanupOpenedFiles() {
            openedFiles.toList().asReversed().forEach(::closeFile)
        }

        private fun cleanupDirectEditors() {
            directEditors.toList().asReversed().forEach { providerAndEditor ->
                val provider = providerAndEditor.first
                val editor = providerAndEditor.second
                runCatching {
                    onEdt { provider.disposeEditor(editor) }
                }
            }
            directEditors.clear()
        }

        /**
         * Real installed owned FileEditor normal completion and generation recovery. The deterministic
         * queue/cancellation/stall/timeout tests separately exercise artificial backend failures;
         * do not manufacture a production JCEF hang here or infer a production failure rate.
         */
        private fun derivedRuntimeCompletionEvidence(
            fixture: Fixture,
            owned: MarkFlowOwnedNativeFileEditor,
            source: String,
            ownerBaseline: Pair<Int, Int>,
        ): String {
            val manager = project.getService(FileEditorManager::class.java)
            val controller = requireNotNull(onEdt { NativeMarkFlowProductionLifecycle.ownedController(owned.editor) })
            val tail = "Tail caret."
            val change = "x^2"
            val editOffset = source.indexOf(change)
            check(editOffset >= 0 && source.indexOf(change, editOffset + change.length) == -1)
            val edited = source.replaceRange(editOffset, editOffset + change.length, "x^3")
            val expectedKinds = setOf(NativeDerivedProjectionKind.MERMAID, NativeDerivedProjectionKind.KATEX_DISPLAY)

            fun selectTail(expected: String) = onEdt {
                manager.setSelectedEditor(fixture.file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                check(manager.getSelectedEditor(fixture.file) === owned)
                check(owned.editor.document === fixture.document && fixture.document.text == expected)
                owned.editor.selectionModel.removeSelection()
                owned.editor.caretModel.moveToOffset(expected.indexOf(tail) + 2)
            }

            // Poll immutable evidence from the probe worker, never block the EDT and never
            // reapply a plan to make the oracle green. Existing runtime request deadlines and
            // generation ownership remain authoritative; this is only an acceptance wait.
            fun awaitCompletion(expected: String, coldStart: Boolean = false): NativeDerivedPresentationEvidence {
                val start = System.nanoTime()
                // Cold entry load (60s), handshake (10s) and dispatch (65s) have separate
                // maintained default budgets. Allow native decoding/EDT delivery margin in
                // this observational acceptance bound; normal completions return immediately.
                val limit = TimeUnit.SECONDS.toNanos(if (coldStart) 180L else 90L)
                var last: NativeDerivedPresentationEvidence? = null
                while (System.nanoTime() - start < limit) {
                    val settled = onEdt {
                        check(owned.editor.document === fixture.document && fixture.document.text == expected)
                        val stamp = fixture.document.modificationStamp
                        val plan = requireNotNull(controller.currentPlan)
                        if (plan.identity.source != expected || plan.identity.modificationStamp != stamp) {
                            return@onEdt null // Await the automatic Document listener refresh.
                        }
                        check(plan.status == ProjectionPlanStatus.READY)
                        val projections = NativeDerivedProjectionPlanner.plan(plan)
                        check(projections.size == 2 && projections.map { it.kind }.toSet() == expectedKinds)
                        val evidence = requireNotNull(controller.derivedEvidenceSnapshot())
                        last = evidence
                        check(evidence.planIdentity == plan.identity && evidence.derivedFragments == 2)
                        val complete = if (expectJcef) {
                            if (evidence.pendingRequests == 0) {
                                check(evidence.rendererFailures == 0L && evidence.missingArtifacts == 0L) {
                                    "real owned mixed renderer completed without all artifacts"
                                }
                            }
                            evidence.pendingRequests == 0 && evidence.decodedArtifacts == 2 &&
                                evidence.ownedInlays == 2 && evidence.ownedFolds == 2 &&
                                evidence.collapsedFolds == 2
                        } else {
                            evidence.pendingRequests == 0 && evidence.renderRequests == 0L &&
                                evidence.decodedArtifacts == 0 && evidence.ownedInlays == 0 &&
                                evidence.ownedFolds == 0 && evidence.rendererFailures >= 2L
                        }
                        if (complete) evidence else null
                    }
                    if (settled != null) return settled
                    Thread.sleep(100)
                }
                error("owned mixed renderer evidence incomplete: pending=${last?.pendingRequests} " +
                    "decoded=${last?.decodedArtifacts} failures=${last?.rendererFailures} missing=${last?.missingArtifacts}")
            }

            try {
                selectTail(source)
                val before = awaitCompletion(source, coldStart = true)
                val initialStamp = onEdt { fixture.document.modificationStamp }
                onEdt {
                    owned.editor.caretModel.moveToOffset(editOffset + 1)
                    if (expectJcef) {
                        val active = requireNotNull(controller.derivedEvidenceSnapshot())
                        check(active.ownedInlays == 1 && active.collapsedFolds == 1) {
                            "active math source failed to reveal"
                        }
                    }
                    check(fixture.document.text == source && fixture.document.modificationStamp == initialStamp)
                    WriteCommandAction.writeCommandAction(project)
                        .withName("MarkFlow mixed derived generation edit")
                        .run<RuntimeException> {
                            fixture.document.replaceString(editOffset, editOffset + change.length, "x^3")
                        }
                }
                selectTail(edited)
                val afterEdit = awaitCompletion(edited)
                if (expectJcef) check(afterEdit.renderRequests > before.renderRequests) {
                    "changed math did not request a new renderer result"
                }

                val undo = UndoManager.getInstance(project)
                check(onEdt { undo.isUndoAvailable(owned) })
                onEdt { undo.undo(owned) }
                selectTail(source)
                val restored = awaitCompletion(source)
                if (expectJcef) check(restored.renderRequests > afterEdit.renderRequests) {
                    "restored math did not request a new renderer result"
                }
                onEdt { FileDocumentManager.getInstance().saveDocument(fixture.document) }
                check(!FileDocumentManager.getInstance().isDocumentUnsaved(fixture.document))
                check(Files.readString(fixture.path, StandardCharsets.UTF_8) == source)
            } finally {
                closeFile(fixture.file)
            }
            onEdt {
                check(owned.editor.isDisposed)
                check(MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics == ownerBaseline.first &&
                    MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics == ownerBaseline.second) {
                    "mixed renderer fixture retained an owned editor/presentation owner"
                }
            }
            val mode = if (expectJcef) "jcefArtifacts=2" else "noJcefSourceFallback=true"
            return "mixedFragments=2 $mode initialGenerationComplete=true editedGenerationComplete=true " +
                "undoGenerationComplete=true derivedAutomaticRefresh=true derivedSourceRestored=true " +
                "derivedOwnerDisposed=true"
        }

        private fun captureEvidenceAtRequestBoundary(controller: NativePresentationController): NativeDerivedPresentationEvidence =
            requireNotNull(
                onEdt {
                    // applyPlan creates the retained renderer and records renderRequests
                    // synchronously before the asynchronous renderer result arrives. Force one
                    // exact-current plan application instead of polling wall-clock time.
                    controller.refreshNow()
                    controller.derivedEvidenceSnapshot()
                }
            )

        private fun resourceSnapshot(name: String, openFiles: Int): ResourceSnapshot {
            val editorCounts = onEdt {
                val editors = EditorFactory.getInstance().allEditors.filter { it.project === project }
                val controllers = editors.count { NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(it) }
                Triple(
                    editors.size,
                    controllers,
                    DerivedRendererRuntimeFactory.EP_NAME.extensionList.size,
                )
            }
            val runtime = Runtime.getRuntime()
            val cefProcesses = ProcessHandle.allProcesses().use { processStream ->
                processStream.filter { handle ->
                    val command = handle.info().commandLine().orElse("")
                    command.contains("cef", ignoreCase = true) ||
                        command.contains("chromium", ignoreCase = true)
                }.count().toInt()
            }
            return ResourceSnapshot(
                name = name,
                openFiles = openFiles,
                nativeEditors = editorCounts.first,
                presentationControllers = editorCounts.second,
                ownedEditors = MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics,
                ownedPresentationOwners = MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics,
                rendererFactories = editorCounts.third,
                cefProcesses = cefProcesses,
                heapUsedBytes = runtime.totalMemory() - runtime.freeMemory(),
                heapCommittedBytes = runtime.totalMemory(),
                rssKb = readRssKb(),
            )
        }

        private fun readRssKb(): Long? = runCatching {
            Files.readAllLines(Path.of("/proc/self/status"))
                .firstOrNull { it.startsWith("VmRSS:") }
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.getOrNull(1)
                ?.toLong()
        }.getOrNull()

        private fun inputMethodEvent(
            editor: Editor,
            text: String,
            committedCharacterCount: Int,
        ): InputMethodEvent = InputMethodEvent(
            editor.contentComponent,
            InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
            System.currentTimeMillis(),
            AttributedString(text).iterator,
            committedCharacterCount,
            TextHitInfo.afterOffset(0),
            TextHitInfo.afterOffset(0),
        )

        private fun initialViewportShowing(component: JComponent): Boolean {
            // Observe the pinned platform's initial lifecycle event, including
            // force-show markers. Swing visibility alone is not equivalent.
            var showing: Boolean? = null
            val witness = UiNotifyConnector.installOn(component, object : Activatable {
                override fun showNotify() {
                    showing = true
                }

                override fun hideNotify() {
                    showing = false
                }
            }, true)
            try {
                return checkNotNull(showing) { "viewport visibility witness did not report its initial state" }
            } finally {
                Disposer.dispose(witness)
            }
        }

        private fun verifyViewportRestoreOnShow(provider: FileEditorProvider, fixture: Fixture) {
            val shown = onEdt { provider.createEditor(project, fixture.file) }
            check(shown is MarkFlowOwnedNativeFileEditor)
            directEditors += provider to shown
            val frame = onEdt { JFrame("MarkFlow Viewport Restore Probe") }
            try {
                val source = fixture.document.text
                val stamp = fixture.document.modificationStamp
                val snapshot = onEdt {
                    val content = shown.editor.contentComponent
                    check(!initialViewportShowing(content))
                    val state = shown.getState(FileEditorStateLevel.FULL) as MarkFlowOwnedNativeFileEditorState
                    shown.setState(state.copy(verticalScrollOffset = 120))
                    shown.setState(state.copy(verticalScrollOffset = 240))
                    check((shown.getState(FileEditorStateLevel.FULL) as MarkFlowOwnedNativeFileEditorState)
                        .verticalScrollOffset == 240)
                    frame.setAutoRequestFocus(false)
                    frame.contentPane.add(shown.getComponent())
                    frame.setSize(800, 500)
                    frame.isVisible = true
                    frame.validate()
                    state
                }
                // The 263 connector queues hierarchy-show work on the EDT at the
                // current modality. Wait for a FIFO barrier, not a repeated retry.
                val shownBarrier = CountDownLatch(1)
                onEdt {
                    ApplicationManager.getApplication().invokeLater(
                        { shownBarrier.countDown() }, ModalityState.current(),
                    )
                }
                check(shownBarrier.await(10, TimeUnit.SECONDS)) { "shown viewport lifecycle callback did not drain" }
                onEdt {
                    check(initialViewportShowing(shown.editor.contentComponent))
                    check(shown.editor.scrollingModel.verticalScrollOffset == 240) {
                        "first-show restore did not apply the newest hidden viewport"
                    }
                    check(shown.editor.caretModel.primaryCaret.offset == snapshot.caretOffset)
                    // A visible editor must consume each state synchronously; a
                    // later notification must not overwrite the newest viewport.
                    shown.setState(snapshot.copy(verticalScrollOffset = 180))
                    check(shown.editor.scrollingModel.verticalScrollOffset == 180)
                    shown.setState(snapshot.copy(verticalScrollOffset = 320))
                    check(shown.editor.scrollingModel.verticalScrollOffset == 320)
                    check((shown.getState(FileEditorStateLevel.FULL) as MarkFlowOwnedNativeFileEditorState)
                        .verticalScrollOffset == 320)
                    check(fixture.document.text == source && fixture.document.modificationStamp == stamp)
                }
            } finally {
                onEdt {
                    try {
                        frame.contentPane.remove(shown.getComponent())
                    } finally {
                        try {
                            frame.dispose()
                        } finally {
                            provider.disposeEditor(shown)
                            directEditors.remove(provider to shown)
                        }
                    }
                }
            }
        }

        private fun plainSource(): String = buildString {
            append("# Leap 2 plain runtime evidence\n\n")
            repeat(220) { index -> append("plain line ").append(index).append(" remains native.\n") }
        }

        private fun derivedSource(): String {
            val dollar = '$'
            return """
                # Leap 2 derived runtime evidence

                ```mermaid
                flowchart LR
                    A --> B
                ```

                Display math:

                ${dollar}${dollar}
                \int_0^1 x^2 dx = \frac{1}{3}
                ${dollar}${dollar}

                Tail caret.
            """.trimIndent() + "\n"
        }
        private fun <T> onEdt(block: () -> T): T {
            if (ApplicationManager.getApplication().isDispatchThread) return block()
            var result: Result<T>? = null
            ApplicationManager.getApplication().invokeAndWait {
                result = runCatching(block)
            }
            return requireNotNull(result).getOrThrow()
        }

        private fun case(id: String, block: () -> String) {
            check(cases.none { it.id == id }) { "duplicate owned FileEditor runtime evidence case id: $id" }
            val result = try {
                CaseResult(id, "PASS", block())
            } catch (failure: Throwable) {
                CaseResult(
                    id, "FAIL", failureDetail(failure, probeLocation = id == "screen-reader-transition-two-editors"),
                )
            }
            cases += result
            if (result.outcome != "PASS") throw ProbeCaseFailure(id, result.detail)
        }

        private fun <T> caseValue(id: String, block: () -> Pair<T, String>): T {
            var value: T? = null
            case(id) {
                val resolvedAndDetail = block()
                val resolved = resolvedAndDetail.first
                val detail = resolvedAndDetail.second
                value = resolved
                detail
            }
            @Suppress("UNCHECKED_CAST")
            return value as T
        }

        private fun finish(verdict: String) {
            cleanupOpenedFiles()
            cleanupDirectEditors()
            tempRoot?.let { root -> runCatching { root.toFile().deleteRecursively() } }
            tempRoot = null
            try {
                output.parent?.let(Files::createDirectories)
                Files.writeString(
                    output,
                    gson.toJson(
                        Evidence(
                            schemaVersion = 1,
                            selectedShell = "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION",
                            ideBuild = ApplicationInfo.getInstance().build.asString(),
                            expectJcef = expectJcef,
                            verdict = verdict,
                            cases = cases,
                            resourceSnapshots = resourceSnapshots,
                            screenReaderCheckpoints = screenReaderCheckpoints,
                        )
                    ),
                    StandardCharsets.UTF_8,
                )
            } finally {
                ApplicationManager.getApplication().invokeLater {
                    ApplicationManager.getApplication().exit(true, true, false)
                }
            }
        }

        private fun failureDetail(failure: Throwable, probeLocation: Boolean = false): String {
            val message = failure.message?.replace(Regex("[\\r\\n]+"), " ")?.take(400)
            val location = if (probeLocation) {
                failure.stackTrace.firstOrNull {
                    it.className.startsWith(OwnedNativeFileEditorRuntimeProbe::class.java.name)
                }?.let { " at ${it.methodName}:${it.lineNumber}" }.orEmpty()
            } else ""
            return if (message.isNullOrBlank()) "${failure.javaClass.name}$location" else
                "${failure.javaClass.name}$location: $message"
        }
    }

    private data class ScreenReaderCheckpoint(
        val stage: String,
        val reached: Boolean,
        val observations: List<ScreenReaderObservation>,
        val detail: String? = null,
    )

    private data class AccessibleSourceStatus(
        val accessibleCharCount: Int,
        val textExact: Boolean,
        val noCollapsedOffsets: Boolean,
        val visualLineMapping: Boolean,
        val characterBoundsVisible: Boolean,
        val caretSelectionExact: Boolean,
    ) {
        val safe: Boolean
            get() = textExact && noCollapsedOffsets && visualLineMapping && characterBoundsVisible && caretSelectionExact
    }

    private data class ScreenReaderObservation(
        val caret: Int,
        val ordinaryCollapsed: Int,
        val headingInlays: Int,
        val headingConcealed: Int,
        val tableInlays: Int,
        val tableFolds: Int,
        val pending: Int,
        val decoded: Int,
        val derivedInlays: Int,
        val derivedFolds: Int,
        val derivedCollapsed: Int,
        val errorInlays: Int,
        val requests: Long,
        val staleRejected: Long,
        val rendererFailures: Long,
        val foldingEnabled: Boolean,
        val sourceStatus: AccessibleSourceStatus?,
    )

    private data class Fixture(
        val path: Path,
        val file: VirtualFile,
        val document: com.intellij.openapi.editor.Document,
    )

    private data class HistoryRestartExpected(
        val pid: Long,
        val caret: Int,
        val anchor: Int,
        val scroll: Int,
    )

    private data class ProviderEvidence(
        val ids: List<String>,
        val ownedProviderIndex: Int,
        val platformTextPresent: Boolean,
    )

    private data class CaseResult(
        val id: String,
        val outcome: String,
        val detail: String,
    )

    private data class ResourceSnapshot(
        val name: String,
        val openFiles: Int,
        val nativeEditors: Int,
        val presentationControllers: Int,
        val ownedEditors: Int,
        val ownedPresentationOwners: Int,
        val rendererFactories: Int,
        val cefProcesses: Int,
        val heapUsedBytes: Long,
        val heapCommittedBytes: Long,
        val rssKb: Long?,
    )

    private data class Evidence(
        val schemaVersion: Int,
        val selectedShell: String,
        val ideBuild: String,
        val expectJcef: Boolean,
        val verdict: String,
        val cases: List<CaseResult>,
        val resourceSnapshots: List<ResourceSnapshot>,
        val screenReaderCheckpoints: List<ScreenReaderCheckpoint>,
    )

    private class ProbeCaseFailure(id: String, detail: String) : RuntimeException("$id: $detail")

    private const val PLATFORM_TEXT_EDITOR_TYPE_ID = "text-editor"
}

/** Starts maintained owned-FileEditor runtime evidence only in its dedicated evidence JVM. */
class OwnedNativeFileEditorRuntimeProbeProjectActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        OwnedNativeFileEditorRuntimeProbe.startIfRequested(project)
    }
}


/** Pure predicate used only by the isolated synthetic keyboard Undo diagnostic. */
internal fun nativeFixtureUndoConfirmationMatches(
    exactOwner: Boolean,
    title: String?,
    expectedTitle: String,
    messageTexts: List<String>,
    expectedDescription: String,
    enabledButtonTexts: List<String?>,
    ok: String,
    cancel: String,
): Boolean =
    exactOwner && title == expectedTitle && expectedDescription.isNotBlank() &&
        messageTexts.count { it == expectedDescription } == 1 &&
        messageTexts.all { it == expectedDescription || it == expectedTitle } &&
        enabledButtonTexts.size == 2 && enabledButtonTexts.count { it == ok } == 1 &&
        enabledButtonTexts.count { it == cancel } == 1 && ok != cancel
