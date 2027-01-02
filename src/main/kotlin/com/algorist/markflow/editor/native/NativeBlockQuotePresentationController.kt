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

internal data class NativeBlockQuoteLine(
    val markerRanges: List<ProjectionRange>,
    val contentRange: ProjectionRange?,
    val text: String,
    val listRow: NativeListRow? = null,
) {
    val markerRange: ProjectionRange
        get() = markerRanges.first()

    val depth: Int
        get() = markerRanges.size - 1

    val displayText: String
        get() = listRow?.displayText ?: text

    val isBlank: Boolean
        get() = contentRange == null
}

internal data class NativeBlockQuoteModel(
    val sourceRange: ProjectionRange,
    val lines: List<NativeBlockQuoteLine>,
    val syntaxRanges: List<ProjectionRange>,
) {
    val contentRange: ProjectionRange
        get() = requireNotNull(lines.firstNotNullOfOrNull(NativeBlockQuoteLine::contentRange)) {
            "supported blockquote model must contain at least one non-blank content row"
        }

    val text: String
        get() = lines.joinToString(separator = "\n") { it.displayText }
}

internal data class NativeBlockQuotePresentationEvidence(
    val models: Int,
    val ownedInlays: Int,
    val ownedFolds: Int,
    val fullyConcealed: Int,
    val accessibilityFallbacks: Long,
    val mouseReveals: Long,
)

/**
 * Conservative parser-bounded blockquote model for corrective #316.
 *
 * This slice accepts plain-text quote lines at parser-proven nested depths, marker-only blank quote
 * rows, and quote-contained ordinary list rows using the shared #551 list model. Task-list,
 * structured and inline-rich quote content remains exact source until its bounded slice.
 */
internal object NativeBlockQuoteProjectionPlanner {
    private val unsupportedNestedKinds = setOf(
        NativeProjectionKind.HEADING,
        NativeProjectionKind.EMPHASIS,
        NativeProjectionKind.STRONG,
        NativeProjectionKind.STRIKETHROUGH,
        NativeProjectionKind.LINK,
        NativeProjectionKind.INLINE_CODE,
        NativeProjectionKind.CODE_FENCE,
        NativeProjectionKind.CODE_BLOCK,
        NativeProjectionKind.THEMATIC_BREAK,
        NativeProjectionKind.TABLE,
        NativeProjectionKind.TABLE_HEADER,
        NativeProjectionKind.TABLE_ROW,
    )

    fun plan(plan: NativeProjectionPlan): List<NativeBlockQuoteModel> {
        if (plan.status != ProjectionPlanStatus.READY) return emptyList()
        val source = plan.identity.source
        val projections = plan.projections
        val quotes = projections
            .filter { it.kind == NativeProjectionKind.BLOCK_QUOTE }
            .sortedBy { it.sourceRange.startOffset }
        val topLevelQuotes = filterTopLevelProjections(quotes, strictOnly = true)
        val groups = contiguousGroups(topLevelQuotes, source)
        if (groups.isEmpty()) return emptyList()

        val unsupportedIndex = SortedRangeIndex(
            projections.filter { it.kind in unsupportedNestedKinds },
            NativeProjection::sourceRange,
        )
        var cachedListModelIndex: SortedRangeIndex<NativeListModel>? = null
        fun listModelIndex(): SortedRangeIndex<NativeListModel> =
            cachedListModelIndex ?: SortedRangeIndex(
                NativeListProjectionPlanner.plan(plan),
                NativeListModel::sourceRange,
            ).also { cachedListModelIndex = it }
        val listItemIndex = SortedRangeIndex(
            projections.filter { it.kind == NativeProjectionKind.LIST_ITEM },
            NativeProjection::sourceRange,
        )

        return groups.mapNotNull { group ->
            val sourceRange = ProjectionRange(
                group.first().sourceRange.startOffset,
                group.last().sourceRange.endOffset,
            )
            if (!sourceRange.isInside(source)) return@mapNotNull null

            val groupQuotes = group.toSet()
            val hasUnsupportedNestedProjection = unsupportedIndex.anyContainedIn(sourceRange) { candidate ->
                candidate !in groupQuotes
            }
            if (hasUnsupportedNestedProjection) return@mapNotNull null

            val containedListItemProjections = listItemIndex.containedIn(sourceRange)
            val containedListModels = if (containedListItemProjections.isEmpty()) {
                emptyList()
            } else {
                listModelIndex().containedIn(sourceRange)
            }
            if (
                containedListModels.any { model ->
                    model.rows.any { row ->
                        row.task != null ||
                            row.continuations.isNotEmpty() ||
                            row.displayRuns.any { run -> run.style != NativeListInlineStyle.PLAIN }
                    }
                }
            ) {
                return@mapNotNull null
            }
            val containedListRows = containedListModels.flatMap(NativeListModel::rows)
            val containedListItemMarkers = containedListItemProjections
                .asSequence()
                .flatMap { projection -> projection.syntaxRanges.asSequence() }
                .distinct()
                .sortedBy(ProjectionRange::startOffset)
                .toList()

            val syntaxRanges = group
                .flatMap(NativeProjection::syntaxRanges)
                .distinct()
                .sortedBy(ProjectionRange::startOffset)
            val lines = linesFor(
                source = source,
                sourceRange = sourceRange,
                syntaxRanges = syntaxRanges,
                listRows = containedListRows,
                listItemMarkers = containedListItemMarkers,
            ) ?: return@mapNotNull null

            NativeBlockQuoteModel(
                sourceRange = sourceRange,
                lines = lines,
                syntaxRanges = syntaxRanges,
            )
        }
    }

    private fun contiguousGroups(
        quotes: List<NativeProjection>,
        source: String,
    ): List<List<NativeProjection>> {
        if (quotes.isEmpty()) return emptyList()
        val result = mutableListOf<MutableList<NativeProjection>>()
        quotes.forEach { quote ->
            val current = result.lastOrNull()
            if (current != null && current.last().sourceRange.isContiguousWith(quote.sourceRange, source)) {
                current += quote
            } else {
                result += mutableListOf(quote)
            }
        }
        return result
    }

    private fun linesFor(
        source: String,
        sourceRange: ProjectionRange,
        syntaxRanges: List<ProjectionRange>,
        listRows: List<NativeListRow>,
        listItemMarkers: List<ProjectionRange>,
    ): List<NativeBlockQuoteLine>? {
        if (
            syntaxRanges.isEmpty() ||
            syntaxRanges.any { range ->
                !range.isInside(source) ||
                    range.startOffset < sourceRange.startOffset ||
                    range.endOffset > sourceRange.endOffset
            }
        ) {
            return null
        }

        val sortedListRows = listRows.sortedBy { it.markerRange.startOffset }
        var syntaxIdx = 0
        var listMarkerIdx = 0
        var listRowIdx = 0
        val lines = mutableListOf<NativeBlockQuoteLine>()
        var cursor = sourceRange.startOffset
        while (cursor < sourceRange.endOffset) {
            val lineStart = cursor
            var lineEnd = lineStart
            while (
                lineEnd < sourceRange.endOffset &&
                source[lineEnd] != '\n' &&
                source[lineEnd] != '\r'
            ) {
                lineEnd += 1
            }

            val (nextSyntaxIdx, markers) = collectLineRangeItems(syntaxRanges, syntaxIdx, lineStart, lineEnd) { it }
            syntaxIdx = nextSyntaxIdx
            if (markers.isEmpty()) return null
            if (markers.any { marker -> source.substring(marker.startOffset, marker.endOffset) != ">" }) return null

            var prefixStart = lineStart
            markers.forEach { marker ->
                if (source.substring(prefixStart, marker.startOffset).any { it != ' ' && it != '\t' }) {
                    return null
                }
                prefixStart = marker.endOffset
            }

            var quoteContentStart = markers.last().endOffset
            while (
                quoteContentStart < lineEnd &&
                (source[quoteContentStart] == ' ' || source[quoteContentStart] == '\t')
            ) {
                quoteContentStart += 1
            }

            val (nextListMarkerIdx, lineListItemMarkers) = collectLineRangeItems(
                listItemMarkers,
                listMarkerIdx,
                quoteContentStart,
                lineEnd,
            ) { it }
            listMarkerIdx = nextListMarkerIdx
            val (nextListRowIdx, lineListRows) = collectLineRangeItems(
                sortedListRows,
                listRowIdx,
                quoteContentStart,
                lineEnd,
            ) { it.markerRange }
            listRowIdx = nextListRowIdx
            if (lineListItemMarkers.isNotEmpty() || lineListRows.isNotEmpty()) {
                val listMarker = lineListItemMarkers.singleOrNull() ?: return null
                val listRow = lineListRows.singleOrNull() ?: return null
                if (listRow.markerRange != listMarker) return null
                if (source.substring(quoteContentStart, listMarker.startOffset).any { it != ' ' && it != '\t' }) {
                    return null
                }
                if (
                    listRow.contentRange.startOffset < listMarker.endOffset ||
                    listRow.contentRange.endOffset > lineEnd ||
                    source.substring(listRow.contentRange.endOffset, lineEnd).any { it != ' ' && it != '\t' }
                ) {
                    return null
                }
                lines += NativeBlockQuoteLine(
                    markerRanges = markers,
                    contentRange = listRow.contentRange,
                    text = listRow.text,
                    listRow = listRow,
                )
            } else {
                var contentEnd = lineEnd
                while (
                    contentEnd > quoteContentStart &&
                    (source[contentEnd - 1] == ' ' || source[contentEnd - 1] == '\t')
                ) {
                    contentEnd -= 1
                }

                if (contentEnd <= quoteContentStart) {
                    lines += NativeBlockQuoteLine(
                        markerRanges = markers,
                        contentRange = null,
                        text = "",
                    )
                } else {
                    val contentRange = ProjectionRange(quoteContentStart, contentEnd)
                    val text = source.substring(quoteContentStart, contentEnd)
                    if (text.any(::isPresentationSensitiveInlineChar)) return null
                    lines += NativeBlockQuoteLine(markers, contentRange, text)
                }
            }

            cursor = lineEnd
            if (cursor < sourceRange.endOffset && source[cursor] == '\r') {
                cursor += 1
                if (cursor < sourceRange.endOffset && source[cursor] == '\n') cursor += 1
            } else if (cursor < sourceRange.endOffset && source[cursor] == '\n') {
                cursor += 1
            }
        }

        if (lines.isEmpty() || lines.none { line -> line.contentRange != null }) return null
        val usedMarkers = lines.flatMap(NativeBlockQuoteLine::markerRanges).toSet()
        if (usedMarkers.size != syntaxRanges.size || !usedMarkers.containsAll(syntaxRanges)) return null
        val usedListMarkers = lines.mapNotNull { line -> line.listRow?.markerRange }.toSet()
        val expectedListMarkers = listRows.map(NativeListRow::markerRange).toSet()
        if (usedListMarkers != expectedListMarkers || usedListMarkers.size != listItemMarkers.size) return null
        return lines
    }

    fun presentationSourceRanges(projectionPlan: NativeProjectionPlan): List<ProjectionRange> =
        plan(projectionPlan).map(NativeBlockQuoteModel::sourceRange)

    fun sourceRanges(plan: NativeProjectionPlan): List<ProjectionRange> =
        plan.projections
            .asSequence()
            .filter { it.kind == NativeProjectionKind.BLOCK_QUOTE }
            .map { it.sourceRange }
            .toList()

    private inline fun <T> collectLineRangeItems(
        items: List<T>,
        startIndex: Int,
        lineStart: Int,
        lineEnd: Int,
        rangeOf: (T) -> ProjectionRange,
    ): Pair<Int, List<T>> {
        var idx = startIndex
        while (idx < items.size && rangeOf(items[idx]).startOffset < lineStart) idx += 1
        var result: MutableList<T>? = null
        while (idx < items.size && rangeOf(items[idx]).startOffset <= lineEnd) {
            val item = items[idx]
            if (rangeOf(item).endOffset <= lineEnd) {
                if (result == null) result = mutableListOf()
                result.add(item)
            }
            idx += 1
        }
        return idx to (result ?: emptyList())
    }

    private fun ProjectionRange.isContiguousWith(other: ProjectionRange, source: String): Boolean {
        val left = if (startOffset <= other.startOffset) this else other
        val right = if (left === this) other else this
        if (left.endOffset > right.startOffset) return true
        val gap = source.substring(left.endOffset, right.startOffset)
        return gap.isEmpty() || gap == "\n" || gap == "\r\n"
    }

    private fun isPresentationSensitiveInlineChar(char: Char): Boolean =
        char == '\\' ||
            char == '*' ||
            char == '_' ||
            char == '[' ||
            char == ']' ||
            char == '`' ||
            char == '<' ||
            char == '>' ||
            char == '&' ||
            char == '~'
}

/**
 * Native rich presentation for one editor's supported inactive blockquotes.
 *
 * The authoritative Markdown is never rewritten. Rich presentation is installed only when the
 * exact parser-bounded quote range can be source-neutrally concealed. A collapsed foreign fold may
 * provide coverage only for parser-proven quote syntax; MarkFlow never removes that foreign fold.
 * Active/selected quotes remove MarkFlow-owned presentation and reveal source.
 */
internal class NativeBlockQuotePresentationController(
    private val editor: Editor,
    private val postMouseActivityReconciliation: () -> Unit = {},
) : Disposable {
    private var currentPlanIdentity: ProjectionSourceIdentity? = null
    private var currentModels = emptyList<NativeBlockQuoteModel>()
    private val owned = LinkedHashMap<BlockQuoteKey, OwnedBlockQuotePresentation>()
    private val presentationBatch = NativePresentationBatch(editor)
    private val activityTracker = NativeRangeActivityTracker<BlockQuoteKey, NativeBlockQuoteModel>(
        keyOf = BlockQuoteKey::of,
        rangeOf = NativeBlockQuoteModel::sourceRange,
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

    fun applyPlan(
        plan: NativeProjectionPlan,
        richPresentationEnabled: Boolean,
        precomputedModels: List<NativeBlockQuoteModel>? = null,
    ) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        val nextModels = precomputedModels ?: NativeBlockQuoteProjectionPlanner.plan(plan)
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
                if (BlockQuoteKey.of(model) !in activeKeys) installIfCurrent(plan.identity, model)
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
                        val key = BlockQuoteKey.of(model)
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

    fun evidenceSnapshot(): NativeBlockQuotePresentationEvidence = NativeBlockQuotePresentationEvidence(
        models = currentModels.size,
        ownedInlays = owned.values.count { it.inlay.isValid },
        ownedFolds = owned.values.sumOf { presentation -> presentation.folds.count(FoldRegion::isValid) },
        fullyConcealed = owned.values.count(::isFullyConcealed),
        accessibilityFallbacks = accessibilityFallbacks,
        mouseReveals = mouseReveals,
    )

    internal fun handleMouseReveal(event: EditorMouseEvent): Boolean {
        if (disposed || editor.isDisposed) return false
        if (event.editor !== editor || event.area != EditorMouseEventArea.EDITING_AREA) return false
        if (event.mouseEvent.button != MouseEvent.BUTTON1) return false
        val renderer = event.inlay?.renderer as? NativeBlockQuoteInlayRenderer ?: return false
        val key = BlockQuoteKey(renderer.sourceRange.startOffset, renderer.sourceRange.endOffset)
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

    private fun installIfCurrent(identity: ProjectionSourceIdentity, model: NativeBlockQuoteModel) {
        if (!isCurrent(identity) || isActive(model)) return
        val key = BlockQuoteKey.of(model)
        if (owned[key]?.let(::isFullyConcealed) == true) return
        removeOwned(key)

        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)
        val foldRanges = blockQuoteFoldRanges(model, identity.source) ?: return
        val installedFolds = mutableListOf<FoldRegion>()
        val coverageFolds = mutableListOf<FoldRegion>()
        var foldsInstalled = true
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            foldRanges.forEach { range ->
                if (!foldsInstalled) return@forEach

                val overlapping = editor.foldRegionsOverlapping(range.startOffset, range.endOffset)
                val coveredByForeignSyntaxFold = overlapping.firstOrNull { fold ->
                    fold.isValid &&
                        !fold.isExpanded &&
                        fold.startOffset <= range.startOffset &&
                        fold.endOffset >= range.endOffset &&
                        model.syntaxRanges.any { syntax ->
                            range.startOffset >= syntax.startOffset && range.endOffset <= syntax.endOffset
                        }
                }
                if (coveredByForeignSyntaxFold != null) {
                    coverageFolds += coveredByForeignSyntaxFold
                    return@forEach
                }

                val overlappingForeignFold = overlapping.any { fold ->
                    fold.isValid &&
                        fold.startOffset < range.endOffset &&
                        fold.endOffset > range.startOffset
                }
                if (overlappingForeignFold) {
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
            val renderer = NativeBlockQuoteInlayRenderer(editor, model)
            val inlay = editor.inlayModel.addBlockElement(
                model.sourceRange.endOffset,
                true,
                true,
                0,
                renderer,
            )
            if (inlay == null) {
                removeFolds(installedFolds)
                return@afterFolding
            }
            owned[key] = OwnedBlockQuotePresentation(
                folds = installedFolds.toList(),
                coverageFolds = coverageFolds.toList(),
                inlay = inlay,
            )

            neutralityGuard.verifyUnchanged("native blockquote presentation")
        }
    }

    private fun blockQuoteFoldRanges(
        model: NativeBlockQuoteModel,
        source: String,
    ): List<ProjectionRange>? {
        val range = model.sourceRange
        if (!range.isInside(source)) return null
        val codePoints = source.codePointCount(range.startOffset, range.endOffset)
        if (codePoints < 2) return null
        val tailStart = Character.offsetByCodePoints(source, range.endOffset, -1)
        if (tailStart <= range.startOffset || tailStart >= range.endOffset) return null

        val boundaries = linkedSetOf(range.startOffset, tailStart, range.endOffset)
        editor.foldRegionsOverlapping(range.startOffset, range.endOffset)
            .asSequence()
            .filter(FoldRegion::isValid)
            .filter { fold -> fold.startOffset < range.endOffset && fold.endOffset > range.startOffset }
            .forEach { fold ->
                if (fold.startOffset > range.startOffset && fold.startOffset < range.endOffset) {
                    boundaries += fold.startOffset
                }
                if (fold.endOffset > range.startOffset && fold.endOffset < range.endOffset) {
                    boundaries += fold.endOffset
                }
            }

        return boundaries
            .sorted()
            .zipWithNext()
            .mapNotNull { startOffsetAndEndOffset ->
                val startOffset = startOffsetAndEndOffset.first
                val endOffset = startOffsetAndEndOffset.second
                if (endOffset > startOffset) ProjectionRange(startOffset, endOffset) else null
            }
    }

    private fun isFullyConcealed(presentation: OwnedBlockQuotePresentation): Boolean =
        presentation.inlay.isValid &&
            presentation.coverageFolds.isNotEmpty() &&
            presentation.coverageFolds.all { fold -> fold.isValid && !fold.isExpanded }

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        currentPlanIdentity == identity && matchesCurrentIdentity(identity)

    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document)

    private fun isActive(model: NativeBlockQuoteModel): Boolean {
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

    private fun removeOwned(key: BlockQuoteKey) = owned.retireNativeOwnedEntry(key) { presentation ->
        completeNativePresentationDisposal(
            { presentationBatch.disposeInlay(presentation.inlay) },
            { removeFolds(presentation.folds) },
        )
    }

    private fun removeFolds(folds: List<FoldRegion>) = presentationBatch.removeFolds(folds)

    private fun requireAlive() {
        check(!disposed) { "native blockquote presentation controller is disposed" }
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

    private data class BlockQuoteKey(
        val startOffset: Int,
        val endOffset: Int,
    ) {
        companion object {
            fun of(model: NativeBlockQuoteModel) =
                BlockQuoteKey(model.sourceRange.startOffset, model.sourceRange.endOffset)
        }
    }

    private data class OwnedBlockQuotePresentation(
        val folds: List<FoldRegion>,
        val coverageFolds: List<FoldRegion>,
        val inlay: Inlay<*>,
    )

    companion object {
        private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
    }
}

internal class NativeBlockQuoteInlayRenderer(
    private val editor: Editor,
    private val model: NativeBlockQuoteModel,
) : EditorCustomElementRenderer {
    val sourceRange: ProjectionRange
        get() = model.sourceRange

    val contentOffset: Int
        get() = model.contentRange.startOffset

    val displayText: String
        get() = model.text

    val displayLines: List<String>
        get() = model.lines.map(NativeBlockQuoteLine::displayText)

    val displayDepths: List<Int>
        get() = model.lines.map(NativeBlockQuoteLine::depth)

    val displayListMarkers: List<String?>
        get() = model.lines.map { line -> line.listRow?.marker?.let(::nativeListDisplayMarker) }

    val displayListDepths: List<Int?>
        get() = model.lines.map { line -> line.listRow?.depth }

    internal val visualLineCount: Int
        get() = model.lines.size

    internal fun contentIndentPx(index: Int): Int =
        model.lines[index].depth * layoutMetrics().nestedLevelIndent

    internal fun listMarkerIndentPx(index: Int): Int {
        val line = model.lines[index]
        val row = line.listRow ?: return contentIndentPx(index)
        return contentIndentPx(index) + layoutPolicy.indentPixels(row.depth)
    }

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val layout = layoutMetrics()
        return layoutPolicy.availableContentWidth(layout.outerHorizontalMargin) {
            intrinsicContentWidth(layout)
        }
    }

    override fun calcHeightInPixels(inlay: Inlay<*>): Int {
        val layout = layoutMetrics()
        return rowHeight() * model.lines.size + layout.verticalPadding * 2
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
        val bar = Color(foreground.red, foreground.green, foreground.blue, BAR_ALPHA)
        val font = editor.contentComponent.font
        val metrics = g2.getFontMetrics(font)
        val layout = layoutMetrics()
        val baseTextX = targetRegion.x +
            layout.outerHorizontalMargin + layout.barLeftPadding + layout.barWidth + layout.contentPadding
        val rowHeight = rowHeight()

        g2.color = background
        g2.fillRoundRect(
            targetRegion.x + layout.outerHorizontalMargin,
            targetRegion.y,
            max(1, targetRegion.width - layout.outerHorizontalMargin * 2),
            targetRegion.height,
            layout.arc,
            layout.arc,
        )
        g2.color = bar
        g2.fillRect(
            targetRegion.x + layout.outerHorizontalMargin + layout.barLeftPadding,
            targetRegion.y + layout.verticalPadding,
            layout.barWidth,
            max(1, targetRegion.height - layout.verticalPadding * 2),
        )
        g2.font = font
        val bold = font.deriveFont(Font.BOLD)
        model.lines.forEachIndexed { index, line ->
            val rowTop = targetRegion.y + layout.verticalPadding + index * rowHeight
            if (line.depth > 0) {
                g2.color = bar
                repeat(line.depth) { level ->
                    g2.fillRect(
                        baseTextX + level * layout.nestedLevelIndent,
                        rowTop + layout.nestedBarVerticalInset,
                        layout.barWidth,
                        max(1, rowHeight - layout.nestedBarVerticalInset * 2),
                    )
                }
            }

            val baseline = rowTop +
                max(metrics.ascent, (rowHeight + metrics.ascent - metrics.descent) / 2)
            val listRow = line.listRow
            if (listRow == null) {
                val textX = baseTextX + contentIndentPx(index)
                val availableTextWidth = max(
                    1,
                    targetRegion.x + targetRegion.width - layout.outerHorizontalMargin - textX,
                )
                val rendered = clip(line.displayText, metrics, availableTextWidth)
                g2.color = foreground
                g2.font = font
                g2.drawString(rendered, textX, baseline)
            } else {
                val markerX = baseTextX + listMarkerIndentPx(index)
                val displayMarker = nativeListDisplayMarker(listRow.marker)
                g2.color = foreground
                g2.font = bold
                g2.drawString(displayMarker, markerX, baseline)
                val markerWidth = g2.getFontMetrics(bold).stringWidth(listRow.marker)
                val contentX = markerX + markerWidth + layout.listMarkerGap
                drawListRuns(g2, listRow.displayRuns, contentX, baseline, font)
            }
        }
    }

    private fun drawListRuns(
        g2: Graphics2D,
        runs: List<NativeListTextRun>,
        startX: Int,
        baseline: Int,
        baseFont: Font,
    ) {
        var x = startX
        runs.forEach { run ->
            val style = baseFont.style or run.style.fontMask
            val runFont = if (style == baseFont.style) baseFont else baseFont.deriveFont(style)
            g2.font = runFont
            g2.drawString(run.text, x, baseline)
            x += g2.getFontMetrics(runFont).stringWidth(run.text)
        }
        g2.font = baseFont
    }

    private fun rowHeight(): Int {
        val metrics = editor.contentComponent.getFontMetrics(editor.contentComponent.font)
        return max(editor.lineHeight, metrics.height)
    }

    private fun layoutMetrics(): NativeBlockQuoteLayoutMetrics {
        val gutter = layoutPolicy.typographicGutter()
        val compactInset = layoutPolicy.compactInset()
        val stroke = layoutPolicy.thinStroke()
        return NativeBlockQuoteLayoutMetrics(
            outerHorizontalMargin = compactInset,
            barLeftPadding = compactInset,
            barWidth = stroke,
            contentPadding = gutter,
            nestedLevelIndent = gutter * 2 + stroke,
            nestedBarVerticalInset = max(1, compactInset / 2),
            listMarkerGap = gutter,
            verticalPadding = gutter,
            arc = layoutPolicy.cornerArc(),
        )
    }

    private fun intrinsicContentWidth(layout: NativeBlockQuoteLayoutMetrics): Int {
        val font = editor.contentComponent.font
        val plainMetrics = editor.contentComponent.getFontMetrics(font)
        val boldFont = font.deriveFont(Font.BOLD)
        val boldMetrics = editor.contentComponent.getFontMetrics(boldFont)
        val baseTextX =
            layout.outerHorizontalMargin + layout.barLeftPadding + layout.barWidth + layout.contentPadding

        val contentRight = model.lines.maxOfOrNull { line ->
            val quoteIndent = line.depth * layout.nestedLevelIndent
            val row = line.listRow
            if (row == null) {
                baseTextX + quoteIndent + plainMetrics.stringWidth(line.displayText)
            } else {
                val listIndent = layoutPolicy.indentPixels(row.depth)
                val markerWidth = boldMetrics.stringWidth(row.marker)
                val runsWidth = row.displayRuns.sumOf { run ->
                    val style = font.style or run.style.fontMask
                    val runFont = if (style == font.style) font else font.deriveFont(style)
                    editor.contentComponent.getFontMetrics(runFont).stringWidth(run.text)
                }
                baseTextX + quoteIndent + listIndent + markerWidth + layout.listMarkerGap + runsWidth
            }
        } ?: baseTextX

        return max(1, contentRight + layout.outerHorizontalMargin)
    }

    private fun clip(text: String, metrics: java.awt.FontMetrics, maxWidth: Int): String {
        if (metrics.stringWidth(text) <= maxWidth) return text
        val ellipsis = "…"
        val target = max(0, maxWidth - metrics.stringWidth(ellipsis))
        var end = text.length
        while (end > 0 && metrics.stringWidth(text.substring(0, end)) > target) end -= 1
        return text.substring(0, end) + ellipsis
    }

    private val layoutPolicy = NativePresentationLayoutPolicy(editor)

    private data class NativeBlockQuoteLayoutMetrics(
        val outerHorizontalMargin: Int,
        val barLeftPadding: Int,
        val barWidth: Int,
        val contentPadding: Int,
        val nestedLevelIndent: Int,
        val nestedBarVerticalInset: Int,
        val listMarkerGap: Int,
        val verticalPadding: Int,
        val arc: Int,
    )

    companion object {
        private const val BACKGROUND_ALPHA = 20
        private const val BAR_ALPHA = 150
    }
}
