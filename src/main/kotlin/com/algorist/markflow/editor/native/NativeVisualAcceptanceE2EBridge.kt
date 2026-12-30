package com.algorist.markflow.editor.native

import com.intellij.notification.Notification
import com.intellij.notification.NotificationsManager
import com.algorist.markflow.settings.MarkFlowSettingsService
import com.algorist.markflow.settings.state.KatexDisplayDensity
import com.algorist.markflow.settings.state.MermaidErrorDisplay
import com.algorist.markflow.settings.state.MermaidSizeMode
import com.algorist.markflow.settings.state.ThemeSource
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
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Key
import com.intellij.ui.components.JBScrollPane
import java.awt.Toolkit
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
    private const val PLATFORM_MARKDOWN_BLOCK_QUOTE_KEY_NAME = "MARKDOWN_BLOCK_QUOTE"
    private const val PLATFORM_MARKDOWN_CODE_SPAN_KEY_NAME = "MARKDOWN_CODE_SPAN"
    private const val PLATFORM_MARKDOWN_EXPLICIT_LINK_KEY_NAME = "MARKDOWN_EXPLICIT_LINK"
    private var platformMarkdownTableInlayListenerInstalled = false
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
            EditorFactory.getInstance().addEditorFactoryListener(
                object : EditorFactoryListener {
                    override fun editorCreated(event: EditorFactoryEvent) {
                        event.editor.putUserData(platformMarkdownTableInlayKey, true)
                    }
                },
                application,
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

    fun displayMathRasterEvidence(editor: Editor): String {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val displayMath = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
            .single { (it.renderer as? NativeRasterInlayRenderer)?.projection?.kind ==
                NativeDerivedProjectionKind.KATEX_DISPLAY }
        val renderer = displayMath.renderer as NativeRasterInlayRenderer
        val bounds = requireNotNull(displayMath.bounds)
        val painted = requireNotNull(renderer.lastPaintedRasterBounds()) {
            "Display math inlay was not painted before visual evidence capture"
        }
        val expected = renderer.rasterDrawBounds(bounds)
        check(painted == expected) {
            "Display math painted rectangle drifted from layout bounds: painted=$painted expected=$expected slot=$bounds"
        }
        check(bounds.contains(painted) && painted.width < bounds.width) {
            "Display math must paint a tight raster inside its full-width slot: raster=$painted slot=$bounds"
        }
        check(kotlin.math.abs((painted.x - bounds.x) * 2 + painted.width - bounds.width) <= 1) {
            "Display math raster is not centered in its slot: raster=$painted slot=$bounds"
        }
        check(painted.width == renderer.decodedRasterWidth &&
            painted.height == renderer.decodedRasterHeight) {
            "The fixture's display math must fit at its decoded raster size"
        }
        return "display_math_raster=$painted\ndisplay_math_slot=$bounds\n"
    }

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
        val platformTypography = platformTypographyHighlightingEvidence(editor, controller)
        val platformFenceBackground = platformFenceBackgroundEvidence(editor, controller)
        val platformQuoteBackground = platformQuoteBackgroundEvidence(editor, controller)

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
            "platformCodeSpanModels=${platformTypography.inlineCodeModels}",
            "platformCodeSpanCovered=${platformTypography.inlineCodeCovered}",
            "platformExplicitLinkModels=${platformTypography.explicitLinkModels}",
            "platformExplicitLinkCovered=${platformTypography.explicitLinkCovered}",
            "platformTypographyHighlightingReady=${platformTypography.ready}",
            "blockquoteInlays=${ordinary.blockQuoteInlays}",
            "platformQuoteBackgroundModels=${platformQuoteBackground.models}",
            "platformQuoteBackgroundModelStartOffset=${platformQuoteBackground.modelStartOffset}",
            "platformQuoteBackgroundModelEndOffset=${platformQuoteBackground.modelEndOffset}",
            "platformQuoteBackgroundExactBody=${platformQuoteBackground.exactBody}",
            "platformQuoteBackgroundExactLineBreak=${platformQuoteBackground.exactLineBreak}",
            "platformQuoteBackgroundReady=${platformQuoteBackground.ready}",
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

    internal fun platformTypographyHighlightingEvidence(
        editor: Editor,
        controller: NativePresentationController,
    ): VisualPlatformTypographyHighlightingEvidence {
        val source = editor.document.immutableCharSequence.toString()
        val plan = controller.currentPlan?.takeIf { it.identity.source == source }
        val inlineCodes = plan?.projections
            ?.filter { it.kind == NativeProjectionKind.INLINE_CODE }
            .orEmpty()
        val links = plan?.projections
            ?.filter { it.kind == NativeProjectionKind.LINK }
            .orEmpty()
        val codeSpanRanges = mutableListOf<ProjectionRange>()
        val explicitLinkRanges = mutableListOf<ProjectionRange>()
        if (inlineCodes.isNotEmpty() || links.isNotEmpty()) {
            // IDEA 263 MarkdownHighlightingAnnotator asynchronously paints MARKDOWN_CODE_SPAN
            // (#080808 on #F4F7F9) and MARKDOWN_EXPLICIT_LINK (inherited bold weight under
            // MarkFlow's layer+1 link overlay). Observe existing document markup only; never
            // mutate source, markup, or presentation.
            DocumentMarkupModel.forDocument(editor.document, editor.project, false)
                ?.allHighlighters.orEmpty()
                .forEach { highlighter ->
                    if (!highlighter.isValid ||
                        highlighter.layer != HighlighterLayer.ADDITIONAL_SYNTAX ||
                        highlighter.targetArea != HighlighterTargetArea.EXACT_RANGE ||
                        highlighter.startOffset < 0 ||
                        highlighter.endOffset <= highlighter.startOffset ||
                        highlighter.endOffset > source.length
                    ) {
                        return@forEach
                    }
                    val key = highlighter.textAttributesKey ?: return@forEach
                    val expected = editor.colorsScheme.getAttributes(key) ?: return@forEach
                    val actual = highlighter.getTextAttributes(editor.colorsScheme) ?: return@forEach
                    when (key.externalName) {
                        PLATFORM_MARKDOWN_CODE_SPAN_KEY_NAME -> {
                            if (expected.backgroundColor != null &&
                                expected.foregroundColor != null &&
                                actual.backgroundColor == expected.backgroundColor &&
                                actual.foregroundColor == expected.foregroundColor
                            ) {
                                codeSpanRanges += ProjectionRange(highlighter.startOffset, highlighter.endOffset)
                            }
                        }
                        PLATFORM_MARKDOWN_EXPLICIT_LINK_KEY_NAME -> {
                            if (actual.fontType == expected.fontType) {
                                explicitLinkRanges += ProjectionRange(highlighter.startOffset, highlighter.endOffset)
                            }
                        }
                    }
                }
        }
        return visualPlatformTypographyHighlightingReadiness(
            source = source,
            inlineCodes = inlineCodes,
            links = links,
            codeSpanRanges = codeSpanRanges,
            explicitLinkRanges = explicitLinkRanges,
        )
    }

    private fun platformQuoteBackgroundEvidence(
        editor: Editor,
        controller: NativePresentationController,
    ): VisualPlatformBlockQuoteEvidence {
        val source = editor.document.immutableCharSequence.toString()
        val plan = controller.currentPlan
        val quotes = plan
            ?.takeIf { it.identity.source == source }
            ?.projections
            ?.filter { it.kind == NativeProjectionKind.BLOCK_QUOTE }
            ?.map { it.sourceRange }
            .orEmpty()
        // IDEA 263 MarkdownHighlightingAnnotator asynchronously paints both the
        // quote body and its trailing LF. That one-character annotation is what
        // extends the native quote background across the folded line. Reading
        // only editor-owned inlays cannot prove the platform daemon has arrived.
        // Observe the existing document markup; do not create or refresh it.
        val semanticRanges = if (quotes.size == 1) {
            DocumentMarkupModel.forDocument(editor.document, editor.project, false)
                ?.allHighlighters.orEmpty()
                .mapNotNull { highlighter ->
                    val key = highlighter.textAttributesKey
                    val background = key?.let { editor.colorsScheme.getAttributes(it)?.backgroundColor }
                    if (highlighter.isValid &&
                        key?.externalName == PLATFORM_MARKDOWN_BLOCK_QUOTE_KEY_NAME &&
                        highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX &&
                        highlighter.targetArea == HighlighterTargetArea.EXACT_RANGE &&
                        background != null &&
                        highlighter.getTextAttributes(editor.colorsScheme)?.backgroundColor == background &&
                        highlighter.startOffset >= 0 && highlighter.endOffset > highlighter.startOffset &&
                        highlighter.endOffset <= source.length
                    ) {
                        ProjectionRange(highlighter.startOffset, highlighter.endOffset)
                    } else null
                }
        } else emptyList()
        return visualPlatformBlockQuoteReadiness(source, quotes, semanticRanges)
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

/** Readiness for platform Markdown inline-code and explicit-link highlighting in typography. */
internal data class VisualPlatformTypographyHighlightingEvidence(
    val inlineCodeModels: Int,
    val inlineCodeCovered: Int,
    val explicitLinkModels: Int,
    val explicitLinkCovered: Int,
    val ready: Int,
)

internal fun inlineCodeVisibleContentRange(
    projection: NativeProjection,
    source: String,
): ProjectionRange? {
    if (projection.kind != NativeProjectionKind.INLINE_CODE) return null
    if (!projection.sourceRange.isInside(source)) return null
    if (projection.syntaxRanges.size != 2) return null
    val open = projection.syntaxRanges[0]
    val close = projection.syntaxRanges[1]
    if (open.startOffset != projection.sourceRange.startOffset) return null
    if (close.endOffset != projection.sourceRange.endOffset) return null
    if (open.endOffset >= close.startOffset) return null
    return ProjectionRange(open.endOffset, close.startOffset)
}

private fun isContiguouslyCoveredWithin(
    target: ProjectionRange,
    ranges: List<ProjectionRange>,
): Boolean {
    val contained = ranges
        .filter { it.startOffset >= target.startOffset && it.endOffset <= target.endOffset }
        .sortedWith(compareBy<ProjectionRange> { it.startOffset }.thenBy { it.endOffset })
    var cursor = target.startOffset
    for (range in contained) {
        if (range.startOffset > cursor) return false
        cursor = maxOf(cursor, range.endOffset)
    }
    return cursor == target.endOffset
}

internal fun visualPlatformTypographyHighlightingReadiness(
    source: String,
    inlineCodes: List<NativeProjection>,
    links: List<NativeProjection>,
    codeSpanRanges: List<ProjectionRange>,
    explicitLinkRanges: List<ProjectionRange>,
): VisualPlatformTypographyHighlightingEvidence {
    val inlineCodeContentRanges = inlineCodes.mapNotNull { inlineCodeVisibleContentRange(it, source) }
    val linkContentRanges = links.mapNotNull { it.contentRanges.singleOrNull()?.takeIf { r -> r.isInside(source) } }
    val inlineCodeCovered = inlineCodeContentRanges.count { isContiguouslyCoveredWithin(it, codeSpanRanges) }
    val explicitLinkCovered = linkContentRanges.count { isContiguouslyCoveredWithin(it, explicitLinkRanges) }
    val ready = inlineCodes.isNotEmpty() &&
        inlineCodeContentRanges.size == inlineCodes.size &&
        inlineCodeCovered == inlineCodes.size &&
        links.isNotEmpty() &&
        linkContentRanges.size == links.size &&
        explicitLinkCovered == links.size
    return VisualPlatformTypographyHighlightingEvidence(
        inlineCodeModels = inlineCodes.size,
        inlineCodeCovered = inlineCodeCovered,
        explicitLinkModels = links.size,
        explicitLinkCovered = explicitLinkCovered,
        ready = if (ready) 1 else 0,
    )
}

/** Readiness for the single-line blockquote in the structure visual fixture. */
internal data class VisualPlatformBlockQuoteEvidence(
    val models: Int,
    val modelStartOffset: Int,
    val modelEndOffset: Int,
    val exactBody: Int,
    val exactLineBreak: Int,
    val ready: Int,
)

internal fun visualPlatformBlockQuoteReadiness(
    source: String,
    quotes: List<ProjectionRange>,
    semanticRanges: List<ProjectionRange>,
): VisualPlatformBlockQuoteEvidence {
    val quote = quotes.singleOrNull()
    val valid = quote != null &&
        quote.endOffset < source.length &&
        source[quote.startOffset] == '>' &&
        source[quote.endOffset] == '\n' &&
        '\n' !in source.substring(quote.startOffset, quote.endOffset)
    val body = if (valid) semanticRanges.count { it == quote } else 0
    val lineBreak = if (valid) {
        val end = checkNotNull(quote).endOffset
        semanticRanges.count { it.startOffset == end && it.endOffset == end + 1 }
    } else 0
    return VisualPlatformBlockQuoteEvidence(
        models = quotes.size,
        modelStartOffset = quote?.startOffset ?: -1,
        modelEndOffset = quote?.endOffset ?: -1,
        exactBody = body,
        exactLineBreak = lineBreak,
        ready = if (valid && body == 1 && lineBreak == 1) 1 else 0,
    )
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
