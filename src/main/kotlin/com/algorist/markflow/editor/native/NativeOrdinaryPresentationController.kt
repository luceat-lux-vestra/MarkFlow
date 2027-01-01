package com.algorist.markflow.editor.native

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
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
    private var lastVisibleAreaWidth = editor.scrollingModel.visibleArea.width
    private var disposed = false

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val width = event.newRectangle.width
            if (width == lastVisibleAreaWidth) return
            lastVisibleAreaWidth = width
            val plan = currentPlan ?: return
            if (!currentRichPresentationEnabled || plan.status != ProjectionPlanStatus.READY) return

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
        if (plan.status == ProjectionPlanStatus.READY && richPresentationEnabled) {
            installRangeHighlighters(subPlans.ordinaryProjections)
            reconcileSyntaxFolds(plan, subPlans.ordinaryProjections)
        }
        headings.applyPlan(subPlans.headingPlan, richPresentationEnabled)
        blockQuotes.applyPlan(plan, richPresentationEnabled, precomputedModels = subPlans.blockQuoteModels)
        fencedCodes.applyPlan(subPlans.fencedCodePlan, richPresentationEnabled)
        indentedCodes.applyPlan(subPlans.indentedCodePlan, richPresentationEnabled)
        lists.applyPlan(subPlans.listPlan, richPresentationEnabled)
    }

    fun refreshActivity(plan: NativeProjectionPlan, richPresentationEnabled: Boolean) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        currentPlan = plan
        currentRichPresentationEnabled = richPresentationEnabled
        inline.clearHighlighters()
        block.clearHighlighters()
        val subPlans = derivedSubPlansFor(plan)
        if (plan.status == ProjectionPlanStatus.READY && richPresentationEnabled) {
            installRangeHighlighters(subPlans.ordinaryProjections)
            reconcileSyntaxFolds(plan, subPlans.ordinaryProjections)
        } else {
            clearFolds()
        }
        headings.refreshActivity(subPlans.headingPlan, richPresentationEnabled)
        blockQuotes.refreshActivity(plan, richPresentationEnabled)
        fencedCodes.refreshActivity(subPlans.fencedCodePlan, richPresentationEnabled)
        indentedCodes.refreshActivity(subPlans.indentedCodePlan, richPresentationEnabled)
        lists.refreshActivity(subPlans.listPlan, richPresentationEnabled)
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
        return DerivedOrdinarySubPlans(
            sourcePlan = plan,
            blockQuoteModels = blockQuoteModels,
            listPlan = listPlan,
            fencedCodePlan = fencedCodePlan,
            indentedCodePlan = indentedCodePlan,
            headingPlan = headingPlan,
            ordinaryProjections = ordinaryProjections,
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

    private fun installRangeHighlighters(ordinaryProjections: List<NativeProjection>) {
        ordinaryProjections.forEach { projection ->
            inline.installHighlighterIfSupported(projection)
            block.installHighlighterIfSupported(projection)
        }
        inline.installComposedFontHighlighters(ordinaryProjections)
    }

    /**
     * Preserve the old global desired-fold ordering and one folding batch while keeping ownership
     * maps separate. Exact-range duplicates across layers retain the previous last-entry-wins
     * desired-map semantics before platform fold coexistence is checked.
     */
    private fun reconcileSyntaxFolds(
        plan: NativeProjectionPlan,
        ordinaryProjections: List<NativeProjection>,
    ) {
        val desired = ordinaryProjections
            .asSequence()
            .flatMap { projection ->
                val owner = foldOwner(projection.kind) ?: return@flatMap emptySequence()
                presentationFoldRanges(projection, plan.identity.source).asSequence().map { range ->
                    FoldEntry(owner, projection, range)
                }
            }
            .associateBy { entry -> FoldKey(entry.range.startOffset, entry.range.endOffset) }

        val inlineKeys = desired
            .filterValues { entry -> entry.owner === inline }
            .keys
        val blockKeys = desired
            .filterValues { entry -> entry.owner === block }
            .keys

        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            inline.removeObsoleteFoldsInBatch(inlineKeys)
            block.removeObsoleteFoldsInBatch(blockKeys)
            desired.values.forEach { entry ->
                entry.owner.reconcileFoldInBatch(entry.projection, entry.range, plan.identity.source)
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

    fun installHighlighterIfSupported(projection: NativeProjection)

    fun removeObsoleteFoldsInBatch(desiredKeys: Set<FoldKey>)

    fun reconcileFoldInBatch(
        projection: NativeProjection,
        range: ProjectionRange,
        source: String,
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

    override fun installHighlighterIfSupported(projection: NativeProjection) =
        owner.installHighlighterIfSupported(projection)

    fun installComposedFontHighlighters(projections: List<NativeProjection>) {
        owner.installComposedFontHighlighters(projections)
    }

    override fun removeObsoleteFoldsInBatch(desiredKeys: Set<FoldKey>) =
        owner.removeObsoleteFoldsInBatch(desiredKeys)

    override fun reconcileFoldInBatch(
        projection: NativeProjection,
        range: ProjectionRange,
        source: String,
    ) = owner.reconcileFoldInBatch(projection, range, source)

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

    override fun installHighlighterIfSupported(projection: NativeProjection) =
        owner.installHighlighterIfSupported(projection)

    override fun removeObsoleteFoldsInBatch(desiredKeys: Set<FoldKey>) =
        owner.removeObsoleteFoldsInBatch(desiredKeys)

    override fun reconcileFoldInBatch(
        projection: NativeProjection,
        range: ProjectionRange,
        source: String,
    ) = owner.reconcileFoldInBatch(projection, range, source)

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

private data class FoldEntry(
    val owner: NativeOrdinaryPresentationLayerController,
    val projection: NativeProjection,
    val range: ProjectionRange,
)

private class NativeSyntaxPresentationOwner(
    private val editor: Editor,
    private val highlightKinds: Set<NativeProjectionKind>,
    private val foldableKinds: Set<NativeProjectionKind>,
    private val keyFor: (NativeProjectionKind) -> TextAttributesKey,
    private val placeholderFor: (NativeProjection, ProjectionRange, String) -> String,
    private val attributesFor: (NativeProjectionKind) -> TextAttributes? = { null },
) {
    private val highlighters = mutableListOf<RangeHighlighter>()
    private val folds = LinkedHashMap<FoldKey, FoldRegion>()

    fun supportsFold(kind: NativeProjectionKind): Boolean = kind in foldableKinds

    fun installHighlighterIfSupported(projection: NativeProjection) {
        if (projection.kind !in highlightKinds || isActive(projection)) return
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
        ranges.forEach { range ->
            highlighters += if (semanticAttributes != null) {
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

    fun installComposedFontHighlighters(projections: List<NativeProjection>) {
        val inactiveFontProjections =
            projections.filter {
                it.kind in highlightKinds &&
                    (it.kind == NativeProjectionKind.EMPHASIS || it.kind == NativeProjectionKind.STRONG) &&
                    !isActive(it)
            }
        // The pinned native layout selects the first non-plain font type, rather than combining
        // the bold and italic bits from independent markup ranges. Only their intersections need
        // a composed overlay; all ordinary semantic and link highlighters remain unchanged.
        // This layer supplies fontType only, above the maintained link layer (+1), so hyperlink
        // foreground/effects still come from their existing independent attributes.
        for (range in composedInlineFontRanges(inactiveFontProjections)) {
            highlighters +=
                editor.markupModel.addRangeHighlighter(
                    range.startOffset,
                    range.endOffset,
                    HighlighterLayer.ADDITIONAL_SYNTAX + 2,
                    TextAttributes().apply { fontType = Font.BOLD or Font.ITALIC },
                    HighlighterTargetArea.EXACT_RANGE,
                )
        }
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
    ) {
        check(projection.kind in foldableKinds) {
            "projection ${projection.kind} does not belong to this ordinary presentation owner"
        }
        val key = FoldKey(range.startOffset, range.endOffset)
        val active = isActive(projection)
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
            completeNativePresentationCleanup(highlighters.toList()) { highlighter ->
                if (highlighter.isValid) editor.markupModel.removeHighlighter(highlighter)
            }
        }
        highlighters.clear()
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
        highlighters = highlighters.count { it.isValid },
        folds = folds.values.count { it.isValid },
        collapsedFolds = folds.values.count { it.isValid && !it.isExpanded },
    )

    private fun isActive(projection: NativeProjection): Boolean =
        ReadAction.computeBlocking<Boolean, RuntimeException> {
            val range = projection.sourceRange
            editor.caretModel.allCarets.any { caret ->
                range.touches(caret.offset) ||
                    (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
            }
        }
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
