package com.algorist.markflow.editor.native

import com.intellij.notification.Notification
import com.intellij.notification.NotificationsManager
import com.algorist.markflow.settings.MarkFlowSettingsService
import com.algorist.markflow.settings.state.KatexDisplayDensity
import com.algorist.markflow.settings.state.MermaidErrorDisplay
import com.algorist.markflow.settings.state.MermaidSizeMode
import com.algorist.markflow.settings.state.ThemeSource
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.ide.ui.LafManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.EditorMarkupModel
import com.intellij.openapi.editor.ex.EditorSettingsExternalizable
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Key
import com.intellij.ui.components.JBScrollPane
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.util.IdentityHashMap
import java.util.Locale
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Narrow Starter/Driver-only seam for #339 deterministic visual acceptance.
 *
 * It changes only test-sandbox appearance/window state and exposes read-only presentation geometry.
 * It never mutates the authoritative Markdown [com.intellij.openapi.editor.Document], never creates
 * presentation owners, and has no production registration or startup hook.
 */
@Suppress("unused")
internal object NativeVisualAcceptanceE2EBridge {
    private const val INITIAL_WINDOW_WIDTH = 1900
    private const val INITIAL_WINDOW_HEIGHT = 1000
    private const val TARGET_VIEWPORT_WIDTH = 1200
    private const val TARGET_VIEWPORT_HEIGHT = 760
    private const val PLATFORM_MARKDOWN_TABLE_INLAY_PROVIDER_CLASS =
        "org.intellij.plugins.markdown.editor.tables.ui.MarkdownTableInlayProvider"
    private const val PLATFORM_MARKDOWN_TABLE_INLAY_KEY_NAME = "MarkdownDisableTableInlaysKey"
    private const val PLATFORM_MARKDOWN_CODE_FENCE_BACKGROUND_KEY_NAME = "MARKDOWN_CODE_FENCE_BACKGROUND"
    private var platformMarkdownTableInlayListenerInstalled = false

    // #669 diagnostic scope only. Standalone visual callers keep their existing
    // application-lifetime behavior unless they explicitly begin a scope.
    private class VisualScope(
        val listenerOwner: Disposable,
        val restoreSettings: () -> Unit,
        val settingsMatch: () -> Boolean,
        val inspectionWidget: Boolean,
    ) {
        val windows = IdentityHashMap<Window, Rectangle>()
        var expiredNotifications = 0
    }

    private var visualScope: VisualScope? = null

    fun beginReversibleVisualScope() {
        val application = ApplicationManager.getApplication()
        application.assertIsDispatchThread()
        check(visualScope == null && !platformMarkdownTableInlayListenerInstalled) {
            "Visual scope requires an unused listener owner"
        }
        check(EditorFactory.getInstance().allEditors.none {
            it.getUserData(platformMarkdownTableInlayKey) == true
        }) { "Visual scope cannot start with an already suppressed editor" }
        val editorSettings = EditorSettingsExternalizable.getInstance()
        val inspectionWidget = editorSettings.isShowInspectionWidget
        val laf = LafManager.getInstance()
        val originalTheme = laf.currentUIThemeLookAndFeel
        val originalAutodetect = laf.autodetect
        val originalSwingLaf = UIManager.getLookAndFeel().javaClass.name
        val colors = EditorColorsManager.getInstance()
        val originalScheme = colors.globalScheme
        val settings = MarkFlowSettingsService.getInstance()
        val originalSettings = settings.state.copy()
        visualScope = VisualScope(
            listenerOwner = Disposer.newDisposable(application, "MarkFlow visual acceptance scope"),
            restoreSettings = {
                laf.autodetect = false
                if (laf.currentUIThemeLookAndFeel.id != originalTheme.id) {
                    laf.currentUIThemeLookAndFeel = originalTheme
                    laf.updateUI()
                }
                @Suppress("UsePropertyAccessSyntax")
                colors.setGlobalScheme(originalScheme)
                settings.updateFromUi(originalSettings.copy())
                laf.autodetect = originalAutodetect
                editorSettings.isShowInspectionWidget = inspectionWidget
            },
            settingsMatch = {
                laf.currentUIThemeLookAndFeel.id == originalTheme.id &&
                    laf.autodetect == originalAutodetect &&
                    UIManager.getLookAndFeel().javaClass.name == originalSwingLaf &&
                    colors.globalScheme === originalScheme &&
                    settings.state == originalSettings &&
                    editorSettings.isShowInspectionWidget == inspectionWidget
            },
            inspectionWidget = inspectionWidget,
        )
    }

    private fun suppressedEditorsRemain(): Boolean =
        EditorFactory.getInstance().allEditors.any {
            it.getUserData(platformMarkdownTableInlayKey) == true
        }

    /**
     * Exercise the real listener and real global state on the healthy, completed
     * bounded capture path. A fatal case still owns its original IDE teardown;
     * this method must never be used to authorize reuse of a contaminated IDE.
     */
    fun proveAndRestoreReversibleVisualScope(): String {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val scope = checkNotNull(visualScope)
        check(platformMarkdownTableInlayListenerInstalled)
        check(!suppressedEditorsRemain()) { "Visual scope still owns a live suppressed editor" }

        val factory = EditorFactory.getInstance()
        val liveProbe = factory.createEditor(factory.createDocument("visual-scope-probe"))
        try {
            check(liveProbe.getUserData(platformMarkdownTableInlayKey) == true &&
                suppressedEditorsRemain()) {
                "Live suppressed editor negative control was not detected"
            }
        } finally {
            factory.releaseEditor(liveProbe)
        }
        check(!suppressedEditorsRemain())

        Disposer.dispose(scope.listenerOwner)
        platformMarkdownTableInlayListenerInstalled = false
        scope.restoreSettings()
        for ((window, bounds) in scope.windows) {
            check(window.isDisplayable) { "Visual scope lost its original window" }
            window.bounds = bounds
            window.validate()
        }
        check(scope.windows.isNotEmpty() && scope.windows.all { (window, bounds) ->
            window.bounds == bounds
        }) { "Visual scope window bounds did not restore" }
        check(scope.settingsMatch()) { "Visual scope did not restore original global settings" }

        // A real newly constructed editor must no longer be tagged by the
        // disposed listener. This falsifies a mere boolean-only reset.
        val freshProbe = factory.createEditor(factory.createDocument("visual-scope-fresh-probe"))
        try {
            check(freshProbe.getUserData(platformMarkdownTableInlayKey) != true) {
                "Visual scope listener still tags newly created editors after disposal"
            }
        } finally {
            factory.releaseEditor(freshProbe)
        }
        val editorSettings = EditorSettingsExternalizable.getInstance()
        try {
            editorSettings.isShowInspectionWidget = !scope.inspectionWidget
            check(!scope.settingsMatch()) { "Visual scope accepted an actual settings drift" }
        } finally {
            editorSettings.isShowInspectionWidget = scope.inspectionWidget
        }
        check(scope.settingsMatch() && !suppressedEditorsRemain())
        visualScope = null
        // Window readback is synchronous; async WM/theme effects and irreversible
        // notification expiry are NOT proof of process-wide cold equivalence.
        return listOf(
            "schema=markflow-visual-scope-restore/v1",
            "global_settings_restored=true",
            "listener_disposed=true",
            "live_editor_negative_control=true",
            "fresh_editor_untagged=true",
            "settings_drift_negative_control=true",
            "window_bounds_readback=true",
            "expired_notifications=" + scope.expiredNotifications,
            "full_isolation_proven=false",
        ).joinToString("\n", postfix = "\n")
    }

    private val platformMarkdownTableInlayKey: Key<Boolean> by lazy {
        Class.forName(
            PLATFORM_MARKDOWN_TABLE_INLAY_PROVIDER_CLASS,
            true,
            NativeVisualAcceptanceE2EBridge::class.java.classLoader,
        )
        @Suppress("DEPRECATION", "UNCHECKED_CAST")
        val key = Key.findKeyByName(PLATFORM_MARKDOWN_TABLE_INLAY_KEY_NAME) as? Key<Boolean>
        requireNotNull(key) {
            "visual acceptance could not resolve bundled Markdown table-inlay suppression key"
        }
    }

    /**
     * Pins editor-global chrome before a Markdown editor is created.
     *
     * EditorMarkupModel snapshots the inspection-widget setting during construction, so changing
     * the setting only after opening the editor is too late to make the capture deterministic.
     * The bundled Markdown table action bars are platform-owned editor chrome, not MarkFlow table
     * presentation. Disable that provider in this isolated visual sandbox before editor creation so
     * its asynchronous HorizontalBarPresentation cannot become nondeterministic golden pixels.
     */
    fun prepareEditorChromeBeforeOpen() {
        ApplicationManager.getApplication().assertIsDispatchThread()
        EditorSettingsExternalizable.getInstance().isShowInspectionWidget = false
        if (!platformMarkdownTableInlayListenerInstalled) {
            val application = ApplicationManager.getApplication()
            val owner = visualScope?.listenerOwner ?: application
            EditorFactory.getInstance().addEditorFactoryListener(
                object : EditorFactoryListener {
                    override fun editorCreated(event: EditorFactoryEvent) {
                        event.editor.putUserData(platformMarkdownTableInlayKey, true)
                    }
                },
                owner,
            )
            platformMarkdownTableInlayListenerInstalled = true
        }
        check(!EditorSettingsExternalizable.getInstance().isShowInspectionWidget) {
            "visual acceptance failed to disable the inspection widget before editor creation"
        }
    }

    fun prepare(editor: Editor): String {
        ApplicationManager.getApplication().assertIsDispatchThread()
        check(editor.getUserData(platformMarkdownTableInlayKey) == true) {
            "visual acceptance failed to disable bundled Markdown table action inlays before editor creation"
        }

        val lafManager = LafManager.getInstance()
        lafManager.autodetect = false
        val lightTheme = requireNotNull(lafManager.defaultLightLaf) {
            "visual acceptance requires IntelliJ's bundled default light theme"
        }
        if (lafManager.currentUIThemeLookAndFeel.id != lightTheme.id) {
            lafManager.currentUIThemeLookAndFeel = lightTheme
            lafManager.updateUI()
        }

        val colors = EditorColorsManager.getInstance()
        val defaultScheme = requireNotNull(
            colors.getScheme(EditorColorsManager.getDefaultSchemeName())
        ) {
            "visual acceptance requires IntelliJ's bundled default editor scheme"
        }
        // getGlobalScheme() is non-null while setGlobalScheme(...) accepts nullable, so Kotlin
        // cannot expose this Java API as a mutable synthetic property despite the style inspection.
        @Suppress("UsePropertyAccessSyntax")
        colors.setGlobalScheme(defaultScheme)

        val project = requireNotNull(editor.project) {
            "visual acceptance editor must belong to a project"
        }
        val file = requireNotNull(FileDocumentManager.getInstance().getFile(editor.document)) {
            "visual acceptance editor must resolve to an authoritative Markdown file"
        }
        val manager = project.getService(FileEditorManager::class.java)
        val ownedFileEditor = manager.getEditors(file)
            .filterIsInstance<MarkFlowOwnedNativeFileEditor>()
            .singleOrNull { it.editor === editor }
            ?: error("visual acceptance requires the exact MarkFlow-owned native editor for " + file.name)
        check(manager.getSelectedEditor(file) === ownedFileEditor) {
            "visual acceptance requires the MarkFlow-owned provider to already be selected for " + file.name
        }
        EditorSettingsExternalizable.getInstance().isShowInspectionWidget = false

        val settings = MarkFlowSettingsService.getInstance()
        settings.updateFromUi(
            settings.state.copy(
                mermaidSizeMode = MermaidSizeMode.FIT_TO_VIEWPORT.name,
                mermaidZoomPercent = 100,
                themeSource = ThemeSource.LIGHT.name,
                fontFamily = "",
                baseFontSizePx = 16,
                mermaidErrorDisplay = MermaidErrorDisplay.INLINE_ERROR_BOX.name,
                katexDisplayDensity = KatexDisplayDensity.COMFORTABLE.name,
            )
        )

        val window = requireNotNull(SwingUtilities.getWindowAncestor(editor.component)) {
            "visual acceptance requires a showing IntelliJ editor window"
        }
        visualScope?.windows?.putIfAbsent(window, window.bounds)
        window.setBounds(0, 0, INITIAL_WINDOW_WIDTH, INITIAL_WINDOW_HEIGHT)
        window.validate()
        val screen = Toolkit.getDefaultToolkit().screenSize
        repeat(3) {
            val viewport = editor.scrollingModel.visibleArea
            if (viewport.width != TARGET_VIEWPORT_WIDTH || viewport.height != TARGET_VIEWPORT_HEIGHT) {
                val adjustedWidth = window.width + (TARGET_VIEWPORT_WIDTH - viewport.width)
                val adjustedHeight = window.height + (TARGET_VIEWPORT_HEIGHT - viewport.height)
                check(adjustedWidth in 1..screen.width && adjustedHeight in 1..screen.height) {
                    "visual acceptance cannot normalize the IDE window inside the pinned screen: " +
                        "requested=${adjustedWidth}x${adjustedHeight}, screen=${screen.width}x${screen.height}"
                }
                window.setBounds(0, 0, adjustedWidth, adjustedHeight)
                window.validate()
            }
        }
        val viewport = editor.scrollingModel.visibleArea
        check(viewport.width == TARGET_VIEWPORT_WIDTH && viewport.height == TARGET_VIEWPORT_HEIGHT) {
            "visual acceptance viewport normalization failed: " +
                "expected=${TARGET_VIEWPORT_WIDTH}x${TARGET_VIEWPORT_HEIGHT}, " +
                "actual=${viewport.width}x${viewport.height}"
        }
        val controller = requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)) {
            "production native MarkFlow controller is not attached"
        }
        val hasDerivedPresentation =
            (controller.derivedEvidenceSnapshot()?.derivedFragments ?: 0) > 0
        if (!hasDerivedPresentation) {
            // Window normalization changes the available editor width after native presentation
            // may already have been installed. Ordinary block/code/resource inlays
            // must be recomputed for the pinned viewport. Derived projections are deliberately
            // excluded: cancelling their just-started JCEF request and immediately reissuing it
            // created the #353 readiness race observed at mermaid-state.
            NativeMarkFlowProductionLifecycle.refreshOwned()
        }
        return environmentIdentity(editor)
    }

    /**
     * #353 diagnostic-only real-IDE A/B for existing, public Mermaid size modes.
     * Restrict changes to two controlled source-identical corpus fixtures.
     * Production's default FIT_TO_VIEWPORT remains untouched; never manipulate
     * a platform-owned folding region, synthetic PNG, or authoritative source.
     */
    fun setMermaidSizeModeForDifferential(editor: Editor, mode: String): String {
        ApplicationManager.getApplication().assertIsDispatchThread()
        require(mode == MermaidSizeMode.SHRINK_TO_FIT.name ||
            mode == MermaidSizeMode.FIT_TO_VIEWPORT.name ||
            mode == MermaidSizeMode.ACTUAL_SIZE_SCROLL.name) {
            "#352 sizing pilot permits only existing Mermaid size modes"
        }
        val filename = FileDocumentManager.getInstance().getFile(editor.document)?.name
        check(filename == "mermaid-flowchart-minimal.md" ||
            filename == "mermaid-gantt.md" ||
            filename == "mermaid-flowchart-large--block-01.md" ||
            filename == "mermaid-flowchart-large--block-02.md") {
            "#352 sizing pilot must not change unrelated native editors: " + filename
        }
        check(editor.contentComponent.isShowing) {
            "E11 native editor must remain visible during sizing pilot"
        }
        val source = editor.document.immutableCharSequence.toString()
        val stamp = editor.document.modificationStamp
        val settings = MarkFlowSettingsService.getInstance()
        settings.updateFromUi(settings.state.copy(mermaidSizeMode = mode))
        // updateFromUi synchronously notifies native presentation when the mode changes. If the
        // requested mode is already active, refreshing the same source/config again is redundant.
        check(settings.runtimeSettings().mermaidSizeMode == mode) {
            "E11 sizing mode was not applied to genuine runtime settings"
        }
        check(editor.document.modificationStamp == stamp &&
            editor.document.immutableCharSequence.toString() == source) {
            "E11 setting change unexpectedly mutated the authoritative Markdown"
        }
        return "mode=" + mode + ";document_stamp=" + stamp
    }

    /**
     * Restore the authoritative capture viewport after late presentation settles.
     *
     * Resource/raw-HTML presentation can introduce a vertical scrollbar after [prepare] returns,
     * shrinking the editor viewport. Re-pin the viewport without refreshing presentation or
     * changing source/settings so visual evidence remains comparable within one IDE process.
     */
    fun normalizeViewportForCapture(editor: Editor) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val window = requireNotNull(SwingUtilities.getWindowAncestor(editor.component)) {
            "visual acceptance requires a showing IntelliJ editor window"
        }
        visualScope?.windows?.putIfAbsent(window, window.bounds)
        val screen = Toolkit.getDefaultToolkit().screenSize
        repeat(3) {
            val viewport = editor.scrollingModel.visibleArea
            if (viewport.width != TARGET_VIEWPORT_WIDTH || viewport.height != TARGET_VIEWPORT_HEIGHT) {
                val adjustedWidth = window.width + (TARGET_VIEWPORT_WIDTH - viewport.width)
                val adjustedHeight = window.height + (TARGET_VIEWPORT_HEIGHT - viewport.height)
                check(adjustedWidth in 1..screen.width && adjustedHeight in 1..screen.height) {
                    "visual acceptance cannot normalize the IDE window inside the pinned screen: " +
                        "requested=${adjustedWidth}x${adjustedHeight}, screen=${screen.width}x${screen.height}"
                }
                window.setBounds(0, 0, adjustedWidth, adjustedHeight)
                window.validate()
            }
        }
        val viewport = editor.scrollingModel.visibleArea
        check(viewport.width == TARGET_VIEWPORT_WIDTH && viewport.height == TARGET_VIEWPORT_HEIGHT) {
            "visual acceptance post-convergence viewport normalization failed: " +
                "expected=${TARGET_VIEWPORT_WIDTH}x${TARGET_VIEWPORT_HEIGHT}, " +
                "actual=${viewport.width}x${viewport.height}"
        }
    }

    /**
     * Removes IntelliJ-owned chrome from the screen-capture surface.
     *
     * Notification balloons and inspection/traffic-light status are IDE state, not part of the
     * native Markdown presentation contract. Normalize them immediately before every capture so
     * unrelated plugin lifecycle and code-analysis timing cannot become golden pixels.
     */
    fun normalizeEditorChromeForCapture(editor: Editor): Int {
        ApplicationManager.getApplication().assertIsDispatchThread()

        val project = requireNotNull(editor.project) {
            "visual acceptance editor must belong to a project"
        }
        EditorSettingsExternalizable.getInstance().isShowInspectionWidget = false
        val markupModel = editor.markupModel as? EditorMarkupModel
            ?: error("visual acceptance requires EditorMarkupModel")
        markupModel.setErrorStripeRenderer(null)
        markupModel.setErrorStripeVisible(false)
        val editorEx = editor as? EditorEx
            ?: error("visual acceptance requires EditorEx")
        val scrollPane = editorEx.scrollPane as? JBScrollPane
            ?: error("visual acceptance requires JBScrollPane")
        scrollPane.setStatusComponent(null)
        scrollPane.revalidate()
        scrollPane.repaint()

        val manager = NotificationsManager.getNotificationsManager()
        val notifications = linkedSetOf<Notification>()
        notifications.addAll(manager.getNotificationsOfType(Notification::class.java, project))
        notifications.addAll(manager.getNotificationsOfType(Notification::class.java, null))
        visualScope?.let { it.expiredNotifications += notifications.count { notification -> !notification.isExpired } }
        notifications.forEach { it.expire() }

        val unexpired = notifications.count { !it.isExpired }
        check(unexpired == 0) {
            "visual acceptance failed to expire $unexpired IDE notifications before capture"
        }
        check(!EditorSettingsExternalizable.getInstance().isShowInspectionWidget) {
            "visual acceptance inspection widget normalization did not stick"
        }
        check(markupModel.errorStripeRenderer == null) {
            "visual acceptance error-stripe renderer normalization did not stick"
        }
        check(!markupModel.isErrorStripeVisible) {
            "visual acceptance error-stripe visibility normalization did not stick"
        }
        check(scrollPane.statusComponent == null) {
            "visual acceptance status-component normalization did not stick"
        }
        check(editor.getUserData(platformMarkdownTableInlayKey) == true) {
            "visual acceptance bundled Markdown table-inlay suppression did not stick"
        }
        return notifications.size
    }

    fun environmentIdentity(editor: Editor): String {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val component = editor.contentComponent
        val graphics = requireNotNull(component.graphicsConfiguration) {
            "visual acceptance editor has no graphics configuration"
        }
        val transform = graphics.defaultTransform
        val screen = Toolkit.getDefaultToolkit().screenSize
        val lookAndFeel = requireNotNull(UIManager.getLookAndFeel())
        val uiTheme = LafManager.getInstance().currentUIThemeLookAndFeel
        val scheme = EditorColorsManager.getInstance().globalScheme
        val runtime = MarkFlowSettingsService.getInstance().runtimeSettings()
        val window = requireNotNull(SwingUtilities.getWindowAncestor(component))

        return listOf(
            "visual_contract=v2",
            "window=${window.width}x${window.height}",
            "viewport=${editor.scrollingModel.visibleArea.width}x${editor.scrollingModel.visibleArea.height}",
            "screen=${screen.width}x${screen.height}",
            "scale_x=${format(transform.scaleX)}",
            "scale_y=${format(transform.scaleY)}",
            "laf_name=${lookAndFeel.name}",
            "laf_class=${lookAndFeel.javaClass.name}",
            "laf_theme_id=${uiTheme.id}",
            "laf_theme_name=${uiTheme.name}",
            "laf_theme_dark=${uiTheme.isDark}",
            "editor_scheme=${scheme.name}",
            "editor_font_family=${component.font.family}",
            "editor_font_name=${component.font.name}",
            "editor_font_size=${component.font.size}",
            "inspection_widget=${EditorSettingsExternalizable.getInstance().isShowInspectionWidget}",
            "error_stripe_renderer=${(editor.markupModel as? EditorMarkupModel)?.errorStripeRenderer != null}",
            "error_stripe_visible=${(editor.markupModel as? EditorMarkupModel)?.isErrorStripeVisible == true}",
            "status_component=${((editor as? EditorEx)?.scrollPane as? JBScrollPane)?.statusComponent != null}",
            "platform_markdown_table_inlays=${editor.getUserData(platformMarkdownTableInlayKey) != true}",
            "markflow_theme=${runtime.themeSource}",
            "markflow_font=${runtime.fontFamily.ifBlank { "<IDE_DEFAULT>" }}",
            "markflow_base_font_size=${runtime.baseFontSizePx}",
            "mermaid_size=${runtime.mermaidSizeMode}",
            "mermaid_zoom=${runtime.mermaidZoomPercent}",
            "katex_density=${runtime.katexDisplayDensity}",
        ).let(::strictVisualEnvironmentIdentity)
    }

    fun contentScreenX(editor: Editor): Int =
        editor.contentComponent.locationOnScreen.x + editor.scrollingModel.visibleArea.x

    fun contentScreenY(editor: Editor): Int =
        editor.contentComponent.locationOnScreen.y + editor.scrollingModel.visibleArea.y

    fun contentWidth(editor: Editor): Int = editor.scrollingModel.visibleArea.width

    fun contentHeight(editor: Editor): Int = editor.scrollingModel.visibleArea.height

    fun structureGeometryEvidence(editor: Editor): String {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val controller = requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)) {
            "production native MarkFlow controller is not attached"
        }
        return controller.visualStructureListGeometryEvidence()
    }

    fun visualEvidence(editor: Editor): String {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val controller = requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)) {
            "production native MarkFlow controller is not attached"
        }
        val ordinary = controller.evidenceSnapshot()
        val table = controller.tableEvidenceSnapshot()
        val host = controller.hostResourceEvidenceSnapshot()
        val derived = controller.derivedEvidenceSnapshot()
        val rawHtml = controller.rawHtmlEvidenceSnapshot()
        val linkSemantic = linkSemanticEvidence(editor, controller)
        val platformFenceBackground = platformFenceBackgroundEvidence(editor, controller)

        return listOf(
            "headingModels=${ordinary.headingModels}",
            "headingInlays=${ordinary.headingInlays}",
            "headingFolds=${ordinary.headingFolds}",
            "inlineHighlighters=${ordinary.inlineOwnedHighlighters}",
            "linkModels=${linkSemantic.models}",
            "linkContentRanges=${linkSemantic.contentRanges}",
            "linkSemanticHighlighters=${linkSemantic.highlighters}",
            "linkDeterministicLayers=${linkSemantic.deterministicLayers}",
            "linkExactRangeTargets=${linkSemantic.exactRangeTargets}",
            "linkMaintainedAttributes=${linkSemantic.maintainedAttributes}",
            "linkSemanticReady=${linkSemantic.ready}",
            "blockquoteInlays=${ordinary.blockQuoteInlays}",
            "fencedInlays=${ordinary.fencedCodeInlays}",
            "indentedInlays=${ordinary.indentedCodeInlays}",
            "platformFenceBackgroundModels=${platformFenceBackground.models}",
            "platformFenceBackgroundHighlighters=${platformFenceBackground.highlighters}",
            "platformFenceBackgroundAdditionalSyntaxLayers=${platformFenceBackground.additionalSyntaxLayers}",
            "platformFenceBackgroundExactRangeTargets=${platformFenceBackground.exactRangeTargets}",
            "platformFenceBackgroundCustomRenderers=${platformFenceBackground.customRenderers}",
            "platformFenceBackgroundIntersectingModels=${platformFenceBackground.intersectingModels}",
            "platformFenceModelStartOffset=${platformFenceBackground.modelStartOffset}",
            "platformFenceModelEndOffset=${platformFenceBackground.modelEndOffset}",
            "platformFenceHighlighterStartOffset=${platformFenceBackground.highlighterStartOffset}",
            "platformFenceHighlighterEndOffset=${platformFenceBackground.highlighterEndOffset}",
            "platformFenceBackgroundReady=${platformFenceBackground.ready}",
            "listModels=${ordinary.listModels}",
            "listInlays=${ordinary.listInlays}",
            "taskRows=${ordinary.taskRows}",
            "tableInlays=${table.ownedInlays}",
            "localImages=${host?.localImages ?: 0}",
            "decodedImages=${host?.decodedImages ?: 0}",
            "imageInlays=${host?.ownedImageInlays ?: 0}",
            "imagePending=${host?.pendingImageLoads ?: 0}",
            "derivedFragments=${derived?.derivedFragments ?: 0}",
            "derivedPending=${derived?.pendingRequests ?: 0}",
            "derivedDecoded=${derived?.decodedArtifacts ?: 0}",
            "derivedInlays=${derived?.ownedInlays ?: 0}",
            "rawFragments=${rawHtml?.fragments ?: 0}",
            "rawPending=${rawHtml?.pendingRequests ?: 0}",
            "rawDecoded=${rawHtml?.decodedArtifacts ?: 0}",
            "rawInlays=${rawHtml?.ownedInlays ?: 0}",
            "rawBlocked=${rawHtml?.blockedPreviews ?: 0}",
        ).joinToString(separator = ";")
    }

    private data class VisualLinkSemanticEvidence(
        val models: Int,
        val contentRanges: Int,
        val highlighters: Int,
        val deterministicLayers: Int,
        val exactRangeTargets: Int,
        val maintainedAttributes: Int,
        val ready: Int,
    )

    private fun linkSemanticEvidence(
        editor: Editor,
        controller: NativePresentationController,
    ): VisualLinkSemanticEvidence {
        val links = controller.currentPlan
            ?.projections
            ?.filter { it.kind == NativeProjectionKind.LINK }
            .orEmpty()
        val contentRanges = links.mapNotNull { it.contentRanges.singleOrNull() }
        val expectedAttributes =
            editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR)
        val candidates = contentRanges.flatMap { range ->
            editor.markupModel.allHighlighters.filter { highlighter ->
                highlighter.isValid &&
                    highlighter.startOffset == range.startOffset &&
                    highlighter.endOffset == range.endOffset &&
                    highlighter.textAttributesKey == EditorColors.REFERENCE_HYPERLINK_COLOR
            }
        }
        val uniqueCoverage = contentRanges.all { range ->
            candidates.count { highlighter ->
                highlighter.startOffset == range.startOffset &&
                    highlighter.endOffset == range.endOffset
            } == 1
        }
        val layerMatches = candidates.count { it.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 1 }
        val targetMatches = candidates.count { it.targetArea == HighlighterTargetArea.EXACT_RANGE }
        val attributeMatches = if (expectedAttributes == null) {
            0
        } else {
            candidates.count { highlighter ->
                highlighter.getTextAttributes(editor.colorsScheme)?.let { actual ->
                    actual.foregroundColor == expectedAttributes.foregroundColor &&
                        actual.effectColor == expectedAttributes.effectColor &&
                        actual.effectType == expectedAttributes.effectType
                } == true
            }
        }
        val ready = links.isNotEmpty() &&
            links.size == contentRanges.size &&
            candidates.size == contentRanges.size &&
            uniqueCoverage &&
            layerMatches == contentRanges.size &&
            targetMatches == contentRanges.size &&
            attributeMatches == contentRanges.size

        return VisualLinkSemanticEvidence(
            models = links.size,
            contentRanges = contentRanges.size,
            highlighters = candidates.size,
            deterministicLayers = layerMatches,
            exactRangeTargets = targetMatches,
            maintainedAttributes = attributeMatches,
            ready = if (ready) 1 else 0,
        )
    }

    private data class VisualPlatformFenceBackgroundEvidence(
        val models: Int,
        val highlighters: Int,
        val additionalSyntaxLayers: Int,
        val exactRangeTargets: Int,
        val customRenderers: Int,
        val intersectingModels: Int,
        val modelStartOffset: Int,
        val modelEndOffset: Int,
        val highlighterStartOffset: Int,
        val highlighterEndOffset: Int,
        val ready: Int,
    )

    private fun platformFenceBackgroundEvidence(
        editor: Editor,
        controller: NativePresentationController,
    ): VisualPlatformFenceBackgroundEvidence {
        val fences = controller.currentPlan
            ?.projections
            ?.filter { it.kind == NativeProjectionKind.CODE_FENCE }
            .orEmpty()
        val candidates = editor.markupModel.allHighlighters.filter { highlighter ->
            highlighter.isValid &&
                highlighter.textAttributesKey?.externalName == PLATFORM_MARKDOWN_CODE_FENCE_BACKGROUND_KEY_NAME
        }
        val layerMatches = candidates.count { it.layer == HighlighterLayer.ADDITIONAL_SYNTAX }
        val targetMatches = candidates.count { it.targetArea == HighlighterTargetArea.EXACT_RANGE }
        val rendererMatches = candidates.count { it.customRenderer != null }
        val semanticCandidates = candidates.filter { highlighter ->
            highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX &&
                highlighter.targetArea == HighlighterTargetArea.EXACT_RANGE &&
                highlighter.customRenderer != null
        }
        val intersectingModels = fences.count { fence ->
            semanticCandidates.any { highlighter ->
                fence.sourceRange.intersects(highlighter.startOffset, highlighter.endOffset)
            }
        }
        val firstFence = fences.firstOrNull()?.sourceRange
        val firstHighlighter = semanticCandidates.firstOrNull()
        val ready = fences.isNotEmpty() &&
            intersectingModels == fences.size &&
            semanticCandidates.size >= fences.size

        return VisualPlatformFenceBackgroundEvidence(
            models = fences.size,
            highlighters = candidates.size,
            additionalSyntaxLayers = layerMatches,
            exactRangeTargets = targetMatches,
            customRenderers = rendererMatches,
            intersectingModels = intersectingModels,
            modelStartOffset = firstFence?.startOffset ?: -1,
            modelEndOffset = firstFence?.endOffset ?: -1,
            highlighterStartOffset = firstHighlighter?.startOffset ?: -1,
            highlighterEndOffset = firstHighlighter?.endOffset ?: -1,
            ready = if (ready) 1 else 0,
        )
    }

    private fun format(value: Double): String = String.format(Locale.ROOT, "%.3f", value)
}

/**
 * #529 strict visual identity excludes outer IDE frame geometry.
 *
 * The harness adjusts the top-level window only to reach the authoritative 1200x760 editor
 * viewport, so different frame/chrome heights must not invalidate an otherwise identical capture.
 */
internal fun strictVisualEnvironmentIdentity(entries: List<String>): String =
    entries
        .asSequence()
        .filterNot { it.startsWith("window=") }
        .joinToString(separator = "\n", postfix = "\n")
