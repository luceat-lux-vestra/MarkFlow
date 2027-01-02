package com.algorist.markflow.editor.native

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.markup.TextAttributes
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.util.LinkedHashMap
import kotlin.math.max

internal data class NativeFencedCodeModel(
    val sourceRange: ProjectionRange,
    val contentRange: ProjectionRange,
    val syntaxRanges: List<ProjectionRange>,
    val marker: Char,
    val fenceLength: Int,
    val info: String,
    val code: String,
)

internal enum class NativeFencedCodeDisposition {
    ORDINARY_RICH,
    MERMAID_DERIVED,
    EXACT_SOURCE,
}

internal data class NativeFencedCodeOwnership(
    val sourceRange: ProjectionRange,
    val disposition: NativeFencedCodeDisposition,
    val model: NativeFencedCodeModel?,
)

internal data class NativeFencedCodePresentationEvidence(
    val models: Int,
    val ownedInlays: Int,
    val ownedFolds: Int,
    val fullyConcealed: Int,
    val infos: List<String>,
    val accessibilityFallbacks: Long,
    val mouseReveals: Long,
)

/**
 * Conservative parser-bounded ordinary fenced-code model for #324.
 *
 * Mermaid fences stay owned by the derived renderer. Unsupported, incomplete, ambiguous, empty,
 * or excessively large fences stay exact source rather than being reconstructed heuristically.
 */
internal object NativeFencedCodeProjectionPlanner {
    private const val MAX_SOURCE_CHARS = 72 * 1024
    private const val MAX_FENCE_CHARS = 256
    private const val MAX_INFO_CHARS = 1024
    private const val MAX_CODE_CHARS = 64 * 1024
    private const val MAX_CODE_LINES = 200

    fun plan(basePlan: NativeProjectionPlan): List<NativeFencedCodeModel> =
        dispositions(basePlan).mapNotNull(NativeFencedCodeOwnership::model)

    fun sourceRanges(basePlan: NativeProjectionPlan): List<ProjectionRange> =
        dispositions(basePlan).map(NativeFencedCodeOwnership::sourceRange)

    fun dispositions(basePlan: NativeProjectionPlan): List<NativeFencedCodeOwnership> {
        if (basePlan.status != ProjectionPlanStatus.READY) return emptyList()
        val source = basePlan.identity.source
        return basePlan.projections
            .asSequence()
            .filter { projection -> projection.kind == NativeProjectionKind.CODE_FENCE }
            .map { projection ->
                val model = modelFor(projection, source)
                when {
                    model != null -> NativeFencedCodeOwnership(
                        sourceRange = projection.sourceRange,
                        disposition = NativeFencedCodeDisposition.ORDINARY_RICH,
                        model = model,
                    )
                    NativeDerivedProjectionPlanner.isMermaidFence(source, projection.sourceRange) ->
                        NativeFencedCodeOwnership(
                            sourceRange = projection.sourceRange,
                            disposition = NativeFencedCodeDisposition.MERMAID_DERIVED,
                            model = null,
                        )
                    else -> NativeFencedCodeOwnership(
                        sourceRange = projection.sourceRange,
                        disposition = NativeFencedCodeDisposition.EXACT_SOURCE,
                        model = null,
                    )
                }
            }
            .toList()
    }

    private fun modelFor(
        projection: NativeProjection,
        source: String,
    ): NativeFencedCodeModel? {
        val sourceRange = projection.sourceRange
        if (!sourceRange.isInside(source)) return null
        if (sourceRange.endOffset - sourceRange.startOffset > MAX_SOURCE_CHARS) return null
        val syntax = projection.syntaxRanges.sortedBy(ProjectionRange::startOffset)
        if (syntax.size != 2) return null
        val opening = syntax[0]
        val closing = syntax[1]
        if (!opening.isInside(source) || !closing.isInside(source)) return null
        if (opening.startOffset != sourceRange.startOffset) return null
        if (opening.endOffset >= closing.startOffset) return null

        val openingLength = opening.endOffset - opening.startOffset
        val closingLength = closing.endOffset - closing.startOffset
        if (openingLength !in 3..MAX_FENCE_CHARS) return null
        if (closingLength !in openingLength..MAX_FENCE_CHARS) return null
        val openingMarker = source.substring(opening.startOffset, opening.endOffset)
        val closingMarker = source.substring(closing.startOffset, closing.endOffset)
        val marker = openingMarker.first()
        if (marker != '\u0060' && marker != '~') return null
        if (openingMarker.any { it != marker } || closingMarker.any { it != marker }) return null

        val openingLineEnd = source.indexOf('\n', opening.endOffset)
            .takeIf { it >= opening.endOffset && it < closing.startOffset }
            ?: return null
        val rawInfo = source.substring(opening.endOffset, openingLineEnd)
        if (rawInfo.length > MAX_INFO_CHARS) return null
        val info = rawInfo.trim(' ', '\t', '\r')
        if (marker == '\u0060' && info.indexOf('\u0060') >= 0) return null
        if (info.equals("mermaid", ignoreCase = true)) return null

        val closingLineStart = source.lastIndexOf('\n', closing.startOffset - 1)
            .let { if (it < 0) sourceRange.startOffset else it + 1 }
        if (closingLineStart <= openingLineEnd) return null
        if (source.substring(closingLineStart, closing.startOffset).any { it != ' ' && it != '\t' }) return null

        val contentStart = openingLineEnd + 1
        val contentEnd = closingLineStart
        if (contentEnd <= contentStart) return null
        val contentRange = ProjectionRange(contentStart, contentEnd)
        if (!contentRange.isInside(source)) return null
        val code = source.substring(contentStart, contentEnd)
        if (code.isBlank() || code.length > MAX_CODE_CHARS) return null
        if (code.count { it == '\n' } + 1 > MAX_CODE_LINES) return null

        return NativeFencedCodeModel(
            sourceRange = sourceRange,
            contentRange = contentRange,
            syntaxRanges = syntax,
            marker = marker,
            fenceLength = openingMarker.length,
            info = info,
            code = code,
        )
    }
}

/**
 * Per-editor, source-neutral native block presentation for supported ordinary fenced code.
 *
 * Inactive fences are represented by a block inlay while exact source is concealed with
 * MarkFlow-owned folds. Caret/selection activity and direct inlay clicks remove that presentation
 * and expose the authoritative Document bytes. This owner never writes Markdown.
 */
internal class NativeFencedCodePresentationController(
    private val editor: Editor,
    private val postMouseActivityReconciliation: () -> Unit = {},
) : Disposable {
    private var currentPlanIdentity: ProjectionSourceIdentity? = null
    private var currentModels = emptyList<NativeFencedCodeModel>()
    private val owned = LinkedHashMap<FenceKey, OwnedFencePresentation>()
    private val presentationBatch = NativePresentationBatch(editor)
    private val activityTracker = NativeRangeActivityTracker<FenceKey, NativeFencedCodeModel>(
        keyOf = FenceKey::of,
        rangeOf = NativeFencedCodeModel::sourceRange,
    )
    private var accessibilityFallbacks = 0L
    private var mouseReveals = 0L
    private var disposed = false
    private var lastVisibleAreaWidth = editor.scrollingModel.visibleArea.width

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val visibleWidth = event.newRectangle.width
            if (visibleWidth == lastVisibleAreaWidth) return
            lastVisibleAreaWidth = visibleWidth
            owned.values.forEach { presentation ->
                if (presentation.inlay.isValid) presentation.inlay.update()
            }
        }
    }

    private val mouseListener = object : EditorMouseListener {
        override fun mouseClicked(event: EditorMouseEvent) {
            handleMouseReveal(event)
        }
    }

    init {
        ApplicationManager.getApplication().assertIsDispatchThread()
        editor.addEditorMouseListener(mouseListener)
        editor.scrollingModel.addVisibleAreaListener(visibleAreaListener)
    }

    fun applyPlan(plan: NativeProjectionPlan, richPresentationEnabled: Boolean) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        val nextModels = NativeFencedCodeProjectionPlanner.plan(plan)
        presentationBatch.run {
            clearOwned()
            currentPlanIdentity = plan.identity
            currentModels = nextModels
            val caretActivity = CaretActivitySnapshot.capture(editor)
            if (plan.status != ProjectionPlanStatus.READY || currentModels.isEmpty()) {
                activityTracker.clear()
                return@run
            }
            val activeKeys = activityTracker.reset(currentModels, caretActivity, richPresentationEnabled)
            if (!richPresentationEnabled) {
                accessibilityFallbacks += currentModels.size
                return@run
            }
            currentModels.forEach { model ->
                if (FenceKey.of(model) !in activeKeys) installIfCurrent(plan.identity, model)
            }
        }
    }

    fun refreshActivity(
        plan: NativeProjectionPlan,
        richPresentationEnabled: Boolean,
        caretActivity: CaretActivitySnapshot = CaretActivitySnapshot.capture(editor),
    ) {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (plan.identity != currentPlanIdentity || !matchesCurrentIdentity(plan.identity)) return
        val delta = activityTracker.computeDelta(caretActivity, richPresentationEnabled, hasOwned = owned.isNotEmpty())
            ?: return
        presentationBatch.run {
            when (delta) {
                NativeRangeActivityTracker.Delta.DisableRich -> clearOwned()
                is NativeRangeActivityTracker.Delta.FullEnable -> {
                    currentModels.forEach { model ->
                        val key = FenceKey.of(model)
                        if (key in delta.activeKeys) removeOwned(key) else installIfCurrent(plan.identity, model)
                    }
                }
                is NativeRangeActivityTracker.Delta.Incremental -> {
                    delta.toActivate.forEach(::removeOwned)
                    delta.toDeactivate.forEach { model -> installIfCurrent(plan.identity, model) }
                }
            }
        }
    }

    fun clearPresentation() {
        if (disposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        currentModels = emptyList()
        currentPlanIdentity = null
        activityTracker.clear()
        clearOwned()
    }

    fun evidenceSnapshot(): NativeFencedCodePresentationEvidence =
        NativeFencedCodePresentationEvidence(
            models = currentModels.size,
            ownedInlays = owned.values.count { it.inlay.isValid },
            ownedFolds = owned.values.sumOf { presentation -> presentation.folds.count(FoldRegion::isValid) },
            fullyConcealed = owned.values.count(::isFullyConcealed),
            infos = currentModels.map(NativeFencedCodeModel::info),
            accessibilityFallbacks = accessibilityFallbacks,
            mouseReveals = mouseReveals,
        )

    internal fun handleMouseReveal(event: EditorMouseEvent): Boolean {
        if (disposed || editor.isDisposed) return false
        if (event.editor !== editor || event.area != EditorMouseEventArea.EDITING_AREA) return false
        if (event.mouseEvent.button != MouseEvent.BUTTON1) return false
        val renderer = event.inlay?.renderer as? NativeFencedCodeInlayRenderer ?: return false
        val key = FenceKey(renderer.sourceRange.startOffset, renderer.sourceRange.endOffset)
        val presentation = owned[key] ?: return false
        if (!presentation.inlay.isValid || presentation.inlay.renderer !== renderer) return false

        removeOwned(key)
        activityTracker.markRevealed(key)
        editor.selectionModel.removeSelection()
        editor.caretModel.primaryCaret.moveToOffset(renderer.contentOffset)
        mouseReveals += 1
        event.consume()
        postMouseActivityReconciliation()
        return true
    }

    private fun installIfCurrent(identity: ProjectionSourceIdentity, model: NativeFencedCodeModel) {
        if (!isCurrent(identity) || isActive(model)) return
        val key = FenceKey.of(model)
        if (owned[key]?.let(::isFullyConcealed) == true) return
        removeOwned(key)

        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)
        val foldRanges = fenceFoldRanges(model, identity.source) ?: return
        val installedFolds = mutableListOf<FoldRegion>()
        val coverageFolds = mutableListOf<FoldRegion>()
        var foldsInstalled = true

        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            foldRanges.forEach { range ->
                if (!foldsInstalled) return@forEach

                val blockingForeignFold = editor.foldRegionsOverlapping(range.startOffset, range.endOffset).any { fold ->
                    if (!fold.isValid || fold.startOffset >= range.endOffset || fold.endOffset <= range.startOffset) {
                        return@any false
                    }
                    val containsRange =
                        fold.startOffset <= range.startOffset && fold.endOffset >= range.endOffset
                    val exactRange =
                        fold.startOffset == range.startOffset && fold.endOffset == range.endOffset
                    !fold.isExpanded || !containsRange || exactRange
                }
                if (blockingForeignFold) {
                    foldsInstalled = false
                    return@forEach
                }

                val fold = editor.foldingModel.addFoldRegion(
                    range.startOffset,
                    range.endOffset,
                    ZERO_WIDTH_PLACEHOLDER,
                )
                if (fold == null) {
                    foldsInstalled = false
                    return@forEach
                }
                installedFolds += fold
                coverageFolds += fold
                fold.isExpanded = false
                if (fold.isExpanded) foldsInstalled = false
            }

            if (!foldsInstalled) {
                installedFolds.asReversed().forEach { fold ->
                    if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
                }
                installedFolds.clear()
                coverageFolds.clear()
            }
        }
        if (!foldsInstalled || coverageFolds.size != foldRanges.size) return

        presentationBatch.afterFolding(onAbort = { removeFolds(installedFolds) }) {
            if (disposed || !isCurrent(identity) || isActive(model) || owned[key] != null) {
                removeFolds(installedFolds)
                return@afterFolding
            }
            val inlay = editor.inlayModel.addBlockElement(
                model.sourceRange.endOffset,
                true,
                true,
                0,
                NativeFencedCodeInlayRenderer(editor, model),
            )
            if (inlay == null) {
                removeFolds(installedFolds)
                return@afterFolding
            }
            owned[key] = OwnedFencePresentation(installedFolds.toList(), coverageFolds.toList(), inlay)

            neutralityGuard.verifyUnchanged("native fenced-code presentation")
        }
    }

    private fun fenceFoldRanges(
        model: NativeFencedCodeModel,
        source: String,
    ): List<ProjectionRange>? {
        val range = model.sourceRange
        if (!range.isInside(source)) return null
        if (source.codePointCount(range.startOffset, range.endOffset) < 2) return null

        val boundaries = linkedSetOf(range.startOffset, range.endOffset)
        val tailStart = Character.offsetByCodePoints(source, range.endOffset, -1)
        if (tailStart > range.startOffset && tailStart < range.endOffset) boundaries += tailStart
        model.syntaxRanges.forEach { syntax ->
            if (syntax.startOffset > range.startOffset && syntax.startOffset < range.endOffset) boundaries += syntax.startOffset
            if (syntax.endOffset > range.startOffset && syntax.endOffset < range.endOffset) boundaries += syntax.endOffset
        }
        editor.foldRegionsOverlapping(range.startOffset, range.endOffset)
            .asSequence()
            .filter(FoldRegion::isValid)
            .filter { fold -> fold.startOffset < range.endOffset && fold.endOffset > range.startOffset }
            .forEach { fold ->
                if (fold.startOffset > range.startOffset && fold.startOffset < range.endOffset) boundaries += fold.startOffset
                if (fold.endOffset > range.startOffset && fold.endOffset < range.endOffset) boundaries += fold.endOffset
            }

        return boundaries
            .sorted()
            .zipWithNext()
            .mapNotNull { if (it.second > it.first) ProjectionRange(it.first, it.second) else null }
    }

    private fun isFullyConcealed(presentation: OwnedFencePresentation): Boolean =
        presentation.inlay.isValid &&
            presentation.coverageFolds.isNotEmpty() &&
            presentation.coverageFolds.all { fold -> fold.isValid && !fold.isExpanded }

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        currentPlanIdentity == identity && matchesCurrentIdentity(identity)

    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document)

    private fun isActive(model: NativeFencedCodeModel): Boolean {
        val range = model.sourceRange
        return editor.caretModel.allCarets.any { caret ->
            range.touches(caret.offset) ||
                (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
        }
    }

    private fun clearOwned() {
        presentationBatch.run {
            completeNativePresentationCleanup(owned.keys.toList(), ::removeOwned)
        }
    }

    private fun removeOwned(key: FenceKey) = owned.retireNativeOwnedEntry(key) { presentation ->
        completeNativePresentationDisposal(
            { presentationBatch.disposeInlay(presentation.inlay) },
            { removeFolds(presentation.folds) },
        )
    }

    private fun removeFolds(folds: List<FoldRegion>) = presentationBatch.removeFolds(folds)

    private fun requireAlive() {
        check(!disposed) { "native fenced-code presentation controller is disposed" }
        check(!editor.isDisposed) { "native editor is disposed" }
    }

    override fun dispose() {
        if (disposed) return
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeAndWait { dispose() }
            return
        }
        editor.removeEditorMouseListener(mouseListener)
        editor.scrollingModel.removeVisibleAreaListener(visibleAreaListener)
        clearOwned()
        currentModels = emptyList()
        currentPlanIdentity = null
        disposed = true
    }

    private data class FenceKey(val startOffset: Int, val endOffset: Int) {
        companion object {
            fun of(model: NativeFencedCodeModel) =
                FenceKey(model.sourceRange.startOffset, model.sourceRange.endOffset)
        }
    }

    private data class OwnedFencePresentation(
        val folds: List<FoldRegion>,
        val coverageFolds: List<FoldRegion>,
        val inlay: Inlay<*>,
    )

    companion object {
        private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
    }
}

internal class NativeFencedCodeInlayRenderer(
    private val editor: Editor,
    private val model: NativeFencedCodeModel,
) : EditorCustomElementRenderer {
    val sourceRange: ProjectionRange
        get() = model.sourceRange

    val contentOffset: Int
        get() = model.contentRange.startOffset

    val displayInfo: String
        get() = model.info

    val displayCode: String
        get() = model.code

    private val lines: List<String>
        get() = model.code
            .removeSuffix("\n")
            .split('\n')
            .map { line -> line.removeSuffix("\r") }

    private val layoutPolicy = NativePresentationLayoutPolicy(editor)

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val chrome = layoutPolicy.codeBlockChrome()
        return layoutPolicy.availableContentWidth(chrome.outerMargin) {
            val font = editor.contentComponent.font
            val metrics = editor.contentComponent.getFontMetrics(font)
            val codeWidth = lines.maxOfOrNull(metrics::stringWidth) ?: 0
            val headerWidth = if (model.info.isBlank()) 0 else
                editor.contentComponent.getFontMetrics(infoFont(font)).stringWidth(model.info)
            chrome.intrinsicWidth(max(codeWidth, headerWidth))
        }
    }

    override fun calcHeightInPixels(inlay: Inlay<*>): Int {
        val metrics = editor.contentComponent.getFontMetrics(editor.contentComponent.font)
        val chrome = layoutPolicy.codeBlockChrome()
        val header = if (model.info.isBlank()) 0 else
            editor.contentComponent.getFontMetrics(infoFont(editor.contentComponent.font)).height + chrome.headerGap
        return chrome.verticalPadding * 2 + header + max(1, lines.size) * max(editor.lineHeight, metrics.height)
    }

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val g2 = g as? Graphics2D ?: return
        val foreground = textAttributes.foregroundColor ?: editor.colorsScheme.defaultForeground
        val background = Color(foreground.red, foreground.green, foreground.blue, BACKGROUND_ALPHA)
        val font = editor.contentComponent.font
        val metrics = g2.getFontMetrics(font)
        val lineHeight = max(editor.lineHeight, metrics.height)
        val chrome = layoutPolicy.codeBlockChrome()
        val left = targetRegion.x + chrome.outerMargin
        val width = chrome.backgroundWidth(targetRegion.width)
        val available = chrome.textWidth(targetRegion.width)

        g2.color = background
        g2.fillRoundRect(left, targetRegion.y, width, targetRegion.height, chrome.arc, chrome.arc)

        var y = targetRegion.y + chrome.verticalPadding
        if (model.info.isNotBlank()) {
            val infoFont = infoFont(font)
            g2.font = infoFont
            g2.color = Color(foreground.red, foreground.green, foreground.blue, INFO_ALPHA)
            val infoMetrics = g2.getFontMetrics(infoFont)
            g2.drawString(
                clip(model.info, infoMetrics, available),
                left + chrome.horizontalPadding,
                y + infoMetrics.ascent,
            )
            y += infoMetrics.height + chrome.headerGap
        }

        g2.font = font
        g2.color = foreground
        lines.forEach { line ->
            g2.drawString(clip(line, metrics, available), left + chrome.horizontalPadding, y + metrics.ascent)
            y += lineHeight
        }
    }

    private fun infoFont(font: Font): Font =
        font.deriveFont(Font.BOLD, max(9f, font.size2D * 0.9f))

    private fun clip(text: String, metrics: java.awt.FontMetrics, maxWidth: Int): String {
        if (metrics.stringWidth(text) <= maxWidth) return text
        val suffix = "..."
        val target = max(0, maxWidth - metrics.stringWidth(suffix))

        var low = 0
        var high = text.length
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (metrics.stringWidth(text.substring(0, mid)) <= target) {
                low = mid
            } else {
                high = mid - 1
            }
        }

        var end = low
        if (
            end in 1 until text.length &&
            Character.isHighSurrogate(text[end - 1]) &&
            Character.isLowSurrogate(text[end])
        ) {
            end -= 1
        }
        return text.substring(0, end) + suffix
    }

    companion object {
        private const val BACKGROUND_ALPHA = 18
        private const val INFO_ALPHA = 150
    }
}
