package com.algorist.markflow.editor.native

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.util.Disposer
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.util.LinkedHashMap
import kotlin.math.max

internal sealed interface NativeFootnotePresentationModel {
    val sourceRange: ProjectionRange
    val labelRange: ProjectionRange
    val label: String
    val number: Int

    data class Reference(
        override val sourceRange: ProjectionRange,
        override val labelRange: ProjectionRange,
        override val label: String,
        override val number: Int,
    ) : NativeFootnotePresentationModel

    data class Definition(
        override val sourceRange: ProjectionRange,
        override val labelRange: ProjectionRange,
        override val label: String,
        override val number: Int,
        val bodyRange: ProjectionRange,
    ) : NativeFootnotePresentationModel
}

internal object NativeFootnoteProjectionPlanner {
    fun plan(plan: NativeProjectionPlan): List<NativeFootnotePresentationModel> {
        if (plan.status != ProjectionPlanStatus.READY) return emptyList()
        val source = plan.identity.source

        return plan.projections.mapNotNull { projection ->
            val metadata = projection.footnote ?: return@mapNotNull null
            if (
                !projection.sourceRange.isInside(source) ||
                !metadata.labelRange.isInside(source) ||
                metadata.label.isEmpty() ||
                metadata.number <= 0
            ) {
                return@mapNotNull null
            }
            if (
                metadata.labelRange.startOffset < projection.sourceRange.startOffset ||
                metadata.labelRange.endOffset > projection.sourceRange.endOffset
            ) {
                return@mapNotNull null
            }

            when (projection.kind) {
                NativeProjectionKind.FOOTNOTE_REFERENCE -> {
                    if (metadata.bodyRange != null || projection.block) return@mapNotNull null
                    NativeFootnotePresentationModel.Reference(
                        sourceRange = projection.sourceRange,
                        labelRange = metadata.labelRange,
                        label = metadata.label,
                        number = metadata.number,
                    )
                }

                NativeProjectionKind.FOOTNOTE_DEFINITION -> {
                    val bodyRange = metadata.bodyRange ?: return@mapNotNull null
                    if (
                        !projection.block ||
                        !bodyRange.isInside(source) ||
                        bodyRange.startOffset <= projection.sourceRange.startOffset ||
                        bodyRange.endOffset > projection.sourceRange.endOffset
                    ) {
                        return@mapNotNull null
                    }
                    NativeFootnotePresentationModel.Definition(
                        sourceRange = projection.sourceRange,
                        labelRange = metadata.labelRange,
                        label = metadata.label,
                        number = metadata.number,
                        bodyRange = bodyRange,
                    )
                }

                else -> null
            }
        }
    }
}

internal data class NativeFootnotePresentationEvidence(
    val models: Int,
    val references: Int,
    val definitions: Int,
    val ownedInlays: Int,
    val ownedFolds: Int,
    val ownedHighlighters: Int,
    val fullyPresented: Int,
    val mouseReveals: Long,
    val accessibilityFallbacks: Long,
)

/**
 * Source-neutral native presentation for parser-validated footnotes.
 *
 * A reference is fully concealed behind one MarkFlow-owned fold and replaced by a compact inline
 * marker. A definition conceals only its parser-proven label/colon prefix; the exact body bytes stay
 * in the editor and receive secondary, theme-derived styling. Any caret/selection inside the source
 * range or a click on the marker removes the presentation and exposes the exact lexical Markdown.
 */
internal class NativeFootnotePresentationController(
    private val editor: Editor,
    private val postMouseActivityReconciliation: () -> Unit = {},
) : Disposable {
    private var currentPlanIdentity: ProjectionSourceIdentity? = null
    private var currentModels = emptyList<NativeFootnotePresentationModel>()
    private val owned = LinkedHashMap<FootnoteKey, OwnedFootnotePresentation>()
    private val deferredInstallKeys = LinkedHashSet<FootnoteKey>()
    private val presentationBatch = NativePresentationBatch(editor)
    private val foldingListenerLifetime = Disposer.newDisposable("markflow-footnote-folding-listener")
    private val tracksForeignFoldChanges = editor.foldingModel is FoldingModelEx
    private var foreignFoldGeneration = 0L
    private var deferredCheckedFoldGeneration = -1L
    private val activityTracker = NativeRangeActivityTracker<FootnoteKey, NativeFootnotePresentationModel>(
        keyOf = FootnoteKey::of,
        rangeOf = NativeFootnotePresentationModel::sourceRange,
    )
    private var mouseReveals = 0L
    private var accessibilityFallbacks = 0L
    private var disposed = false

    private val foldingListener = object : FoldingListener {
        override fun onFoldProcessingEnd() {
            if (!disposed && !presentationBatch.isActive) {
                foreignFoldGeneration += 1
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
        (editor.foldingModel as? FoldingModelEx)?.addListener(foldingListener, foldingListenerLifetime)
    }

    fun revokeForSource() {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        currentPlanIdentity = null
        currentModels = emptyList()
        deferredInstallKeys.clear()
        activityTracker.clear()
        clearOwned()
    }

    fun applyPlan(plan: NativeProjectionPlan, richPresentationEnabled: Boolean) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        val nextModels = NativeFootnoteProjectionPlanner.plan(plan)
        val caretActivity = CaretActivitySnapshot.capture(editor)
        presentationBatch.run {
            clearOwned()
            deferredInstallKeys.clear()
            currentPlanIdentity = plan.identity
            currentModels = nextModels
            if (plan.status != ProjectionPlanStatus.READY || currentModels.isEmpty()) {
                activityTracker.clear()
                return@run
            }
            val activeKeys = activityTracker.reset(currentModels, caretActivity, richPresentationEnabled)
            if (!richPresentationEnabled) {
                accessibilityFallbacks += currentModels.size
                return@run
            }
            var foreignFolds: ForeignFoldIndex? = null
            val getForeignFolds = { foreignFolds ?: snapshotForeignFolds().also { foreignFolds = it } }
            currentModels.forEach { model ->
                if (FootnoteKey.of(model) !in activeKeys) {
                    installIfCurrent(plan.identity, model, getForeignFolds)
                }
            }
            deferredCheckedFoldGeneration = foreignFoldGeneration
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
        val retryDeferred = richPresentationEnabled && shouldRetryDeferredInstalls()
        var foreignFolds: ForeignFoldIndex? = null
        val getForeignFolds = { foreignFolds ?: snapshotForeignFolds().also { foreignFolds = it } }
        val handled = activityTracker.reconcile(
            batch = presentationBatch,
            caretActivity = caretActivity,
            richEnabled = richPresentationEnabled,
            hasOwned = owned.isNotEmpty(),
            onDisableRich = {
                deferredInstallKeys.clear()
                clearOwned()
            },
            onFullEnable = { activeKeys -> handleFullEnable(plan.identity, activeKeys, getForeignFolds) },
            onIncremental = { toActivate, toDeactivate ->
                handleIncremental(plan.identity, toActivate, toDeactivate, retryDeferred, getForeignFolds)
            },
        )
        if (!handled && retryDeferred) {
            presentationBatch.run { retryDeferredInstallsInBatch(plan.identity, getForeignFolds) }
        }
    }

    private fun handleFullEnable(
        identity: ProjectionSourceIdentity,
        activeKeys: Set<FootnoteKey>,
        getForeignFolds: () -> ForeignFoldIndex,
    ) {
        deferredInstallKeys.clear()
        currentModels.forEach { model ->
            val key = FootnoteKey.of(model)
            if (key in activeKeys) removeOwned(key) else installIfCurrent(identity, model, getForeignFolds)
        }
        deferredCheckedFoldGeneration = foreignFoldGeneration
    }

    private fun handleIncremental(
        identity: ProjectionSourceIdentity,
        toActivate: List<FootnoteKey>,
        toDeactivate: List<NativeFootnotePresentationModel>,
        retryDeferred: Boolean,
        getForeignFolds: () -> ForeignFoldIndex,
    ) {
        toActivate.forEach { key ->
            deferredInstallKeys.remove(key)
            removeOwned(key)
        }
        toDeactivate.forEach { model -> installIfCurrent(identity, model, getForeignFolds) }
        if (retryDeferred) retryDeferredInstallsInBatch(identity, getForeignFolds)
    }

    private fun shouldRetryDeferredInstalls(): Boolean =
        deferredInstallKeys.isNotEmpty() &&
            (!tracksForeignFoldChanges || foreignFoldGeneration != deferredCheckedFoldGeneration)

    private fun retryDeferredInstallsInBatch(
        identity: ProjectionSourceIdentity,
        getForeignFolds: () -> ForeignFoldIndex,
    ) {
        deferredCheckedFoldGeneration = foreignFoldGeneration
        val retryKeys = deferredInstallKeys.toList()
        deferredInstallKeys.clear()
        retryKeys.forEach { key ->
            val model = activityTracker.modelFor(key) ?: return@forEach
            if (!isActive(model)) installIfCurrent(identity, model, getForeignFolds)
        }
    }

    fun evidenceSnapshot(): NativeFootnotePresentationEvidence =
        NativeFootnotePresentationEvidence(
            models = currentModels.size,
            references = currentModels.count { model -> model is NativeFootnotePresentationModel.Reference },
            definitions = currentModels.count { model -> model is NativeFootnotePresentationModel.Definition },
            ownedInlays = owned.values.count { presentation -> presentation.inlay.isValid },
            ownedFolds = owned.values.count { presentation -> presentation.fold.isValid },
            ownedHighlighters = owned.values.count { presentation -> presentation.highlighter?.isValid == true },
            fullyPresented = owned.values.count(::isFullyPresented),
            mouseReveals = mouseReveals,
            accessibilityFallbacks = accessibilityFallbacks,
        )

    internal fun handleMouseReveal(event: EditorMouseEvent): Boolean {
        if (disposed || editor.isDisposed || event.isConsumed) return false
        if (event.editor !== editor || event.area != EditorMouseEventArea.EDITING_AREA) return false
        if (event.mouseEvent.button != MouseEvent.BUTTON1) return false
        val renderer = event.inlay?.renderer as? NativeFootnoteMarkerRenderer ?: return false
        val key = FootnoteKey(renderer.role, renderer.sourceRange.startOffset, renderer.sourceRange.endOffset)
        val presentation = owned[key] ?: return false
        if (!presentation.inlay.isValid || presentation.inlay.renderer !== renderer) return false
        if (currentPlanIdentity?.let(::matchesCurrentIdentity) != true) return false

        removeOwned(key)
        activityTracker.markRevealed(key)
        editor.selectionModel.removeSelection()
        editor.caretModel.primaryCaret.moveToOffset(
            renderer.revealOffset.coerceIn(0, editor.document.textLength)
        )
        mouseReveals += 1
        event.consume()
        postMouseActivityReconciliation()
        return true
    }

    private fun installIfCurrent(
        identity: ProjectionSourceIdentity,
        model: NativeFootnotePresentationModel,
        foreignFolds: () -> ForeignFoldIndex,
    ) {
        if (!isCurrent(identity) || isActive(model)) return
        val key = FootnoteKey.of(model)
        if (owned[key]?.let(::isFullyPresented) == true) return
        removeOwned(key)

        when (model) {
            is NativeFootnotePresentationModel.Reference -> installReference(identity, key, model, foreignFolds())
            is NativeFootnotePresentationModel.Definition -> installDefinition(identity, key, model, foreignFolds())
        }
    }

    private fun installReference(
        identity: ProjectionSourceIdentity,
        key: FootnoteKey,
        model: NativeFootnotePresentationModel.Reference,
        foreignFolds: ForeignFoldIndex,
    ) {
        if (!isCurrent(identity)) return
        if (foreignFolds.hasBlockingOverlap(model.sourceRange)) {
            deferredInstallKeys.add(key)
            return
        }
        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)

        val fold = addCollapsedFold(model.sourceRange) ?: return
        val renderer = NativeFootnoteMarkerRenderer(
            editor = editor,
            sourceRange = model.sourceRange,
            revealOffset = model.labelRange.startOffset,
            number = model.number,
            role = FootnoteRole.REFERENCE,
        )
        presentationBatch.afterFolding(onAbort = { removeFold(fold) }) {
            if (disposed || !isCurrent(identity) || isActive(model) || owned[key] != null) {
                removeFold(fold)
                return@afterFolding
            }
            val inlay = editor.inlayModel.addInlineElement(model.sourceRange.endOffset, true, renderer)
            if (inlay == null || !inlay.isValid) {
                inlay?.takeIf { it.isValid }?.dispose()
                removeFold(fold)
                return@afterFolding
            }

            owned[key] = OwnedFootnotePresentation(
                fold = fold,
                inlay = inlay,
                highlighter = null,
            )
            deferredInstallKeys.remove(key)
            neutralityGuard.verifyUnchanged("native footnote presentation")
        }
    }

    private fun installDefinition(
        identity: ProjectionSourceIdentity,
        key: FootnoteKey,
        model: NativeFootnotePresentationModel.Definition,
        foreignFolds: ForeignFoldIndex,
    ) {
        if (!isCurrent(identity)) return
        val prefixRange = ProjectionRange(model.sourceRange.startOffset, model.bodyRange.startOffset)
        if (foreignFolds.hasBlockingOverlap(prefixRange)) {
            deferredInstallKeys.add(key)
            return
        }

        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)
        val fold = addCollapsedFold(prefixRange) ?: return

        val renderer = NativeFootnoteMarkerRenderer(
            editor = editor,
            sourceRange = model.sourceRange,
            revealOffset = model.labelRange.startOffset,
            number = model.number,
            role = FootnoteRole.DEFINITION,
        )
        presentationBatch.afterFolding(onAbort = { removeFold(fold) }) {
            if (disposed || !isCurrent(identity) || isActive(model) || owned[key] != null) {
                removeFold(fold)
                return@afterFolding
            }
            val inlay = editor.inlayModel.addInlineElement(model.bodyRange.startOffset, false, renderer)
            if (inlay == null || !inlay.isValid) {
                inlay?.takeIf { it.isValid }?.dispose()
                removeFold(fold)
                return@afterFolding
            }

            val highlighter = editor.markupModel.addRangeHighlighter(
                DefaultLanguageHighlighterColors.LINE_COMMENT,
                model.bodyRange.startOffset,
                model.bodyRange.endOffset,
                HighlighterLayer.ADDITIONAL_SYNTAX,
                HighlighterTargetArea.EXACT_RANGE,
            )
            owned[key] = OwnedFootnotePresentation(
                fold = fold,
                inlay = inlay,
                highlighter = highlighter,
            )
            deferredInstallKeys.remove(key)
            neutralityGuard.verifyUnchanged("native footnote presentation")
        }
    }

    private fun addCollapsedFold(range: ProjectionRange): FoldRegion? {
        var installed: FoldRegion? = null
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            installed = editor.foldingModel.addFoldRegion(
                range.startOffset,
                range.endOffset,
                ZERO_WIDTH_PLACEHOLDER,
            )
            installed?.isExpanded = false
        }
        val fold = installed ?: return null
        if (!fold.isValid || fold.isExpanded) {
            removeFold(fold)
            return null
        }
        return fold
    }

    private fun snapshotForeignFolds(): ForeignFoldIndex {
        val ownedFolds = owned.values.mapTo(HashSet()) { it.fold }
        val blockingRaw = mutableListOf<ProjectionRange>()
        val expandedExact = HashSet<ProjectionRange>()
        val expandedStartsList = mutableListOf<Int>()
        val expandedEndsList = mutableListOf<Int>()

        editor.foldingModel.allFoldRegions.forEach { fold ->
            if (!fold.isValid || fold in ownedFolds) return@forEach
            val start = fold.startOffset
            val end = fold.endOffset
            if (end <= start) return@forEach
            val range = ProjectionRange(start, end)
            // Never-expanding regions are foreign presentation owners, including custom
            // line folds. Use the stable FoldRegion contract rather than its renderer type.
            if (fold.isExpanded && !fold.shouldNeverExpand()) {
                expandedExact += range
                expandedStartsList += start
                expandedEndsList += end
            } else {
                blockingRaw += range
            }
        }

        blockingRaw.sortBy(ProjectionRange::startOffset)
        val mergedBlocking = mutableListOf<ProjectionRange>()
        blockingRaw.forEach { range ->
            val previous = mergedBlocking.lastOrNull()
            if (previous != null && range.startOffset <= previous.endOffset) {
                if (range.endOffset > previous.endOffset) {
                    mergedBlocking[mergedBlocking.lastIndex] = ProjectionRange(previous.startOffset, range.endOffset)
                }
            } else {
                mergedBlocking += range
            }
        }

        expandedStartsList.sort()
        expandedEndsList.sort()
        return ForeignFoldIndex(
            blockingIntervals = mergedBlocking,
            expandedExactRanges = expandedExact,
            expandedStarts = expandedStartsList.toIntArray(),
            expandedEnds = expandedEndsList.toIntArray(),
        )
    }

    private class ForeignFoldIndex(
        private val blockingIntervals: List<ProjectionRange>,
        private val expandedExactRanges: Set<ProjectionRange>,
        private val expandedStarts: IntArray,
        private val expandedEnds: IntArray,
    ) {
        fun hasBlockingOverlap(range: ProjectionRange): Boolean {
            if (overlapsBlockingInterval(range)) return true
            if (range in expandedExactRanges) return true
            return hasStrictlyInteriorPoint(expandedStarts, range.startOffset, range.endOffset) ||
                hasStrictlyInteriorPoint(expandedEnds, range.startOffset, range.endOffset)
        }

        private fun overlapsBlockingInterval(range: ProjectionRange): Boolean {
            if (blockingIntervals.isEmpty()) return false
            var lo = 0
            var hi = blockingIntervals.lastIndex
            var candidate = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (blockingIntervals[mid].startOffset < range.endOffset) {
                    candidate = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return candidate >= 0 && blockingIntervals[candidate].endOffset > range.startOffset
        }

        private fun hasStrictlyInteriorPoint(sorted: IntArray, startExclusive: Int, endExclusive: Int): Boolean {
            if (sorted.isEmpty() || endExclusive - startExclusive <= 1) return false
            var lo = 0
            var hi = sorted.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (sorted[mid] <= startExclusive) lo = mid + 1 else hi = mid
            }
            return lo < sorted.size && sorted[lo] < endExclusive
        }
    }

    private fun isFullyPresented(presentation: OwnedFootnotePresentation): Boolean =
        presentation.fold.isValid &&
            !presentation.fold.isExpanded &&
            presentation.inlay.isValid &&
            (presentation.highlighter == null || presentation.highlighter.isValid)

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        currentPlanIdentity == identity && matchesCurrentIdentity(identity)

    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document)

    private fun isActive(model: NativeFootnotePresentationModel): Boolean =
        editor.caretModel.allCarets.any { caret ->
            model.sourceRange.touches(caret.offset) ||
                (caret.hasSelection() &&
                    model.sourceRange.intersects(caret.selectionStart, caret.selectionEnd))
        }

    private fun clearOwned() {
        presentationBatch.run {
            completeNativePresentationCleanup(owned.keys.toList(), ::removeOwned)
        }
    }

    private fun removeOwned(key: FootnoteKey) = owned.retireNativeOwnedEntry(key) { presentation ->
        completeNativePresentationDisposal(
            { presentationBatch.disposeInlay(presentation.inlay) },
            {
                presentation.highlighter?.let { highlighter ->
                    if (highlighter.isValid && !editor.isDisposed) editor.markupModel.removeHighlighter(highlighter)
                }
            },
            { removeFold(presentation.fold) },
        )
    }

    private fun removeFold(fold: FoldRegion) {
        if (editor.isDisposed || !fold.isValid) return
        presentationBatch.runAfterInlayFolding {
            if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
        }
    }

    private fun requireAlive() {
        check(!disposed) { "native footnote presentation controller is disposed" }
        check(!editor.isDisposed) { "native editor is disposed" }
    }

    override fun dispose() {
        if (disposed) return
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeAndWait { dispose() }
            return
        }
        disposed = true
        Disposer.dispose(foldingListenerLifetime)
        editor.removeEditorMouseListener(mouseListener)
        deferredInstallKeys.clear()
        clearOwned()
        currentModels = emptyList()
        currentPlanIdentity = null
    }

    private data class FootnoteKey(
        val role: FootnoteRole,
        val startOffset: Int,
        val endOffset: Int,
    ) {
        companion object {
            fun of(model: NativeFootnotePresentationModel): FootnoteKey =
                FootnoteKey(
                    role = when (model) {
                        is NativeFootnotePresentationModel.Reference -> FootnoteRole.REFERENCE
                        is NativeFootnotePresentationModel.Definition -> FootnoteRole.DEFINITION
                    },
                    startOffset = model.sourceRange.startOffset,
                    endOffset = model.sourceRange.endOffset,
                )
        }
    }

    private data class OwnedFootnotePresentation(
        val fold: FoldRegion,
        val inlay: Inlay<*>,
        val highlighter: RangeHighlighter?,
    )

    companion object {
        private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
    }
}

internal enum class FootnoteRole {
    REFERENCE,
    DEFINITION,
}

internal class NativeFootnoteMarkerRenderer(
    private val editor: Editor,
    val sourceRange: ProjectionRange,
    val revealOffset: Int,
    number: Int,
    val role: FootnoteRole,
) : EditorCustomElementRenderer {
    private val displayText = "[$number]"

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val font = presentationFont()
        val metrics = editor.contentComponent.getFontMetrics(font)
        return metrics.stringWidth(displayText) + trailingGap(metrics.charWidth(' '))
    }

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val g2 = g as? Graphics2D ?: return
        val oldFont = g2.font
        val oldColor = g2.color
        try {
            val font = presentationFont()
            g2.font = font
            val metrics = g2.getFontMetrics(font)
            g2.color = presentationForeground(textAttributes)
            val centeredBaseline =
                targetRegion.y + (targetRegion.height + metrics.ascent - metrics.descent) / 2
            val baseline = if (role == FootnoteRole.REFERENCE) {
                centeredBaseline - max(1, editor.lineHeight / REFERENCE_RAISE_DIVISOR)
            } else {
                centeredBaseline
            }
            g2.drawString(displayText, targetRegion.x, baseline)
        } finally {
            g2.font = oldFont
            g2.color = oldColor
        }
    }

    internal fun presentationFont(): Font {
        val base = editor.contentComponent.font
        val scale = if (role == FootnoteRole.REFERENCE) REFERENCE_FONT_SCALE else DEFINITION_FONT_SCALE
        return base.deriveFont(max(MIN_FONT_SIZE, base.size2D * scale))
    }

    internal fun presentationForeground(fallback: TextAttributes): java.awt.Color =
        when (role) {
            FootnoteRole.REFERENCE ->
                editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR).foregroundColor
            FootnoteRole.DEFINITION ->
                editor.colorsScheme.getAttributes(DefaultLanguageHighlighterColors.LINE_COMMENT).foregroundColor
        } ?: fallback.foregroundColor
        ?: editor.colorsScheme.defaultForeground

    private fun trailingGap(spaceWidth: Int): Int =
        if (role == FootnoteRole.DEFINITION) max(1, spaceWidth) else 0

    companion object {
        private const val REFERENCE_FONT_SCALE = 0.78f
        private const val DEFINITION_FONT_SCALE = 0.90f
        private const val MIN_FONT_SIZE = 8f
        private const val REFERENCE_RAISE_DIVISOR = 6
    }
}
