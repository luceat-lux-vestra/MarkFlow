package com.algorist.markflow.editor.native

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import java.awt.Color
import java.awt.Font
import java.util.LinkedHashMap
import java.util.TreeMap

internal data class NativeOrdinaryPresentationEvidence(
    val inlineHighlighters: Int,
    val inlineFolds: Int,
    val inlineCollapsedFolds: Int,
    val blockHighlighters: Int,
    val blockSyntaxFolds: Int,
    val blockSyntaxCollapsedFolds: Int,
    val headingModels: Int,
    val headingInlays: Int,
    val headingFolds: Int,
    val headingFullyConcealed: Int,
    val headingLevels: List<Int>,
    val blockQuoteModels: Int,
    val blockQuoteInlays: Int,
    val blockQuoteFolds: Int,
    val blockQuoteFullyConcealed: Int,
    val fencedCodeModels: Int,
    val fencedCodeInlays: Int,
    val fencedCodeFolds: Int,
    val fencedCodeFullyConcealed: Int,
    val fencedCodeInfos: List<String>,
    val indentedCodeModels: Int,
    val indentedCodeInlays: Int,
    val indentedCodeFolds: Int,
    val indentedCodeFullyConcealed: Int,
    val listModels: Int,
    val listRows: Int,
    val listInlays: Int,
    val listFolds: Int,
    val listFullyConcealed: Int,
    val listMaxDepth: Int,
    val listDepths: List<Int>,
    val listMarkers: List<String>,
    val taskRows: Int,
    val checkedTasks: Int,
    val taskToggles: Long,
) {
    val blockFolds: Int
        get() = blockSyntaxFolds + headingFolds + blockQuoteFolds + fencedCodeFolds + indentedCodeFolds + listFolds

    val blockCollapsedFolds: Int
        get() = blockSyntaxCollapsedFolds + headingFolds + blockQuoteFolds + fencedCodeFolds + indentedCodeFolds + listFolds

    val ownedHighlighters: Int
        get() = inlineHighlighters + blockHighlighters

    val ownedFolds: Int
        get() = inlineFolds + blockFolds

    val collapsedFolds: Int
        get() = inlineCollapsedFolds + blockCollapsedFolds
}

/**
 * Ordinary-Markdown presentation boundary for #312.
 *
 * Inline and block syntax have independent ownership while this coordinator preserves the previous
 * projection-order application and single folding-batch semantics. Richer block presentation can
 * therefore evolve without coupling heading/list/quote behavior to lightweight inline syntax.
 */
internal class NativeOrdinaryPresentationController(
    private val editor: Editor,
    postMouseActivityReconciliation: () -> Unit = {},
) : Disposable {
    private val inline = NativeInlinePresentationController(editor)
    private val block = NativeBlockPresentationController(editor)
    private val headings = NativeHeadingPresentationController(
        editor,
        postMouseActivityReconciliation = postMouseActivityReconciliation,
    )
    private val blockQuotes = NativeBlockQuotePresentationController(editor, postMouseActivityReconciliation)
    private val fencedCodes = NativeFencedCodePresentationController(editor, postMouseActivityReconciliation)
    private val indentedCodes = NativeIndentedCodePresentationController(editor, postMouseActivityReconciliation)
    private val lists = NativeListPresentationController(editor, postMouseActivityReconciliation)
    private var currentPlan: NativeProjectionPlan? = null
    private var cachedSubPlans: DerivedOrdinarySubPlans? = null
    internal var derivedSubPlanComputationsForTest: Int = 0
        private set

    internal fun cachedSubPlansIdentityForTest(): Any? = cachedSubPlans
    private var currentRichPresentationEnabled = false
    private var lastAppliedOrdinaryPlan: NativeProjectionPlan? = null
    private var lastAppliedOrdinaryRich = false
    private var ordinaryFoldsReconciled = false
    private var activeOrdinaryIndices: Set<Int> = emptySet()
    private var lastVisibleAreaWidth = editor.scrollingModel.visibleArea.width
    private var disposed = false

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val width = event.newRectangle.width
            if (width == lastVisibleAreaWidth) return
            lastVisibleAreaWidth = width
            val plan = currentPlan ?: return
            if (!currentRichPresentationEnabled ||
                plan.status != ProjectionPlanStatus.READY ||
                !plan.identity.matchesDocument(editor.document)
            ) return

            // Fold placeholders are immutable. Rebuild source-neutral ordinary folds so
            // width-relative thematic rules converge with the current editor viewport.
            clearFolds()
            refreshActivity(plan, richPresentationEnabled = true)
        }
    }

    init {
        ApplicationManager.getApplication().assertIsDispatchThread()
        editor.scrollingModel.addVisibleAreaListener(visibleAreaListener)
    }

    fun clearPresentation() {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        currentPlan = null
        cachedSubPlans = null
        currentRichPresentationEnabled = false
        lastAppliedOrdinaryPlan = null
        lastAppliedOrdinaryRich = false
        ordinaryFoldsReconciled = false
        activeOrdinaryIndices = emptySet()
        completeNativePresentationDisposal(
            { inline.clearHighlighters() },
            { block.clearHighlighters() },
            { headings.clearPresentation() },
            { blockQuotes.clearPresentation() },
            { fencedCodes.clearPresentation() },
            { indentedCodes.clearPresentation() },
            { lists.clearPresentation() },
            { clearFolds() },
        )
    }

    fun applyPlan(plan: NativeProjectionPlan, richPresentationEnabled: Boolean) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        currentPlan = plan
        currentRichPresentationEnabled = richPresentationEnabled
        val subPlans = derivedSubPlansFor(plan)
        val caretActivity = CaretActivitySnapshot.capture(editor)
        if (plan.status == ProjectionPlanStatus.READY && richPresentationEnabled) {
            val activeIndices = caretActivity.queryActive(subPlans.ordinaryIndex)
                .mapTo(LinkedHashSet()) { it.index }
            installRangeHighlighters(subPlans.ordinaryProjections, activeIndices)
            reconcileSyntaxFolds(plan, subPlans, activeIndices)
            lastAppliedOrdinaryPlan = plan
            lastAppliedOrdinaryRich = true
            ordinaryFoldsReconciled = true
            activeOrdinaryIndices = activeIndices
        } else {
            lastAppliedOrdinaryPlan = plan
            lastAppliedOrdinaryRich = richPresentationEnabled
            ordinaryFoldsReconciled = false
            activeOrdinaryIndices = emptySet()
        }
        headings.applyPlan(subPlans.headingPlan, richPresentationEnabled)
        blockQuotes.applyPlan(plan, richPresentationEnabled, precomputedModels = subPlans.blockQuoteModels)
        fencedCodes.applyPlan(subPlans.fencedCodePlan, richPresentationEnabled)
        indentedCodes.applyPlan(subPlans.indentedCodePlan, richPresentationEnabled)
        lists.applyPlan(subPlans.listPlan, richPresentationEnabled)
    }

    fun refreshActivity(
        plan: NativeProjectionPlan,
        richPresentationEnabled: Boolean,
        caretActivity: CaretActivitySnapshot = CaretActivitySnapshot.capture(editor),
    ) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        currentPlan = plan
        currentRichPresentationEnabled = richPresentationEnabled
        val subPlans = derivedSubPlansFor(plan)
        val canIncrementallyUpdate = plan === lastAppliedOrdinaryPlan &&
            richPresentationEnabled &&
            lastAppliedOrdinaryRich &&
            ordinaryFoldsReconciled &&
            plan.status == ProjectionPlanStatus.READY
        if (canIncrementallyUpdate) {
            applyIncrementalOrdinaryActivity(plan, subPlans, caretActivity)
        } else {
            applyFullOrdinaryActivity(plan, subPlans, richPresentationEnabled, caretActivity)
        }
        headings.refreshActivity(subPlans.headingPlan, richPresentationEnabled, caretActivity)
        blockQuotes.refreshActivity(plan, richPresentationEnabled, caretActivity)
        fencedCodes.refreshActivity(subPlans.fencedCodePlan, richPresentationEnabled, caretActivity)
        indentedCodes.refreshActivity(subPlans.indentedCodePlan, richPresentationEnabled, caretActivity)
        lists.refreshActivity(subPlans.listPlan, richPresentationEnabled, caretActivity)
    }

    private fun applyIncrementalOrdinaryActivity(
        plan: NativeProjectionPlan,
        subPlans: DerivedOrdinarySubPlans,
        caretActivity: CaretActivitySnapshot,
    ) {
        val nextActive = caretActivity.queryActive(subPlans.ordinaryIndex)
            .mapTo(LinkedHashSet()) { it.index }
        val deactivated = activeOrdinaryIndices.filter { it !in nextActive }
        val activated = nextActive.filter { it !in activeOrdinaryIndices }
        if (deactivated.isNotEmpty() || activated.isNotEmpty()) {
            applyIncrementalHighlighters(subPlans, activated, deactivated, nextActive)
            applyIncrementalFolds(plan, subPlans, activated, deactivated, nextActive)
        }
        // Commit activeOrdinaryIndices only after highlighter and fold mutations succeed.
        activeOrdinaryIndices = nextActive
    }

    private fun applyIncrementalHighlighters(
        subPlans: DerivedOrdinarySubPlans,
        activated: List<Int>,
        deactivated: List<Int>,
        nextActive: Set<Int>,
    ) {
        for (index in activated) {
            inline.removeHighlighterFor(index)
            block.removeHighlighterFor(index)
        }
        for (index in deactivated) {
            val projection = subPlans.ordinaryProjections[index]
            inline.installHighlighterIfSupported(index, projection, active = false)
            block.installHighlighterIfSupported(index, projection, active = false)
        }
        val changedFontRanges = (activated + deactivated).mapNotNull { index ->
            val projection = subPlans.ordinaryProjections[index]
            projection.sourceRange.takeIf {
                projection.kind == NativeProjectionKind.EMPHASIS ||
                    projection.kind == NativeProjectionKind.STRONG
            }
        }
        if (changedFontRanges.isNotEmpty()) {
            inline.reconcileComposedFontHighlighters(
                changedFontRanges,
                subPlans.fontProjectionIndex,
                nextActive,
            )
        }
    }

    private fun applyIncrementalFolds(
        plan: NativeProjectionPlan,
        subPlans: DerivedOrdinarySubPlans,
        activated: List<Int>,
        deactivated: List<Int>,
        nextActive: Set<Int>,
    ) {
        val changedFolds = buildList {
            for (index in activated) subPlans.foldsByProjectionIndex[index]?.let(::addAll)
            for (index in deactivated) subPlans.foldsByProjectionIndex[index]?.let(::addAll)
        }
        if (changedFolds.isEmpty()) return
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            for (entry in changedFolds) {
                entry.owner.reconcileFoldInBatch(
                    entry.projection,
                    entry.range,
                    plan.identity.source,
                    active = entry.projectionIndex in nextActive,
                )
            }
        }
    }

    private fun applyFullOrdinaryActivity(
        plan: NativeProjectionPlan,
        subPlans: DerivedOrdinarySubPlans,
        richPresentationEnabled: Boolean,
        caretActivity: CaretActivitySnapshot,
    ) {
        inline.clearHighlighters()
        block.clearHighlighters()
        if (plan.status == ProjectionPlanStatus.READY && richPresentationEnabled) {
            val activeIndices = caretActivity.queryActive(subPlans.ordinaryIndex)
                .mapTo(LinkedHashSet()) { it.index }
            installRangeHighlighters(subPlans.ordinaryProjections, activeIndices)
            reconcileSyntaxFolds(plan, subPlans, activeIndices)
            lastAppliedOrdinaryPlan = plan
            lastAppliedOrdinaryRich = true
            ordinaryFoldsReconciled = true
            activeOrdinaryIndices = activeIndices
        } else {
            clearFolds()
            lastAppliedOrdinaryPlan = plan
            lastAppliedOrdinaryRich = richPresentationEnabled
            ordinaryFoldsReconciled = false
            activeOrdinaryIndices = emptySet()
        }
    }

    private fun derivedSubPlansFor(plan: NativeProjectionPlan): DerivedOrdinarySubPlans {
        val cached = cachedSubPlans
        if (cached != null && cached.sourcePlan === plan) return cached
        derivedSubPlanComputationsForTest += 1
        val blockQuoteModels = NativeBlockQuoteProjectionPlanner.plan(plan)
        val blockQuoteSourceRanges = NativeBlockQuoteProjectionPlanner.sourceRanges(plan)
        val listPlan = plan.withoutProjectionsInside(blockQuoteModels.map(NativeBlockQuoteModel::sourceRange))
        val listSourceRanges = NativeListProjectionPlanner.sourceRanges(listPlan)
        val fencedCodePlan = plan.withoutProjectionsInside(listSourceRanges + blockQuoteSourceRanges)
        val fencedCodeSourceRanges = NativeFencedCodeProjectionPlanner.sourceRanges(fencedCodePlan)
        val indentedCodePlan = plan.withoutProjectionsInside(
            listSourceRanges + blockQuoteSourceRanges + fencedCodeSourceRanges
        )
        val indentedCodeSourceRanges = NativeIndentedCodeProjectionPlanner.sourceRanges(indentedCodePlan)
        val headingPlan = plan.withoutProjectionsInside(
            listSourceRanges + blockQuoteSourceRanges + fencedCodeSourceRanges + indentedCodeSourceRanges
        )
        val exactSourceRanges = NativeHeadingProjectionPlanner.unsupportedSourceRanges(headingPlan) +
            blockQuoteSourceRanges +
            fencedCodeSourceRanges +
            indentedCodeSourceRanges +
            listSourceRanges
        val ordinaryProjections = if (exactSourceRanges.isEmpty() || plan.projections.isEmpty()) {
            plan.projections
        } else {
            val filter = ContainedRangeFilter(exactSourceRanges)
            plan.projections.filterNot { filter.contains(it.sourceRange) }
        }
        val indexedOrdinary = ordinaryProjections.mapIndexed { index, projection ->
            IndexedOrdinaryProjection(index, projection)
        }
        val ordinaryIndex = SortedRangeIndex(indexedOrdinary) { it.projection.sourceRange }
        val fontProjections = indexedOrdinary.filter {
            it.projection.kind == NativeProjectionKind.EMPHASIS ||
                it.projection.kind == NativeProjectionKind.STRONG
        }
        val fontProjectionIndex = if (fontProjections.isEmpty()) {
            SortedRangeIndex.empty()
        } else {
            SortedRangeIndex(fontProjections) { it.projection.sourceRange }
        }
        val desiredByKey = LinkedHashMap<FoldKey, FoldEntry>()
        for (item in indexedOrdinary) {
            val owner = foldOwner(item.projection.kind) ?: continue
            for (range in presentationFoldRanges(item.projection, plan.identity.source)) {
                desiredByKey[FoldKey(range.startOffset, range.endOffset)] =
                    FoldEntry(owner, item.projection, range, item.index)
            }
        }
        val desiredFolds = desiredByKey.values.toList()
        val inlineFoldKeys = desiredByKey.filterValues { it.owner === inline }.keys
        val blockFoldKeys = desiredByKey.filterValues { it.owner === block }.keys
        val foldsByProjectionIndex = desiredFolds.groupBy(FoldEntry::projectionIndex)
        return DerivedOrdinarySubPlans(
            sourcePlan = plan,
            blockQuoteModels = blockQuoteModels,
            listPlan = listPlan,
            fencedCodePlan = fencedCodePlan,
            indentedCodePlan = indentedCodePlan,
            headingPlan = headingPlan,
            ordinaryProjections = ordinaryProjections,
            ordinaryIndex = ordinaryIndex,
            fontProjectionIndex = fontProjectionIndex,
            desiredFolds = desiredFolds,
            inlineFoldKeys = inlineFoldKeys,
            blockFoldKeys = blockFoldKeys,
            foldsByProjectionIndex = foldsByProjectionIndex,
        ).also { cachedSubPlans = it }
    }

    private data class DerivedOrdinarySubPlans(
        val sourcePlan: NativeProjectionPlan,
        val blockQuoteModels: List<NativeBlockQuoteModel>,
        val listPlan: NativeProjectionPlan,
        val fencedCodePlan: NativeProjectionPlan,
        val indentedCodePlan: NativeProjectionPlan,
        val headingPlan: NativeProjectionPlan,
        val ordinaryProjections: List<NativeProjection>,
        val ordinaryIndex: SortedRangeIndex<IndexedOrdinaryProjection>,
        val fontProjectionIndex: SortedRangeIndex<IndexedOrdinaryProjection>,
        val desiredFolds: List<FoldEntry>,
        val inlineFoldKeys: Set<FoldKey>,
        val blockFoldKeys: Set<FoldKey>,
        val foldsByProjectionIndex: Map<Int, List<FoldEntry>>,
    )

    fun visualStructureListGeometryEvidence(): String = lists.visualStructureGeometryEvidence()

    fun headingPilotEvidenceSnapshot(): NativeHeadingPresentationEvidence = headings.evidenceSnapshot()

    fun evidenceSnapshot(): NativeOrdinaryPresentationEvidence {
        val inlineEvidence = inline.evidenceSnapshot()
        val blockEvidence = block.evidenceSnapshot()
        val headingEvidence = headings.evidenceSnapshot()
        val blockQuoteEvidence = blockQuotes.evidenceSnapshot()
        val fencedCodeEvidence = fencedCodes.evidenceSnapshot()
        val indentedCodeEvidence = indentedCodes.evidenceSnapshot()
        val listEvidence = lists.evidenceSnapshot()
        return NativeOrdinaryPresentationEvidence(
            inlineHighlighters = inlineEvidence.highlighters,
            inlineFolds = inlineEvidence.folds,
            inlineCollapsedFolds = inlineEvidence.collapsedFolds,
            blockHighlighters = blockEvidence.highlighters,
            blockSyntaxFolds = blockEvidence.folds,
            blockSyntaxCollapsedFolds = blockEvidence.collapsedFolds,
            headingModels = headingEvidence.models,
            headingInlays = headingEvidence.ownedInlays,
            headingFolds = headingEvidence.ownedFolds,
            headingFullyConcealed = headingEvidence.fullyConcealed,
            headingLevels = headingEvidence.levels,
            blockQuoteModels = blockQuoteEvidence.models,
            blockQuoteInlays = blockQuoteEvidence.ownedInlays,
            blockQuoteFolds = blockQuoteEvidence.ownedFolds,
            blockQuoteFullyConcealed = blockQuoteEvidence.fullyConcealed,
            fencedCodeModels = fencedCodeEvidence.models,
            fencedCodeInlays = fencedCodeEvidence.ownedInlays,
            fencedCodeFolds = fencedCodeEvidence.ownedFolds,
            fencedCodeFullyConcealed = fencedCodeEvidence.fullyConcealed,
            fencedCodeInfos = fencedCodeEvidence.infos,
            indentedCodeModels = indentedCodeEvidence.models,
            indentedCodeInlays = indentedCodeEvidence.ownedInlays,
            indentedCodeFolds = indentedCodeEvidence.ownedFolds,
            indentedCodeFullyConcealed = indentedCodeEvidence.fullyConcealed,
            listModels = listEvidence.models,
            listRows = listEvidence.rows,
            listInlays = listEvidence.ownedInlays,
            listFolds = listEvidence.ownedFolds,
            listFullyConcealed = listEvidence.fullyConcealed,
            listMaxDepth = listEvidence.maxDepth,
            listDepths = listEvidence.depths,
            listMarkers = listEvidence.markers,
            taskRows = listEvidence.taskRows,
            checkedTasks = listEvidence.checkedTasks,
            taskToggles = listEvidence.taskToggles,
        )
    }

    private fun installRangeHighlighters(
        ordinaryProjections: List<NativeProjection>,
        activeIndices: Set<Int>,
    ) {
        ordinaryProjections.forEachIndexed { index, projection ->
            val active = index in activeIndices
            inline.installHighlighterIfSupported(index, projection, active)
            block.installHighlighterIfSupported(index, projection, active)
        }
        inline.installComposedFontHighlighters(ordinaryProjections, activeIndices)
    }

    /**
     * Preserve the old global desired-fold ordering and one folding batch while keeping ownership
     * maps separate. Exact-range duplicates across layers retain the previous last-entry-wins
     * desired-map semantics before platform fold coexistence is checked.
     */
    private fun reconcileSyntaxFolds(
        plan: NativeProjectionPlan,
        subPlans: DerivedOrdinarySubPlans,
        activeIndices: Set<Int>,
    ) {
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            inline.removeObsoleteFoldsInBatch(subPlans.inlineFoldKeys)
            block.removeObsoleteFoldsInBatch(subPlans.blockFoldKeys)
            subPlans.desiredFolds.forEach { entry ->
                entry.owner.reconcileFoldInBatch(
                    entry.projection,
                    entry.range,
                    plan.identity.source,
                    active = entry.projectionIndex in activeIndices,
                )
            }
        }
    }

    private fun foldOwner(kind: NativeProjectionKind): NativeOrdinaryPresentationLayerController? = when {
        inline.supportsFold(kind) -> inline
        block.supportsFold(kind) -> block
        else -> null
    }

    private fun presentationFoldRanges(
        projection: NativeProjection,
        source: String,
    ): List<ProjectionRange> = when (projection.kind) {
        NativeProjectionKind.REFERENCE_DEFINITION ->
            if (referenceDefinitionPlaceholderOrNull(projection, source) != null) {
                listOf(projection.sourceRange)
            } else {
                emptyList()
            }
        NativeProjectionKind.THEMATIC_BREAK -> {
            // Keep the rule's following blank separator outside the fold. A fold placeholder
            // occupies its own visual line; consuming the separator can collapse the following
            // native block inlay onto that same line and render later content above the rule.
            // Adjacent native blocks compact their own trailing separators independently.
            listOf(projection.sourceRange)
        }
        else -> projection.syntaxRanges
    }

    private fun clearFolds() {
        ordinaryFoldsReconciled = false
        if (editor.isDisposed) {
            inline.dropFoldOwnership()
            block.dropFoldOwnership()
            return
        }
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            completeNativePresentationDisposal(
                { inline.clearFoldsInBatch() },
                { block.clearFoldsInBatch() },
            )
        }
    }

    private fun requireAlive() {
        check(!disposed) { "ordinary Markdown presentation controller is disposed" }
        check(!editor.isDisposed) { "native editor is disposed" }
    }

    override fun dispose() {
        if (disposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        disposed = true
        currentPlan = null
        cachedSubPlans = null
        lastAppliedOrdinaryPlan = null
        lastAppliedOrdinaryRich = false
        ordinaryFoldsReconciled = false
        activeOrdinaryIndices = emptySet()
        cachedSubPlans = null
        currentRichPresentationEnabled = false
        completeNativePresentationDisposal(
            { editor.scrollingModel.removeVisibleAreaListener(visibleAreaListener) },
            { inline.clearHighlighters() },
            { block.clearHighlighters() },
            { headings.dispose() },
            { blockQuotes.dispose() },
            { fencedCodes.dispose() },
            { indentedCodes.dispose() },
            { lists.dispose() },
            { clearFolds() },
        )
    }
}

private interface NativeOrdinaryPresentationLayerController {
    fun supportsFold(kind: NativeProjectionKind): Boolean

    fun installHighlighterIfSupported(index: Int, projection: NativeProjection, active: Boolean)

    fun removeHighlighterFor(index: Int)

    fun removeObsoleteFoldsInBatch(desiredKeys: Set<FoldKey>)

    fun reconcileFoldInBatch(
        projection: NativeProjection,
        range: ProjectionRange,
        source: String,
        active: Boolean,
    )

    fun clearHighlighters()

    fun clearFoldsInBatch()

    fun dropFoldOwnership()

    fun evidenceSnapshot(): NativeSyntaxPresentationEvidence
}

private class NativeInlinePresentationController(
    editor: Editor,
) : NativeOrdinaryPresentationLayerController {
    private val owner = NativeSyntaxPresentationOwner(
        editor = editor,
        highlightKinds = setOf(
            NativeProjectionKind.EMPHASIS,
            NativeProjectionKind.STRONG,
            NativeProjectionKind.STRIKETHROUGH,
            NativeProjectionKind.INLINE_CODE,
            NativeProjectionKind.LINK,
        ),
        foldableKinds = setOf(
            NativeProjectionKind.EMPHASIS,
            NativeProjectionKind.STRONG,
            NativeProjectionKind.STRIKETHROUGH,
            NativeProjectionKind.LINK,
            NativeProjectionKind.INLINE_CODE,
            NativeProjectionKind.HARD_LINE_BREAK,
        ),
        keyFor = ::inlineKeyFor,
        placeholderFor = { _, _, _ -> ZERO_WIDTH_PLACEHOLDER },
        attributesFor = { kind -> inlineSemanticAttributes(editor, kind) },
    )

    override fun supportsFold(kind: NativeProjectionKind): Boolean = owner.supportsFold(kind)

    override fun installHighlighterIfSupported(index: Int, projection: NativeProjection, active: Boolean) =
        owner.installHighlighterIfSupported(index, projection, active)

    override fun removeHighlighterFor(index: Int) = owner.removeHighlighterFor(index)

    fun installComposedFontHighlighters(projections: List<NativeProjection>, activeIndices: Set<Int>) {
        owner.installComposedFontHighlighters(projections, activeIndices)
    }

    fun reconcileComposedFontHighlighters(
        changedFontRanges: List<ProjectionRange>,
        fontIndex: SortedRangeIndex<IndexedOrdinaryProjection>,
        activeIndices: Set<Int>,
    ) {
        owner.reconcileComposedFontHighlighters(changedFontRanges, fontIndex, activeIndices)
    }

    override fun removeObsoleteFoldsInBatch(desiredKeys: Set<FoldKey>) =
        owner.removeObsoleteFoldsInBatch(desiredKeys)

    override fun reconcileFoldInBatch(
        projection: NativeProjection,
        range: ProjectionRange,
        source: String,
        active: Boolean,
    ) = owner.reconcileFoldInBatch(projection, range, source, active)

    override fun clearHighlighters() = owner.clearHighlighters()

    override fun clearFoldsInBatch() = owner.clearFoldsInBatch()

    override fun dropFoldOwnership() = owner.dropFoldOwnership()

    override fun evidenceSnapshot(): NativeSyntaxPresentationEvidence = owner.evidenceSnapshot()
}

private class NativeBlockPresentationController(
    editor: Editor,
) : NativeOrdinaryPresentationLayerController {
    private val owner = NativeSyntaxPresentationOwner(
        editor = editor,
        highlightKinds = setOf(
            NativeProjectionKind.BLOCK_QUOTE,
            NativeProjectionKind.CODE_FENCE,
            NativeProjectionKind.THEMATIC_BREAK,
        ),
        foldableKinds = setOf(
            NativeProjectionKind.LIST_ITEM,
            NativeProjectionKind.BLOCK_QUOTE,
            NativeProjectionKind.CODE_FENCE,
            NativeProjectionKind.THEMATIC_BREAK,
            NativeProjectionKind.REFERENCE_DEFINITION,
        ),
        keyFor = ::blockKeyFor,
        placeholderFor = { projection, range, source ->
            blockPlaceholderFor(editor, projection, range, source)
        },
    )

    override fun supportsFold(kind: NativeProjectionKind): Boolean = owner.supportsFold(kind)

    override fun installHighlighterIfSupported(index: Int, projection: NativeProjection, active: Boolean) =
        owner.installHighlighterIfSupported(index, projection, active)

    override fun removeHighlighterFor(index: Int) = owner.removeHighlighterFor(index)

    override fun removeObsoleteFoldsInBatch(desiredKeys: Set<FoldKey>) =
        owner.removeObsoleteFoldsInBatch(desiredKeys)

    override fun reconcileFoldInBatch(
        projection: NativeProjection,
        range: ProjectionRange,
        source: String,
        active: Boolean,
    ) = owner.reconcileFoldInBatch(projection, range, source, active)

    override fun clearHighlighters() = owner.clearHighlighters()

    override fun clearFoldsInBatch() = owner.clearFoldsInBatch()

    override fun dropFoldOwnership() = owner.dropFoldOwnership()

    override fun evidenceSnapshot(): NativeSyntaxPresentationEvidence = owner.evidenceSnapshot()
}

private data class NativeSyntaxPresentationEvidence(
    val highlighters: Int,
    val folds: Int,
    val collapsedFolds: Int,
)

private data class FoldKey(
    val startOffset: Int,
    val endOffset: Int,
)

private data class IndexedOrdinaryProjection(
    val index: Int,
    val projection: NativeProjection,
)

private data class FoldEntry(
    val owner: NativeOrdinaryPresentationLayerController,
    val projection: NativeProjection,
    val range: ProjectionRange,
    val projectionIndex: Int,
)

private class NativeSyntaxPresentationOwner(
    private val editor: Editor,
    private val highlightKinds: Set<NativeProjectionKind>,
    private val foldableKinds: Set<NativeProjectionKind>,
    private val keyFor: (NativeProjectionKind) -> TextAttributesKey,
    private val placeholderFor: (NativeProjection, ProjectionRange, String) -> String,
    private val attributesFor: (NativeProjectionKind) -> TextAttributes? = { null },
) {
    private data class ComposedHighlighterEntry(
        val range: ProjectionRange,
        val highlighter: RangeHighlighter,
    )

    private val highlightersByIndex = LinkedHashMap<Int, List<RangeHighlighter>>()
    private val composedHighlighters = TreeMap<Int, ComposedHighlighterEntry>()
    private val folds = LinkedHashMap<FoldKey, FoldRegion>()

    fun supportsFold(kind: NativeProjectionKind): Boolean = kind in foldableKinds

    fun installHighlighterIfSupported(index: Int, projection: NativeProjection, active: Boolean) {
        if (projection.kind !in highlightKinds || active) return
        if (highlightersByIndex.containsKey(index)) return
        val ranges = when (projection.kind) {
            NativeProjectionKind.LINK -> {
                check(projection.contentRanges.size == 1) {
                    "maintained link projection must expose exactly one visible content range"
                }
                projection.contentRanges
            }
            else -> listOf(projection.sourceRange)
        }
        val semanticAttributes = attributesFor(projection.kind)
        val semanticLayer = if (projection.kind == NativeProjectionKind.LINK) {
            // Bundled Markdown installs EXPLICIT_LINK/LINK_TEXT document markup at
            // ADDITIONAL_SYNTAX over this exact visible range. Equal layer + equal range has no
            // deterministic tie-breaker in IntelliJ IterationState, so the maintained MarkFlow
            // hyperlink overlay must sit one layer above that syntax-owned markup.
            HighlighterLayer.ADDITIONAL_SYNTAX + 1
        } else {
            HighlighterLayer.ADDITIONAL_SYNTAX
        }
        highlightersByIndex[index] = ranges.map { range ->
            if (semanticAttributes != null) {
                editor.markupModel.addRangeHighlighter(
                    range.startOffset,
                    range.endOffset,
                    semanticLayer,
                    semanticAttributes,
                    HighlighterTargetArea.EXACT_RANGE,
                )
            } else {
                editor.markupModel.addRangeHighlighter(
                    keyFor(projection.kind),
                    range.startOffset,
                    range.endOffset,
                    semanticLayer,
                    HighlighterTargetArea.EXACT_RANGE,
                )
            }
        }
    }

    fun removeHighlighterFor(index: Int) {
        val removed = highlightersByIndex.remove(index) ?: return
        if (!editor.isDisposed) {
            completeNativePresentationCleanup(removed) { highlighter ->
                if (highlighter.isValid) editor.markupModel.removeHighlighter(highlighter)
            }
        }
    }

    fun installComposedFontHighlighters(projections: List<NativeProjection>, activeIndices: Set<Int>) {
        val inactiveFontProjections =
            projections.filterIndexed { index, projection ->
                projection.kind in highlightKinds &&
                    (projection.kind == NativeProjectionKind.EMPHASIS || projection.kind == NativeProjectionKind.STRONG) &&
                    index !in activeIndices
            }
        // The pinned native layout selects the first non-plain font type, rather than combining
        // the bold and italic bits from independent markup ranges. Only their intersections need
        // a composed overlay; all ordinary semantic and link highlighters remain unchanged.
        // This layer supplies fontType only, above the maintained link layer (+1), so hyperlink
        // foreground/effects still come from their existing independent attributes.
        for (range in composedInlineFontRanges(inactiveFontProjections)) {
            addComposedHighlighter(range)
        }
    }

    fun reconcileComposedFontHighlighters(
        changedFontRanges: List<ProjectionRange>,
        fontIndex: SortedRangeIndex<IndexedOrdinaryProjection>,
        activeIndices: Set<Int>,
    ) {
        if (changedFontRanges.isEmpty()) return
        for (cluster in expandFontClusters(changedFontRanges, fontIndex)) {
            removeComposedHighlightersTouching(cluster)
            val inactiveInCluster = fontIndex.intersecting(cluster)
                .filter { it.index !in activeIndices }
                .map { it.projection }
            for (range in composedInlineFontRanges(inactiveInCluster)) {
                addComposedHighlighter(range)
            }
        }
    }

    private fun expandFontClusters(
        changedFontRanges: List<ProjectionRange>,
        fontIndex: SortedRangeIndex<IndexedOrdinaryProjection>,
    ): List<ProjectionRange> {
        val merged = mutableListOf<ProjectionRange>()
        for (seed in changedFontRanges.sortedBy { it.startOffset }) {
            val prev = merged.lastOrNull()
            if (prev != null && seed.startOffset <= prev.endOffset && seed.endOffset <= prev.endOffset) {
                continue
            }
            val cluster = expandSingleFontCluster(seed, fontIndex)
            if (prev == null || prev.endOffset < cluster.startOffset) {
                merged += cluster
            } else {
                merged[merged.lastIndex] = ProjectionRange(
                    minOf(prev.startOffset, cluster.startOffset),
                    maxOf(prev.endOffset, cluster.endOffset),
                )
            }
        }
        return merged
    }

    private fun expandSingleFontCluster(
        seed: ProjectionRange,
        fontIndex: SortedRangeIndex<IndexedOrdinaryProjection>,
    ): ProjectionRange {
        var clusterStart = seed.startOffset
        var clusterEnd = seed.endOffset
        var expanded = true
        while (expanded) {
            expanded = false
            val currentStart = clusterStart
            val currentEnd = clusterEnd
            fun absorb(item: IndexedOrdinaryProjection) {
                val r = item.projection.sourceRange
                if (r.startOffset < clusterStart) {
                    clusterStart = r.startOffset
                    expanded = true
                }
                if (r.endOffset > clusterEnd) {
                    clusterEnd = r.endOffset
                    expanded = true
                }
            }
            fontIndex.intersecting(ProjectionRange(currentStart, currentEnd)).forEach(::absorb)
            fontIndex.touching(currentStart).forEach(::absorb)
            fontIndex.touching(currentEnd).forEach(::absorb)
        }
        return ProjectionRange(clusterStart, clusterEnd)
    }

    private fun removeComposedHighlightersTouching(cluster: ProjectionRange) {
        val floorKey = composedHighlighters.floorKey(cluster.startOffset)
        val fromKey = if (floorKey != null && (composedHighlighters[floorKey]?.range?.endOffset ?: Int.MIN_VALUE) >= cluster.startOffset) {
            floorKey
        } else {
            cluster.startOffset
        }
        val toRemove = composedHighlighters.subMap(fromKey, true, cluster.endOffset, true).keys.toList()
        completeNativePresentationCleanup(toRemove) { key ->
            composedHighlighters.remove(key)?.let { entry ->
                if (!editor.isDisposed && entry.highlighter.isValid) {
                    editor.markupModel.removeHighlighter(entry.highlighter)
                }
            }
        }
    }

    private fun addComposedHighlighter(range: ProjectionRange) {
        val highlighter = editor.markupModel.addRangeHighlighter(
            range.startOffset,
            range.endOffset,
            HighlighterLayer.ADDITIONAL_SYNTAX + 2,
            TextAttributes().apply { fontType = Font.BOLD or Font.ITALIC },
            HighlighterTargetArea.EXACT_RANGE,
        )
        composedHighlighters[range.startOffset] = ComposedHighlighterEntry(range, highlighter)
    }

    fun removeObsoleteFoldsInBatch(desiredKeys: Set<FoldKey>) {
        val obsolete = folds.keys.filter { key -> key !in desiredKeys || folds[key]?.isValid != true }
        completeNativePresentationCleanup(obsolete) { key ->
            folds.retireNativeOwnedEntry(key) { fold ->
                if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
            }
        }
    }

    fun reconcileFoldInBatch(
        projection: NativeProjection,
        range: ProjectionRange,
        source: String,
        active: Boolean,
    ) {
        check(projection.kind in foldableKinds) {
            "projection ${projection.kind} does not belong to this ordinary presentation owner"
        }
        val key = FoldKey(range.startOffset, range.endOffset)
        val owned = folds[key]
        if (owned?.isValid == true) {
            owned.isExpanded = active
            return
        }
        if (editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset) != null) {
            return
        }
        val region = editor.foldingModel.addFoldRegion(
            range.startOffset,
            range.endOffset,
            placeholderFor(projection, range, source),
        ) ?: return
        region.isExpanded = active
        folds[key] = region
    }

    fun clearHighlighters() {
        if (!editor.isDisposed) {
            val all = buildList {
                highlightersByIndex.values.forEach(::addAll)
                composedHighlighters.values.forEach { add(it.highlighter) }
            }
            completeNativePresentationCleanup(all) { highlighter ->
                if (highlighter.isValid) editor.markupModel.removeHighlighter(highlighter)
            }
        }
        highlightersByIndex.clear()
        composedHighlighters.clear()
    }

    fun clearFoldsInBatch() {
        completeNativePresentationCleanup(folds.keys.toList()) { key ->
            folds.retireNativeOwnedEntry(key) { fold ->
                if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
            }
        }
    }

    fun dropFoldOwnership() {
        folds.clear()
    }

    fun evidenceSnapshot(): NativeSyntaxPresentationEvidence = NativeSyntaxPresentationEvidence(
        highlighters = highlightersByIndex.values.sumOf { list -> list.count { it.isValid } } +
            composedHighlighters.values.count { it.highlighter.isValid },
        folds = folds.values.count { it.isValid },
        collapsedFolds = folds.values.count { it.isValid && !it.isExpanded },
    )
}

/**
 * Disjoint half-open intervals covered by both parser-proven, inactive inline font semantics.
 * Merge each semantic's ranges first so duplicate or nested same-style projections do not
 * create overlapping composed overlays. The two-pointer intersection is linear after sorting.
 */
internal fun composedInlineFontRanges(projections: List<NativeProjection>): List<ProjectionRange> {
    fun merged(kind: NativeProjectionKind): List<ProjectionRange> {
        val result = mutableListOf<ProjectionRange>()
        for (range in projections.filter { it.kind == kind }.map { it.sourceRange }.sortedBy { it.startOffset }) {
            val previous = result.lastOrNull()
            if (previous == null || previous.endOffset < range.startOffset) {
                result += range
            } else if (previous.endOffset < range.endOffset) {
                result[result.lastIndex] = ProjectionRange(previous.startOffset, range.endOffset)
            }
        }
        return result
    }

    val emphasis = merged(NativeProjectionKind.EMPHASIS)
    val strong = merged(NativeProjectionKind.STRONG)
    val composed = mutableListOf<ProjectionRange>()
    var e = 0
    var s = 0
    while (e < emphasis.size && s < strong.size) {
        val italic = emphasis[e]
        val bold = strong[s]
        val start = maxOf(italic.startOffset, bold.startOffset)
        val end = minOf(italic.endOffset, bold.endOffset)
        if (start < end) composed += ProjectionRange(start, end)
        if (italic.endOffset <= bold.endOffset) e++
        if (bold.endOffset <= italic.endOffset) s++
    }
    return composed
}

internal fun NativeProjectionPlan.withoutBlockQuotePresentationProjections(): NativeProjectionPlan =
    withoutProjectionsInside(NativeBlockQuoteProjectionPlanner.presentationSourceRanges(this))

private fun NativeProjectionPlan.withoutProjectionsInside(ranges: List<ProjectionRange>): NativeProjectionPlan {
    if (ranges.isEmpty() || projections.isEmpty()) return this
    val filter = ContainedRangeFilter(ranges)
    return copy(projections = projections.filterNot { filter.contains(it.sourceRange) })
}

private fun blockPlaceholderFor(
    editor: Editor,
    projection: NativeProjection,
    range: ProjectionRange,
    source: String,
): String = when (projection.kind) {
    NativeProjectionKind.LIST_ITEM -> {
        val marker = source.substring(range.startOffset, range.endOffset)
        val digits = marker.takeWhile(Char::isDigit)
        if (digits.isNotEmpty()) "$digits." else BULLET_PLACEHOLDER
    }
    NativeProjectionKind.BLOCK_QUOTE -> QUOTE_PLACEHOLDER
    NativeProjectionKind.THEMATIC_BREAK -> nativeThematicBreakPlaceholder(editor)
    NativeProjectionKind.REFERENCE_DEFINITION ->
        checkNotNull(referenceDefinitionPlaceholderOrNull(projection, source)) {
            "reference definition fold was requested without safe parser-owned metadata"
        }
    else -> ZERO_WIDTH_PLACEHOLDER
}

private fun referenceDefinitionPlaceholderOrNull(
    projection: NativeProjection,
    source: String,
): String? {
    val ranges = projection.referenceDefinitionRanges ?: return null

    fun raw(range: ProjectionRange): String? {
        if (!range.isInside(source)) return null
        if (
            range.startOffset < projection.sourceRange.startOffset ||
            range.endOffset > projection.sourceRange.endOffset
        ) return null
        return source.substring(range.startOffset, range.endOffset)
            .takeIf { value -> '\n' !in value && '\r' !in value }
    }

    val label = raw(ranges.label) ?: return null
    // Destination/title remain exact source behind the fold. Inactive presentation intentionally
    // exposes only a compact, self-explanatory secondary label so metadata does not compete with
    // ordinary document body content.
    raw(ranges.destination) ?: return null
    ranges.title?.let { titleRange -> raw(titleRange) ?: return null }
    val placeholder = REFERENCE_DEFINITION_PREFIX + label
    return placeholder.takeIf { it.length <= MAX_REFERENCE_DEFINITION_PLACEHOLDER_CHARS }
}

private fun inlineSemanticAttributes(editor: Editor, kind: NativeProjectionKind): TextAttributes? = when (kind) {
    NativeProjectionKind.EMPHASIS -> TextAttributes().apply {
        fontType = Font.ITALIC
    }
    NativeProjectionKind.STRONG -> TextAttributes().apply {
        fontType = Font.BOLD
    }
    NativeProjectionKind.INLINE_CODE -> inlineCodeSemanticAttributes(editor)
    NativeProjectionKind.LINK -> null
    else -> null
}

private fun inlineCodeSemanticAttributes(editor: Editor): TextAttributes {
    val attributes = editor.colorsScheme.getAttributes(INLINE_CODE_KEY)?.clone() ?: TextAttributes()
    val foreground = editor.colorsScheme.defaultForeground
    attributes.backgroundColor = Color(foreground.red, foreground.green, foreground.blue, INLINE_CODE_BACKGROUND_ALPHA)
    return attributes
}

private fun inlineKeyFor(kind: NativeProjectionKind): TextAttributesKey = when (kind) {
    NativeProjectionKind.EMPHASIS -> EMPHASIS_KEY
    NativeProjectionKind.STRONG -> STRONG_KEY
    NativeProjectionKind.STRIKETHROUGH -> STRIKETHROUGH_KEY
    NativeProjectionKind.INLINE_CODE -> INLINE_CODE_KEY
    NativeProjectionKind.LINK -> EditorColors.REFERENCE_HYPERLINK_COLOR
    else -> error("no inline presentation key for $kind")
}

private fun blockKeyFor(kind: NativeProjectionKind): TextAttributesKey = when (kind) {
    NativeProjectionKind.BLOCK_QUOTE -> BLOCK_QUOTE_KEY
    NativeProjectionKind.CODE_FENCE -> CODE_BLOCK_KEY
    NativeProjectionKind.THEMATIC_BREAK -> THEMATIC_BREAK_KEY
    else -> error("no block presentation key for $kind")
}

private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
private const val BULLET_PLACEHOLDER = "•"
private const val QUOTE_PLACEHOLDER = "│"
private const val REFERENCE_DEFINITION_PREFIX = "↳ reference "
private const val MAX_REFERENCE_DEFINITION_PLACEHOLDER_CHARS = 1024
private const val THEMATIC_BREAK_GLYPH = "─"

internal fun nativeThematicBreakPlaceholder(
    editor: Editor,
    measuredWidth: Int = maxOf(
        editor.scrollingModel.visibleArea.width,
        editor.contentComponent.width,
        editor.lineHeight,
    ),
): String {
    val metrics = editor.contentComponent.getFontMetrics(editor.contentComponent.font)
    val glyphWidth = maxOf(1, metrics.stringWidth(THEMATIC_BREAK_GLYPH))
    val horizontalInset = maxOf(editor.lineHeight, glyphWidth)
    val availableWidth = maxOf(glyphWidth, measuredWidth - horizontalInset * 2)
    val glyphCount = maxOf(1, availableWidth / glyphWidth)
    return THEMATIC_BREAK_GLYPH.repeat(glyphCount)
}
private const val INLINE_CODE_BACKGROUND_ALPHA = 24

private val EMPHASIS_KEY = TextAttributesKey.createTextAttributesKey(
    "MARKFLOW.PROJECTION.EMPHASIS",
    DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE,
)
private val STRONG_KEY = TextAttributesKey.createTextAttributesKey(
    "MARKFLOW.PROJECTION.STRONG",
    DefaultLanguageHighlighterColors.KEYWORD,
)
private val STRIKETHROUGH_KEY = TextAttributesKey.createTextAttributesKey(
    "MARKFLOW.PROJECTION.STRIKETHROUGH",
    CodeInsightColors.DEPRECATED_ATTRIBUTES,
)
private val INLINE_CODE_KEY = TextAttributesKey.createTextAttributesKey(
    "MARKFLOW.PROJECTION.INLINE_CODE",
    DefaultLanguageHighlighterColors.STRING,
)
private val BLOCK_QUOTE_KEY = TextAttributesKey.createTextAttributesKey(
    "MARKFLOW.PROJECTION.BLOCK_QUOTE",
    DefaultLanguageHighlighterColors.MARKUP_ATTRIBUTE,
)
private val CODE_BLOCK_KEY = TextAttributesKey.createTextAttributesKey(
    "MARKFLOW.PROJECTION.CODE_BLOCK",
    DefaultLanguageHighlighterColors.STRING,
)
private val THEMATIC_BREAK_KEY = TextAttributesKey.createTextAttributesKey(
    "MARKFLOW.PROJECTION.THEMATIC_BREAK",
    DefaultLanguageHighlighterColors.KEYWORD,
)
