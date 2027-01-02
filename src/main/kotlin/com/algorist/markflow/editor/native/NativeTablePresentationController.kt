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
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.util.ui.accessibility.ScreenReader
import org.intellij.markdown.flavours.gfm.table.GitHubTableMarkerProvider
import java.awt.Color
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.awt.font.FontRenderContext
import java.beans.PropertyChangeListener
import java.util.LinkedHashMap
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.min

internal data class NativeTablePresentationEvidence(
    val planIdentity: ProjectionSourceIdentity?,
    val tableModels: Int,
    val ownedInlays: Int,
    val ownedFolds: Int,
    val accessibilityFallbacks: Long,
    val mouseReveals: Long,
)

internal enum class NativeTableInlineStyle(val fontMask: Int) {
    PLAIN(Font.PLAIN),
    EMPHASIS(Font.ITALIC),
    STRONG(Font.BOLD),
    STRONG_EMPHASIS(Font.BOLD or Font.ITALIC),
    INLINE_CODE(Font.PLAIN),
    LINK(Font.PLAIN),
}

internal enum class NativeTableAlignment {
    LEFT,
    CENTER,
    RIGHT,
}

internal data class NativeTableTextRun(
    val text: String,
    val style: NativeTableInlineStyle,
)

internal data class NativeTableCellModel(
    val sourceRange: ProjectionRange?,
    val sourceText: String,
    val displayRuns: List<NativeTableTextRun>,
    /** Explicit empty syntax has an anchor; a GFM padding cell has neither anchor nor range. */
    val sourceAnchorOffset: Int? = sourceRange?.startOffset,
) {
    val displayText: String by lazy {
        if (displayRuns.size == 1) displayRuns.single().text else displayRuns.joinToString(separator = "") { it.text }
    }
}

internal data class NativeTableRowModel(
    val header: Boolean,
    val cells: List<NativeTableCellModel>,
    val sourceRange: ProjectionRange,
    val firstContentOffset: Int,
)

internal data class NativeTableModel(
    val sourceRange: ProjectionRange,
    val rows: List<NativeTableRowModel>,
    val alignments: List<NativeTableAlignment>,
) {
    val firstContentOffset: Int
        get() = rows.firstOrNull()?.firstContentOffset ?: sourceRange.startOffset
}

// Defensive limit on both the logical model and the per-paint grid work, rather than source
// characters. A wide sparse GFM table can otherwise multiply a small source into huge padding.
// This is a source-fallback resource limit, not a measured EDT latency target.
internal const val MAX_NATIVE_TABLE_GRID_CELLS = 16_384

/**
 * Derives a table model only from parser-proven GFM TABLE/HEADER/ROW/CELL ranges.
 * No pipe splitting, serializer, or reconstructed Markdown participates in the model.
 */
internal object NativeTableProjectionPlanner {
    private val supportedInlineKinds = setOf(
        NativeProjectionKind.EMPHASIS,
        NativeProjectionKind.STRONG,
        NativeProjectionKind.INLINE_CODE,
        NativeProjectionKind.LINK,
    )
    private val tableInlineKinds = supportedInlineKinds + setOf(
        NativeProjectionKind.STRIKETHROUGH,
    )

    fun plan(plan: NativeProjectionPlan): List<NativeTableModel> {
        if (plan.status != ProjectionPlanStatus.READY) return emptyList()
        val source = plan.identity.source
        val rows = plan.projections.filter {
            it.kind == NativeProjectionKind.TABLE_HEADER || it.kind == NativeProjectionKind.TABLE_ROW
        }
        val inlineProjections = plan.projections.filter { it.kind in tableInlineKinds }
        val rowIndex = SortedRangeIndex(rows, NativeProjection::sourceRange)
        val inlineIndex = SortedRangeIndex(inlineProjections, NativeProjection::sourceRange)
        return plan.projections
            .asSequence()
            .filter { it.kind == NativeProjectionKind.TABLE }
            .mapNotNull { table ->
                val metadata = table.tableMetadata as? NativeTableProjectionMetadata.Table ?: return@mapNotNull null
                val separatorRange = table.syntaxRanges.singleOrNull() ?: return@mapNotNull null
                if (!table.sourceRange.isInside(source) || !separatorRange.isInside(table.sourceRange)) {
                    return@mapNotNull null
                }
                val alignments = tableAlignmentsFor(source, separatorRange) ?: return@mapNotNull null
                val tableRows = rowIndex.containedIn(table.sourceRange)
                // A skipped or ambiguous row would conceal source without representing its cells.
                // Never install part of the table model over the complete table source range.
                if (tableRows.map(NativeProjection::sourceRange) != metadata.rowRanges ||
                    tableRows.firstOrNull()?.kind != NativeProjectionKind.TABLE_HEADER ||
                    tableRows.drop(1).any { it.kind != NativeProjectionKind.TABLE_ROW } ||
                    tableRows.first().sourceRange.endOffset > separatorRange.startOffset ||
                    tableRows.drop(1).any { it.sourceRange.startOffset < separatorRange.endOffset } ||
                    tableRows.zipWithNext().any { (previous, next) ->
                        previous.sourceRange.endOffset > next.sourceRange.startOffset
                    }
                ) {
                    return@mapNotNull null
                }
                if (!fitsGridBudget(tableRows.size, alignments.size)) return@mapNotNull null
                val rowModels = tableRows.map { row ->
                    row.toTableRow(source, inlineIndex, alignments.size) ?: return@mapNotNull null
                }
                NativeTableModel(table.sourceRange, rowModels, alignments)
            }
            .toList()
    }

    internal fun fitsGridBudget(rows: Int, columns: Int): Boolean =
        rows > 0 && columns > 0 && rows.toLong() * columns.toLong() <= MAX_NATIVE_TABLE_GRID_CELLS

    private fun NativeProjection.toTableRow(
        source: String,
        inlineIndex: SortedRangeIndex<NativeProjection>,
        columnCount: Int,
    ): NativeTableRowModel? {
        val metadata = tableMetadata as? NativeTableProjectionMetadata.Row ?: return null
        val cellsByOrdinal = metadata.cells
        val header = kind == NativeProjectionKind.TABLE_HEADER
        if (cellsByOrdinal.mapNotNull(NativeTableCellSlot::sourceRange) != contentRanges ||
            (header && cellsByOrdinal.size != columnCount) || cellsByOrdinal.size > columnCount ||
            cellsByOrdinal.zipWithNext().any { (previous, next) ->
                val previousEnd = previous.sourceRange?.endOffset ?: previous.sourceAnchorOffset
                previousEnd >= next.sourceAnchorOffset
            }
        ) {
            return null
        }
        val cells = cellsByOrdinal.map { slot ->
            if (!sourceRange.contains(slot.sourceAnchorOffset)) return null
            val range = slot.sourceRange
            if (range != null) {
                if (range.startOffset != slot.sourceAnchorOffset || !range.isInside(sourceRange)) return null
                tableCellFor(source, range, inlineIndex) ?: return null
            } else {
                // Only a real empty cell between adjacent pipes gets a source caret anchor.
                val anchor = slot.sourceAnchorOffset
                if (anchor <= sourceRange.startOffset || anchor >= source.length ||
                    source[anchor - 1] != '|' || source[anchor] != '|'
                ) {
                    return null
                }
                NativeTableCellModel(null, "", emptyList(), anchor)
            }
        }
        // Pinned GFM parser already discards overflow cells. A short body row is padded to the
        // header/separator width, with virtual empty cells that own no source bytes or caret anchor.
        val paddedCells = if (cells.size == columnCount) cells else PaddedTableCells(cells, columnCount)
        return NativeTableRowModel(
            header = header,
            cells = paddedCells,
            sourceRange = sourceRange,
            firstContentOffset = cellsByOrdinal.firstOrNull()?.sourceAnchorOffset ?: sourceRange.startOffset,
        )
    }

    private class PaddedTableCells(
        private val explicitCells: List<NativeTableCellModel>,
        override val size: Int,
    ) : AbstractList<NativeTableCellModel>() {
        override fun get(index: Int): NativeTableCellModel {
            if (index !in 0 until size) throw IndexOutOfBoundsException("table cell index $index for size $size")
            return if (index < explicitCells.size) explicitCells[index] else PADDING_CELL
        }
    }

    private val PADDING_CELL = NativeTableCellModel(null, "", emptyList())

    private fun tableCellFor(
        source: String,
        sourceRange: ProjectionRange,
        inlineIndex: SortedRangeIndex<NativeProjection>,
    ): NativeTableCellModel? {
        if (!sourceRange.isInside(source)) return null
        var start = sourceRange.startOffset
        var end = sourceRange.endOffset
        while (start < end && source[start].isWhitespace()) start += 1
        while (end > start && source[end - 1].isWhitespace()) end -= 1
        val sourceText = source.substring(start, end)
        if (start == end) {
            return NativeTableCellModel(sourceRange, sourceText, emptyList())
        }

        val visibleRange = ProjectionRange(start, end)
        val intersecting = inlineIndex.intersecting(visibleRange)
        if (
            intersecting.any { projection ->
                !projection.sourceRange.isInside(source) ||
                    projection.sourceRange.startOffset < visibleRange.startOffset ||
                    projection.sourceRange.endOffset > visibleRange.endOffset
            }
        ) {
            return null
        }

        val supported = intersecting.filter { it.kind in supportedInlineKinds }
        val links = supported.filter { it.kind == NativeProjectionKind.LINK }
        val linkIsCompositeOrAmbiguous = links.size > 1 || links.any { link ->
            val visible = link.contentRanges.singleOrNull()
            visible == null ||
                !visible.isInside(source) ||
                !visible.isInside(visibleRange) ||
                !visible.isInside(link.sourceRange) ||
                supported.any { other ->
                    other !== link &&
                        other.sourceRange.intersects(visible.startOffset, visible.endOffset)
                }
        }
        val displayRuns = if (
            intersecting.any { it.kind !in supportedInlineKinds } ||
            linkIsCompositeOrAmbiguous
        ) {
            listOf(NativeTableTextRun(sourceText, NativeTableInlineStyle.PLAIN))
        } else {
            inlineRunsFor(source, visibleRange, supported) ?: return null
        }
        return NativeTableCellModel(sourceRange, sourceText, displayRuns)
    }

    private fun inlineRunsFor(
        source: String,
        contentRange: ProjectionRange,
        projections: List<NativeProjection>,
    ): List<NativeTableTextRun>? {
        if (!contentRange.isInside(source)) return null
        if (projections.any { projection ->
                projection.kind !in supportedInlineKinds ||
                    !projection.sourceRange.isInside(contentRange) ||
                    projection.syntaxRanges.isEmpty() ||
                    projection.syntaxRanges.any { syntax ->
                        !syntax.isInside(source) || !syntax.isInside(projection.sourceRange)
                    }
            }) {
            return null
        }
        if (projections.isEmpty()) {
            return listOf(
                NativeTableTextRun(
                    displayTextForTableCell(
                        source.substring(contentRange.startOffset, contentRange.endOffset)
                    ),
                    NativeTableInlineStyle.PLAIN,
                )
            )
        }

        val syntaxRanges = projections.flatMap(NativeProjection::syntaxRanges)
        val runs = mutableListOf<NativeTableTextRun>()
        val buffer = StringBuilder()
        var currentStyle: NativeTableInlineStyle? = null

        fun flush() {
            val style = currentStyle ?: return
            if (buffer.isNotEmpty()) {
                runs += NativeTableTextRun(
                    displayTextForTableCell(buffer.toString()),
                    style,
                )
                buffer.setLength(0)
            }
        }

        for (offset in contentRange.startOffset until contentRange.endOffset) {
            if (syntaxRanges.any { offset >= it.startOffset && offset < it.endOffset }) continue
            val inlineCode = projections.any {
                it.kind == NativeProjectionKind.INLINE_CODE && it.sourceRange.contains(offset)
            }
            val link = projections.any {
                it.kind == NativeProjectionKind.LINK &&
                    it.contentRanges.singleOrNull()?.contains(offset) == true
            }
            val bold = projections.any {
                it.kind == NativeProjectionKind.STRONG && it.sourceRange.contains(offset)
            }
            val italic = projections.any {
                it.kind == NativeProjectionKind.EMPHASIS && it.sourceRange.contains(offset)
            }
            val style = when {
                inlineCode -> NativeTableInlineStyle.INLINE_CODE
                link -> NativeTableInlineStyle.LINK
                bold && italic -> NativeTableInlineStyle.STRONG_EMPHASIS
                bold -> NativeTableInlineStyle.STRONG
                italic -> NativeTableInlineStyle.EMPHASIS
                else -> NativeTableInlineStyle.PLAIN
            }
            if (currentStyle != style) {
                flush()
                currentStyle = style
            }
            buffer.append(source[offset])
        }
        flush()
        return runs.takeIf { it.isNotEmpty() }
    }

    private fun displayTextForTableCell(sourceText: String): String {
        if (!sourceText.contains("\\|")) return sourceText
        return sourceText.replace("\\|", "|")
    }

    private fun tableAlignmentsFor(
        source: String,
        separatorRange: ProjectionRange,
    ): List<NativeTableAlignment>? {
        if (!separatorRange.isInside(source)) return null
        val separator = source.substring(separatorRange.startOffset, separatorRange.endOffset)
        // Validate against the pinned parser's own delimiter grammar, not a second regex.
        val expectedColumns = GitHubTableMarkerProvider.countSecondLineCells(separator)
        if (expectedColumns <= 0) return null
        val cells = separator.split('|')
        val alignments = buildList {
            cells.forEachIndexed { index, cell ->
                if (!cell.isBlank() || index in 1 until cells.lastIndex) {
                    val trimmed = cell.trim()
                    add(
                        when {
                            trimmed.startsWith(':') && trimmed.endsWith(':') -> NativeTableAlignment.CENTER
                            trimmed.endsWith(':') -> NativeTableAlignment.RIGHT
                            else -> NativeTableAlignment.LEFT
                        }
                    )
                }
            }
        }
        return alignments.takeIf { it.size == expectedColumns }
    }

    private fun ProjectionRange.isInside(other: ProjectionRange): Boolean =
        startOffset >= other.startOffset && endOffset <= other.endOffset
}

/**
 * Source-neutral GFM table presentation for one editor.
 *
 * Inactive tables are folded and represented by a native block inlay. Any caret/selection inside
 * the table reveals exact source. A direct left click on the inlay also reveals the authoritative
 * source and places the primary caret at the first parser-proven cell. Screen-reader mode keeps the
 * Markdown source visible and installs no table fold/inlay.
 *
 * IntelliJ Markdown owns a whole-table language fold over the same parser range. MarkFlow never
 * removes, expands, collapses, or otherwise claims that foreign fold. Instead, it partitions the
 * exact table source into two adjacent owned folds that are strictly contained by the platform
 * whole-table fold. This keeps ownership deterministic regardless of which folding owner runs first
 * while still concealing the complete inactive table source for MarkFlow's block presentation.
 */
internal class NativeTablePresentationController(
    private val editor: Editor,
    private val richPresentationEnabled: () -> Boolean = { !ScreenReader.isActive() },
) : Disposable {
    private var currentPlanIdentity: ProjectionSourceIdentity? = null
    private var currentModels = emptyList<NativeTableModel>()
    private val owned = LinkedHashMap<TableKey, OwnedTablePresentation>()
    private var accessibilityFallbacks = 0L
    private var mouseReveals = 0L
    private var disposed = false
    private var postMouseActivityReconciliation: () -> Unit = {}

    private var lastVisibleAreaWidth = editor.scrollingModel.visibleArea.width

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val visibleWidth = event.newRectangle.width
            if (visibleWidth == lastVisibleAreaWidth) return
            lastVisibleAreaWidth = visibleWidth
            updateOwnedGeometry()
        }
    }

    private val fontListener = PropertyChangeListener {
        ApplicationManager.getApplication().invokeLater { updateOwnedGeometry() }
    }

    private fun updateOwnedGeometry() {
        if (disposed || editor.isDisposed) return
        owned.values.forEach { presentation ->
            if (presentation.inlay.isValid) presentation.inlay.update()
        }
    }

    private val mouseListener = object : EditorMouseListener {
        override fun mouseClicked(event: EditorMouseEvent) {
            handleMouseReveal(event)
        }
    }
    private val presentationBatch = NativePresentationBatch(editor)
    private val activityTracker = NativeRangeActivityTracker<TableKey, NativeTableModel>(
        keyOf = TableKey::of,
        rangeOf = NativeTableModel::sourceRange,
        inclusiveEnd = false,
    )

    init {
        ApplicationManager.getApplication().assertIsDispatchThread()
        editor.addEditorMouseListener(mouseListener)
        editor.scrollingModel.addVisibleAreaListener(visibleAreaListener)
        editor.contentComponent.addPropertyChangeListener("font", fontListener)
    }

    internal fun setPostMouseActivityReconciliation(reconciliation: () -> Unit) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        postMouseActivityReconciliation = reconciliation
    }

    fun revokeForSource() {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        currentPlanIdentity = null
        currentModels = emptyList()
        activityTracker.clear()
        clearOwned()
    }

    fun applyPlan(plan: NativeProjectionPlan) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        val nextModels = NativeTableProjectionPlanner.plan(plan)
        val richEnabled = runCatching(richPresentationEnabled).getOrDefault(false)
        val caretActivity = CaretActivitySnapshot.capture(editor)
        presentationBatch.run {
            clearOwned()
            currentPlanIdentity = plan.identity
            currentModels = nextModels
            if (plan.status != ProjectionPlanStatus.READY || currentModels.isEmpty()) {
                activityTracker.clear()
                return@run
            }
            val activeKeys = activityTracker.reset(currentModels, caretActivity, richEnabled)
            if (!richEnabled) {
                accessibilityFallbacks += currentModels.size
                return@run
            }
            currentModels.forEach { model ->
                if (TableKey.of(model) !in activeKeys) installIfCurrent(plan.identity, model)
            }
        }
    }

    fun refreshActivity(
        plan: NativeProjectionPlan,
        caretActivity: CaretActivitySnapshot = CaretActivitySnapshot.capture(editor),
    ) {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (plan.identity != currentPlanIdentity || !matchesCurrentIdentity(plan.identity)) return
        val richEnabled = runCatching(richPresentationEnabled).getOrDefault(false)
        activityTracker.reconcile(
            batch = presentationBatch,
            caretActivity = caretActivity,
            richEnabled = richEnabled,
            hasOwned = owned.isNotEmpty(),
            onDisableRich = ::clearOwned,
            onFullEnable = { activeKeys ->
                currentModels.forEach { model ->
                    val key = TableKey.of(model)
                    if (key in activeKeys) removeOwned(key) else installIfCurrent(plan.identity, model)
                }
            },
            onIncremental = { toActivate, toDeactivate ->
                toActivate.forEach(::removeOwned)
                toDeactivate.forEach { model -> installIfCurrent(plan.identity, model) }
            },
        )
    }

    fun evidenceSnapshot(): NativeTablePresentationEvidence = NativeTablePresentationEvidence(
        planIdentity = currentPlanIdentity,
        tableModels = currentModels.size,
        ownedInlays = owned.values.count { it.inlay.isValid },
        ownedFolds = owned.values.sumOf { presentation -> presentation.folds.count(FoldRegion::isValid) },
        accessibilityFallbacks = accessibilityFallbacks,
        mouseReveals = mouseReveals,
    )

    /**
     * Uses the public EditorMouseEvent inlay identity that IntelliJ computes before dispatch. This
     * avoids re-deriving editor geometry after earlier mouse listeners may have changed folding or
     * inlay state, while still accepting only an owned MarkFlow table renderer.
     */
    internal fun revealTableAt(event: EditorMouseEvent): Boolean {
        if (disposed || editor.isDisposed) return false
        if (event.editor !== editor || event.area != EditorMouseEventArea.EDITING_AREA) return false
        if (event.mouseEvent.button != MouseEvent.BUTTON1) return false
        val renderer = event.inlay?.renderer as? NativeTableInlayRenderer ?: return false
        return reveal(renderer)
    }

    private fun reveal(renderer: NativeTableInlayRenderer): Boolean {
        val key = TableKey(renderer.sourceRange.startOffset, renderer.sourceRange.endOffset)
        val presentation = owned[key] ?: return false
        if (!presentation.inlay.isValid || presentation.inlay.renderer !== renderer) return false
        removeOwned(key)
        activityTracker.markRevealed(key)
        editor.selectionModel.removeSelection()
        editor.caretModel.primaryCaret.moveToOffset(renderer.firstContentOffset)
        mouseReveals += 1
        return true
    }

    /** Exact callback path used by the registered [EditorMouseListener], exposed internally for real-IDE proof. */
    internal fun handleMouseReveal(event: EditorMouseEvent): Boolean {
        val revealed = revealTableAt(event)
        if (revealed) {
            event.consume()
            postMouseActivityReconciliation()
        }
        return revealed
    }

    private fun installIfCurrent(identity: ProjectionSourceIdentity, model: NativeTableModel) {
        if (!isCurrent(identity) || isActive(model)) return
        val key = TableKey.of(model)
        if (
            owned[key]?.let { presentation ->
                presentation.inlay.isValid &&
                    presentation.folds.isNotEmpty() &&
                    presentation.folds.all(FoldRegion::isValid)
            } == true
        ) {
            return
        }
        removeOwned(key)

        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)
        val foldRanges = tableFoldRanges(model, identity.source)
        val installedFolds = mutableListOf<FoldRegion>()
        var foldsInstalled = true
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            for (range in foldRanges) {
                val fold = editor.foldingModel.addFoldRegion(
                    range.startOffset,
                    range.endOffset,
                    ZERO_WIDTH_PLACEHOLDER,
                )
                if (fold == null) {
                    foldsInstalled = false
                    break
                }
                installedFolds += fold
                fold.isExpanded = false
                if (fold.isExpanded) {
                    foldsInstalled = false
                    break
                }
            }
            if (!foldsInstalled) {
                installedFolds.asReversed().forEach { fold ->
                    if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
                }
                installedFolds.clear()
            }
        }
        if (!foldsInstalled || installedFolds.size != foldRanges.size) return

        presentationBatch.afterFolding(onAbort = { removeFolds(installedFolds) }) {
            if (disposed || !isCurrent(identity) || isActive(model) || owned[key] != null) {
                removeFolds(installedFolds)
                return@afterFolding
            }
            val renderer = NativeTableInlayRenderer(editor, model)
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
            owned[key] = OwnedTablePresentation(installedFolds.toList(), inlay)

            neutralityGuard.verifyUnchanged("native table presentation")
        }
    }

    /**
     * Cover the entire table with two owned normal folds while avoiding an exact-range collision
     * with IntelliJ Markdown's whole-table language fold. The tail starts at the final Unicode code
     * point so the split never bisects a UTF-16 surrogate pair.
     */
    private fun tableFoldRanges(model: NativeTableModel, source: String): List<ProjectionRange> {
        val range = model.sourceRange
        check(range.isInside(source))
        val tailStart = Character.offsetByCodePoints(source, range.endOffset, -1)
        check(tailStart > range.startOffset) { "parser-proven table range is too small to partition safely" }
        return listOf(
            ProjectionRange(range.startOffset, tailStart),
            ProjectionRange(tailStart, range.endOffset),
        )
    }

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        currentPlanIdentity == identity && matchesCurrentIdentity(identity)

    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document)

    private fun isActive(model: NativeTableModel): Boolean {
        val range = model.sourceRange
        return editor.caretModel.allCarets.any { caret ->
            range.contains(caret.offset) ||
                (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
        }
    }

    private fun clearOwned() {
        presentationBatch.run {
            completeNativePresentationCleanup(owned.keys.toList(), ::removeOwned)
        }
    }

    private fun removeOwned(key: TableKey) = owned.retireNativeOwnedEntry(key) { presentation ->
        completeNativePresentationDisposal(
            { presentationBatch.disposeInlay(presentation.inlay) },
            { removeFolds(presentation.folds) },
        )
    }

    private fun removeFolds(folds: List<FoldRegion>) = presentationBatch.removeFolds(folds)

    private fun requireAlive() {
        check(!disposed) { "native table presentation controller is disposed" }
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
        editor.contentComponent.removePropertyChangeListener("font", fontListener)
        clearOwned()
        currentModels = emptyList()
        currentPlanIdentity = null
        disposed = true
    }

    private data class TableKey(
        val startOffset: Int,
        val endOffset: Int,
    ) {
        companion object {
            fun of(model: NativeTableModel) = TableKey(model.sourceRange.startOffset, model.sourceRange.endOffset)
        }
    }

    private data class OwnedTablePresentation(
        val folds: List<FoldRegion>,
        val inlay: Inlay<*>,
    )

    companion object {
        private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
    }
}

internal class NativeTableInlayRenderer(
    private val editor: Editor,
    private val model: NativeTableModel,
    private val textWidth: (FontMetrics, String) -> Int = FontMetrics::stringWidth,
) : EditorCustomElementRenderer {
    val sourceRange: ProjectionRange
        get() = model.sourceRange
    val firstContentOffset: Int
        get() = model.firstContentOffset

    private val layoutPolicy = NativePresentationLayoutPolicy(editor)
    private var cachedPreferredKey: PreferredWidthCacheKey? = null
    private var cachedPreferredWidths: List<Int>? = null

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val chrome = layoutPolicy.tableChrome()
        return chrome.gridWidth(columnWidths(chrome))
    }

    override fun calcHeightInPixels(inlay: Inlay<*>): Int =
        layoutPolicy.tableChrome().gridHeight(model.rows.size)

    internal fun rowVerticalBounds(rowIndex: Int, inlayBounds: Rectangle): IntRange? {
        val rowCount = model.rows.size
        if (rowIndex !in 0 until rowCount || inlayBounds.width <= 0) return null
        val chrome = layoutPolicy.tableChrome()
        if (inlayBounds.height != chrome.gridHeight(rowCount)) return null
        val top = inlayBounds.y + chrome.rowHeight * rowIndex
        val bottomExclusive = if (rowIndex == rowCount - 1) {
            inlayBounds.y + inlayBounds.height
        } else {
            top + chrome.rowHeight
        }
        return top until bottomExclusive
    }

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val g2 = g as? Graphics2D ?: return
        val component = editor.contentComponent
        val normalFont = component.font
        val metrics = component.getFontMetrics(normalFont)
        val boldFont = normalFont.deriveFont(Font.BOLD)
        val boldMetrics = component.getFontMetrics(boldFont)
        val chrome = layoutPolicy.tableChrome()
        val columnWidths = columnWidths(chrome, targetRegion.width)
        val rowHeight = chrome.rowHeight
        val foreground = textAttributes.foregroundColor ?: editor.colorsScheme.defaultForeground
        val background = textAttributes.backgroundColor ?: editor.colorsScheme.defaultBackground

        g2.color = background
        g2.fillRect(targetRegion.x, targetRegion.y, targetRegion.width, targetRegion.height)
        g2.color = foreground

        var y = targetRegion.y
        model.rows.forEach { row ->
            var x = targetRegion.x
            row.cells.forEachIndexed { index, cell ->
                val width = columnWidths[index]
                g2.drawRect(x, y, width, rowHeight)
                if (cell.displayRuns.isEmpty()) {
                    x += width
                    return@forEachIndexed
                }
                val baseFont = if (row.header) boldFont else normalFont
                val cellMetrics = if (row.header) boldMetrics else metrics
                val baseline = y + max(cellMetrics.ascent + chrome.baselineInset, (rowHeight + cellMetrics.ascent - cellMetrics.descent) / 2)
                val contentWidth = chrome.contentWidth(width)
                val fullWidth = runsWidth(cell.displayRuns, baseFont)
                val visibleTextWidth = min(fullWidth, contentWidth)
                val startX = alignedTextStartX(
                    cellX = x,
                    cellWidth = width,
                    visibleTextWidth = visibleTextWidth,
                    alignment = model.alignments.getOrElse(index) { NativeTableAlignment.LEFT },
                    chrome = chrome,
                )
                drawRunsClipped(
                    g2 = g2,
                    cell = cell,
                    fullWidth = fullWidth,
                    startX = startX,
                    baseline = baseline,
                    maxWidth = contentWidth,
                    baseFont = baseFont,
                )
                x += width
            }
            y += rowHeight
        }
    }

    internal fun columnWidths(
        chrome: NativeTableChrome = layoutPolicy.tableChrome(),
        measuredGridWidth: Int? = null,
    ): List<Int> {
        val preferred = preferredColumnWidths(chrome)
        val available = measuredGridWidth ?: layoutPolicy.availableContentWidth(chrome.viewportInset) {
            chrome.gridWidth(preferred)
        }
        return chrome.fitColumns(preferred, available)
    }

    private fun preferredColumnWidths(chrome: NativeTableChrome): List<Int> {
        val component = editor.contentComponent
        val normalFont = component.font
        val key = PreferredWidthCacheKey(
            font = normalFont,
            fontRenderContext = component.getFontMetrics(normalFont).fontRenderContext,
            minimumColumnWidth = chrome.minimumColumnWidth,
            maximumColumnWidth = chrome.maximumColumnWidth,
            cellPadding = chrome.cellPadding,
        )
        val cached = cachedPreferredWidths
        if (cached != null && cachedPreferredKey == key) {
            return cached
        }
        val boldFont = normalFont.deriveFont(Font.BOLD)
        val columns = (model.rows.maxOfOrNull { it.cells.size } ?: 1).coerceAtLeast(1)
        val preferred = MutableList(columns) { chrome.minimumColumnWidth }
        model.rows.forEach { row ->
            row.cells.forEachIndexed { index, cell ->
                // Empty cells need only the already-initialized minimum width.
                if (cell.displayRuns.isEmpty()) return@forEachIndexed
                val baseFont = if (row.header) boldFont else normalFont
                val desired = runsWidth(cell.displayRuns, baseFont) + chrome.cellPadding * 2
                preferred[index] = max(preferred[index], min(chrome.maximumColumnWidth, desired))
            }
        }
        val result = preferred.toList()
        cachedPreferredKey = key
        cachedPreferredWidths = result
        return result
    }

    private data class PreferredWidthCacheKey(
        val font: Font,
        val fontRenderContext: FontRenderContext,
        val minimumColumnWidth: Int,
        val maximumColumnWidth: Int,
        val cellPadding: Int,
    )

    private fun runsWidth(runs: List<NativeTableTextRun>, baseFont: Font): Int =
        runs.sumOf { run ->
            val font = styledFont(baseFont, run.style)
            textWidth(editor.contentComponent.getFontMetrics(font), run.text)
        }

    private fun drawRunsClipped(
        g2: Graphics2D,
        cell: NativeTableCellModel,
        fullWidth: Int,
        startX: Int,
        baseline: Int,
        maxWidth: Int,
        baseFont: Font,
    ) {
        val runs = cell.displayRuns
        if (runs.isEmpty() || maxWidth <= 0) return
        var x = startX
        var remaining = maxWidth
        val ellipsis = "…"
        val ellipsisWidth = textWidth(editor.contentComponent.getFontMetrics(baseFont), ellipsis)
        val clip = fullWidth > maxWidth
        val textBudget = if (clip) max(0, maxWidth - ellipsisWidth) else maxWidth

        var keptLength = if (clip) {
            // Graphemes can straddle Markdown style runs, but their advance
            // must be measured as the same styled slices we actually paint.
            fitNativeTableRuns(cell, textBudget) { run, text ->
                val font = styledFont(baseFont, run.style)
                textWidth(editor.contentComponent.getFontMetrics(font), text)
            }
        } else {
            runs.sumOf { it.text.length }
        }
        for (run in runs) {
            if (keptLength == 0) break
            val font = styledFont(baseFont, run.style)
            val metrics = editor.contentComponent.getFontMetrics(font)
            val rendered = run.text.take(keptLength)
            keptLength -= rendered.length
            if (rendered.isNotEmpty()) {
                val drawn = textWidth(metrics, rendered)
                val baseForeground = g2.color
                if (run.style == NativeTableInlineStyle.INLINE_CODE) {
                    g2.color = Color(
                        baseForeground.red,
                        baseForeground.green,
                        baseForeground.blue,
                        INLINE_CODE_BACKGROUND_ALPHA,
                    )
                    g2.fillRect(
                        x,
                        baseline - metrics.ascent,
                        drawn,
                        metrics.height,
                    )
                    g2.color = baseForeground
                }

                val linkAttributes = if (run.style == NativeTableInlineStyle.LINK) {
                    editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR)
                } else {
                    null
                }
                g2.color = linkAttributes?.foregroundColor ?: baseForeground
                g2.font = font
                g2.drawString(rendered, x, baseline)
                if (run.style == NativeTableInlineStyle.LINK) {
                    paintLinkEffect(
                        g2 = g2,
                        attributes = linkAttributes,
                        startX = x,
                        baseline = baseline,
                        width = drawn,
                    )
                }
                g2.color = baseForeground
                x += drawn
                remaining -= drawn
            }
        }
        if (clip && remaining >= ellipsisWidth) {
            g2.font = baseFont
            g2.drawString(ellipsis, x, baseline)
        }
        g2.font = baseFont
    }

    private fun styledFont(baseFont: Font, style: NativeTableInlineStyle): Font {
        val targetStyle = baseFont.style or style.fontMask
        return if (targetStyle == baseFont.style) baseFont else baseFont.deriveFont(targetStyle)
    }

    internal fun alignedTextStartX(
        cellX: Int,
        cellWidth: Int,
        visibleTextWidth: Int,
        alignment: NativeTableAlignment,
        chrome: NativeTableChrome = layoutPolicy.tableChrome(),
    ): Int {
        val contentWidth = chrome.contentWidth(cellWidth)
        val boundedTextWidth = min(max(0, visibleTextWidth), contentWidth)
        return when (alignment) {
            NativeTableAlignment.LEFT -> cellX + chrome.cellPadding
            NativeTableAlignment.CENTER ->
                cellX + chrome.cellPadding + (contentWidth - boundedTextWidth) / 2
            NativeTableAlignment.RIGHT ->
                cellX + cellWidth - chrome.cellPadding - boundedTextWidth
        }
    }

    private fun paintLinkEffect(
        g2: Graphics2D,
        attributes: TextAttributes?,
        startX: Int,
        baseline: Int,
        width: Int,
    ) {
        val effectName = attributes?.effectType?.toString() ?: return
        if (effectName != "LINE_UNDERSCORE" && effectName != "BOLD_LINE_UNDERSCORE") return

        val foreground = g2.color
        g2.color = attributes.effectColor ?: attributes.foregroundColor ?: foreground
        g2.drawLine(startX, baseline + 1, startX + width, baseline + 1)
        if (effectName == "BOLD_LINE_UNDERSCORE") {
            g2.drawLine(startX, baseline + 2, startX + width, baseline + 2)
        }
        g2.color = foreground
    }

    companion object {
        private const val INLINE_CODE_BACKGROUND_ALPHA = 24
    }
}

internal fun fitNativeTableRuns(
    cell: NativeTableCellModel,
    budget: Int,
    measure: (NativeTableTextRun, String) -> Int,
): Int {
    val runs = cell.displayRuns
    if (runs.isEmpty() || budget <= 0) return 0
    if (runs.size == 1) {
        val run = runs.single()
        return fitNativeTablePrefix(run.text, budget) { measure(run, it) }.length
    }
    return fitNativeTablePrefix(cell.displayText, budget) { prefix ->
        var remaining = prefix.length
        var width = 0
        for (run in runs) {
            if (remaining == 0) break
            val slice = run.text.take(remaining)
            width += measure(run, slice)
            remaining -= slice.length
        }
        width
    }.length
}

private val tableGraphemePattern = Pattern.compile("\\X")

internal fun fitNativeTablePrefix(text: String, budget: Int, measure: (String) -> Int): String {
    if (budget <= 0 || text.isEmpty()) return ""
    val graphemes = tableGraphemePattern.matcher(text)
    val ends = mutableListOf(0)
    var fit = 0
    var probe = 1
    // Find the first measured overflow by scanning only from the visible
    // prefix outward; do not segment the entire source for a narrow repaint.
    while (graphemes.find()) {
        val end = graphemes.end()
        ends.add(end)
        if (end < probe && end < text.length) continue
        if (measure(text.substring(0, end)) > budget) break
        fit = ends.lastIndex
        if (end == text.length) return text
        probe = end + min(end, text.length - end)
    }
    // Contextual shaping can produce nonmonotone widths. Keep only a known-fit
    // prefix and do not split a user-perceived character at a clipping boundary.
    // Do not scan distant suffixes for a potentially wider fitting prefix.
    var overflow = ends.lastIndex
    while (overflow - fit > 1) {
        val middle = fit + (overflow - fit) / 2
        if (measure(text.substring(0, ends[middle])) <= budget) {
            fit = middle
        } else {
            overflow = middle
        }
    }
    return text.substring(0, ends[fit])
}
