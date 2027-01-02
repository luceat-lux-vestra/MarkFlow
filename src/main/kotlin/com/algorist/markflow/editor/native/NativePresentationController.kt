package com.algorist.markflow.editor.native

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor

internal enum class ProjectionApplyResult {
    APPLIED,
    DEGRADED_TO_SOURCE,
    STALE_REJECTED,
}

internal data class NativePresentationEvidence(
    val planIdentity: ProjectionSourceIdentity?,
    val planStatus: ProjectionPlanStatus?,
    val ownedHighlighters: Int,
    val ownedFolds: Int,
    val collapsedFolds: Int,
    val inlineOwnedHighlighters: Int,
    val inlineOwnedFolds: Int,
    val inlineCollapsedFolds: Int,
    val blockOwnedHighlighters: Int,
    val blockOwnedFolds: Int,
    val blockCollapsedFolds: Int,
    val blockSyntaxOwnedFolds: Int,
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
    val footnoteModels: Int,
    val footnoteReferences: Int,
    val footnoteDefinitions: Int,
    val footnoteInlays: Int,
    val footnoteFolds: Int,
    val footnoteHighlighters: Int,
    val footnoteFullyPresented: Int,
    val footnoteMouseReveals: Long,
    val footnoteAccessibilityFallbacks: Long,
    val refreshesApplied: Long,
    val refreshesScheduled: Long,
    val sourceFallbacks: Long,
)

/** EDT-only receipt for a failed construction whose terminal owner cleanup was not successful. */
internal class NativePresentationConstructionCleanupState {
    var failed = false
        internal set
}

/**
 * One disposable, source-neutral presentation owner for one native IntelliJ [Editor].
 *
 * It owns lifecycle/listener coordination and composes independent ordinary inline/block, GFM table,
 * #147 host-resource, #148 derived-renderer, and #149 raw-HTML presentation owners. This class has
 * no browser/JCEF dependency and no source write path. Plans are accepted only for the exact current
 * source/config identity.
 */
internal class NativePresentationController(
    private val editor: Editor,
    private val configGeneration: () -> Long = { 0L },
    private val planner: (ProjectionSnapshot) -> NativeProjectionPlan = NativeMarkdownProjectionPlanner::plan,
    private val derivedPresentation: NativeDerivedPresentationController? = null,
    private val hostResources: NativeHostResourcePresentationController? = null,
    private val rawHtmlPresentation: NativeRawHtmlPresentationController? = null,
    private val richPresentationEnabled: () -> Boolean = { !ScreenReader.isActive() },
    private val tablePresentation: NativeTablePresentationController =
        NativeTablePresentationController(editor, richPresentationEnabled),
    // A dedicated lifetime, transferred to this owner. Tests can observe actual platform
    // listener removal on this same lifetime without relying on the disposed-editor guard.
    private val screenReaderListenerLifetime: Disposable =
        Disposer.newDisposable("MarkFlow native screen reader listener"),
    private val screenReaderFoldingLease: OwnedScreenReaderFoldingLease? = null,
    private val recoverOwnedSiblingsAfterFailure: ((NativePresentationController) -> Unit)? = null,
    constructionCleanupState: NativePresentationConstructionCleanupState? = null,
    private val asyncPlanThresholdChars: Int = DEFAULT_ASYNC_PLAN_THRESHOLD_CHARS,
    private val asyncInitialAttach: Boolean = false,
    private val asyncPlanExecutor: Executor = AppExecutorUtil.getAppExecutorService(),
    private val onAsyncInitialAttachFailure: ((NativePresentationController, Throwable) -> Unit)? = null,
) : Disposable {
    private val ordinaryPresentation = NativeOrdinaryPresentationController(
        editor = editor,
        postMouseActivityReconciliation = ::schedulePostMouseActivityReconciliation,
    )
    private val footnotePresentation = NativeFootnotePresentationController(
        editor = editor,
        postMouseActivityReconciliation = ::schedulePostMouseActivityReconciliation,
    )
    @Volatile
    private var disposed = false
    private var ownedEditorBeingReleased = false
    private var screenReaderNotificationInProgress = false
    private var sourceOnlyTransitionInProgress = false
    private var sourceRefreshDeferred = false
    private var sourceCleanupPending = false
    private var deferredSourceModeGeneration = 0L
    @Volatile
    private var refreshRequestGeneration = 0L
    private var activityRefreshRequestGeneration = 0L
    private var refreshesApplied = 0L
    private data class PendingAsyncPlan(
        val request: Long,
        val initialAttach: Boolean,
        val modeBeforePlan: Boolean,
        val modeGenerationBeforePlan: Long,
        val snapshot: ProjectionSnapshot,
    )

    private val asyncPlanLock = Any()
    private var asyncPlanRunning = false
    private var pendingAsyncPlan: PendingAsyncPlan? = null
    private var refreshesScheduled = 0L
    private var sourceFallbacks = 0L
    internal var asyncPlansSubmitted: Long = 0L
        private set
    internal var asyncPlansApplied: Long = 0L
        private set
    internal var asyncPlansRejectedStale: Long = 0L
        private set

    var currentPlan: NativeProjectionPlan? = null
        private set

    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            scheduleRefresh()
        }
    }

    private val caretListener = object : CaretListener {
        override fun caretPositionChanged(event: CaretEvent) {
            refreshActivityPresentation()
        }

        override fun caretAdded(event: CaretEvent) {
            refreshActivityPresentation()
        }

        override fun caretRemoved(event: CaretEvent) {
            refreshActivityPresentation()
        }
    }

    private val selectionListener = object : SelectionListener {
        override fun selectionChanged(event: SelectionEvent) {
            refreshActivityPresentation()
        }
    }

    init {
        ApplicationManager.getApplication().assertIsDispatchThread()
        tablePresentation.setPostMouseActivityReconciliation(::schedulePostMouseActivityReconciliation)
        editor.document.addDocumentListener(documentListener, this)
        editor.caretModel.addCaretListener(caretListener, this)
        editor.selectionModel.addSelectionListener(selectionListener, this)
        try {
            // One platform listener for this owned editor, disposed with the parent owner.
            // No caret, document mutation or renderer callback is required to reveal source.
            ScreenReader.addPropertyChangeListener(ScreenReader.SCREEN_READER_ACTIVE_PROPERTY, screenReaderListenerLifetime) {
                refreshForScreenReaderTransition()
            }
            if (shouldPlanAsynchronouslyForInitialAttach()) {
                val request = ++refreshRequestGeneration
                refreshesScheduled += 1
                submitAsyncPlan(request, initialAttach = true)
            } else {
                refreshNow()
            }
        } catch (failure: Throwable) {
            // Constructor failure must not strand registered editor listeners or child owners.
            // Capture owner cleanup failures before the platform Disposer logs or
            // wraps a control-flow exception; retire its listener tree regardless.
            val cleanup = runCatching { disposeAndRetireTree() }.exceptionOrNull()
            if (cleanup != null) constructionCleanupState?.failed = true
            throw if (cleanup == null) failure else combineNativePresentationFailures(failure, cleanup)
        }
    }

    fun refreshNow(): ProjectionApplyResult = refreshNow(reportRecoverableLayout = null)

    internal fun refreshDeferredAccessibility(): ProjectionApplyResult =
        refreshNow { LOG.warn("MarkFlow deferred accessibility layout refresh failed", it) }

    private fun refreshNow(
        reportRecoverableLayout: ((IllegalStateException) -> Unit)?,
    ): ProjectionApplyResult {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        refreshRequestGeneration += 1
        if (sourceOnlyTransitionInProgress || screenReaderFoldingLease?.reconciliationInProgress == true) {
            deferNestedSourceMode()
            return ProjectionApplyResult.DEGRADED_TO_SOURCE
        }
        if ((ScreenReader.isActive() || sourceCleanupPending) &&
            !revokeAfterScreenReaderLeaseReconciliation(reportRecoverableLayout, retainNavigationOnLeaseFailure = true)
        ) return ProjectionApplyResult.DEGRADED_TO_SOURCE
        // Geometry-only failure before any replacement may retain exact link
        // intent. From here, a new configuration/parser result is authoritative;
        // invalidate even if capture/planning fails for the unchanged source.
        hostResources?.invalidateNavigation()
        val modeBeforePlan = ScreenReader.isActive()
        val modeGenerationBeforePlan = deferredSourceModeGeneration
        val snapshot = ProjectionSnapshot.capture(editor.document, configGeneration())
        val plan = planner(snapshot)
        if (sourceModeChangedSince(modeBeforePlan, modeGenerationBeforePlan)) {
            // A newer mode arrived while planning. Never install or request
            // artifacts from this obsolete plan, even if the latest mode is OFF.
            revokeAfterScreenReaderLeaseReconciliation(reportRecoverableLayout)
            return ProjectionApplyResult.DEGRADED_TO_SOURCE
        }
        val result = tryApply(plan, reportRecoverableLayout)
        if (reportRecoverableLayout != null && result == ProjectionApplyResult.DEGRADED_TO_SOURCE && currentPlan == null) {
            // The deferred lease phase already failed closed. Do not make a
            // second layout attempt from this same settled activity.
            return result
        }
        if (sourceModeChangedSince(modeBeforePlan, modeGenerationBeforePlan)) {
            // A notification during owner application is deferred to avoid
            // reentrant model mutation. Source wins over an obsolete rich plan.
            revokeAfterScreenReaderLeaseReconciliation(reportRecoverableLayout)
            return ProjectionApplyResult.DEGRADED_TO_SOURCE
        }
        if (result == ProjectionApplyResult.APPLIED) hostResources?.publishAppliedNavigation(plan)
        if (result != ProjectionApplyResult.STALE_REJECTED && currentPlan != null) sourceRefreshDeferred = false
        return result
    }

    /**
     * Apply only if [plan] still belongs to the exact current source/config generation.
     * A stale result returns before touching any owned presentation.
     */
    fun tryApply(plan: NativeProjectionPlan): ProjectionApplyResult {
        val modeBeforeApply = ScreenReader.isActive()
        val modeGenerationBeforeApply = deferredSourceModeGeneration
        val result = tryApply(plan, reportRecoverableLayout = null)
        if (result == ProjectionApplyResult.APPLIED &&
            !sourceModeChangedSince(modeBeforeApply, modeGenerationBeforeApply)
        ) hostResources?.publishAppliedNavigation(plan)
        return result
    }

    private fun tryApply(
        plan: NativeProjectionPlan,
        reportRecoverableLayout: ((IllegalStateException) -> Unit)?,
    ): ProjectionApplyResult {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        val current = try {
            matchesCurrentIdentity(plan.identity)
        } catch (failure: Throwable) {
            hostResources?.invalidateNavigation()
            throw failure
        }
        if (!current) return ProjectionApplyResult.STALE_REJECTED
        // Do not publish even a valid parser result until every owner succeeds
        // and no newer source-mode generation has discarded it.
        hostResources?.invalidateNavigation()

        // A previously interrupted source cleanup retains its precise ownership.
        // Never restore enabled folding or install a replacement plan until it succeeds.
        if (sourceCleanupPending ||
            (ScreenReader.isActive() && screenReaderFoldingLease?.sourceVisibilityRequired == false)
        ) {
            if (!revokeAfterScreenReaderLeaseReconciliation(reportRecoverableLayout)) {
                return ProjectionApplyResult.DEGRADED_TO_SOURCE
            }
            if (!matchesCurrentIdentity(plan.identity)) return ProjectionApplyResult.STALE_REJECTED
        }
        val document = editor.document
        val neutralityGuard = NativeDocumentNeutralityGuard(document)

        // Restore prior folding policy before OFF reapplication, or suspend folding
        // before clearing own presentation on ON. This lease never acts on regions.
        if (reportRecoverableLayout == null) {
            screenReaderFoldingLease?.reconcile(ScreenReader.isActive())
        } else {
            sourceOnlyTransitionInProgress = true
            try {
                if (!reconcileNativeAccessibilityLease(
                        reconcile = { screenReaderFoldingLease?.reconcile(ScreenReader.isActive()) },
                        revokeSource = { revokeForSource() },
                        revokeAfterSuccess = false,
                        reportRecoverableLayout = sourceSafeLayoutReporter(reportRecoverableLayout),
                    )
                ) return ProjectionApplyResult.DEGRADED_TO_SOURCE
            } finally {
                sourceOnlyTransitionInProgress = false
            }
        }
        ordinaryPresentation.clearPresentation()
        currentPlan = plan
        val richEnabled = isRichPresentationEnabled()
        ordinaryPresentation.applyPlan(plan, richEnabled)
        footnotePresentation.applyPlan(plan, richEnabled)
        if (plan.status == ProjectionPlanStatus.READY && !richEnabled) {
            sourceFallbacks += 1
        }
        tablePresentation.applyPlan(plan)
        hostResources?.applyPlan(plan, publishNavigation = false)
        derivedPresentation?.applyPlan(plan)
        rawHtmlPresentation?.applyPlan(plan)
        refreshesApplied += 1

        neutralityGuard.verifyUnchanged("native Markdown presentation")

        return if (plan.status == ProjectionPlanStatus.READY) {
            ProjectionApplyResult.APPLIED
        } else {
            ProjectionApplyResult.DEGRADED_TO_SOURCE
        }
    }

    fun evidenceSnapshot(): NativePresentationEvidence {
        val ordinary = ordinaryPresentation.evidenceSnapshot()
        val footnotes = footnotePresentation.evidenceSnapshot()
        return NativePresentationEvidence(
            planIdentity = currentPlan?.identity,
            planStatus = currentPlan?.status,
            ownedHighlighters = ordinary.ownedHighlighters,
            ownedFolds = ordinary.ownedFolds,
            collapsedFolds = ordinary.collapsedFolds,
            inlineOwnedHighlighters = ordinary.inlineHighlighters,
            inlineOwnedFolds = ordinary.inlineFolds,
            inlineCollapsedFolds = ordinary.inlineCollapsedFolds,
            blockOwnedHighlighters = ordinary.blockHighlighters,
            blockOwnedFolds = ordinary.blockFolds,
            blockCollapsedFolds = ordinary.blockCollapsedFolds,
            blockSyntaxOwnedFolds = ordinary.blockSyntaxFolds,
            blockSyntaxCollapsedFolds = ordinary.blockSyntaxCollapsedFolds,
            headingModels = ordinary.headingModels,
            headingInlays = ordinary.headingInlays,
            headingFolds = ordinary.headingFolds,
            headingFullyConcealed = ordinary.headingFullyConcealed,
            headingLevels = ordinary.headingLevels,
            blockQuoteModels = ordinary.blockQuoteModels,
            blockQuoteInlays = ordinary.blockQuoteInlays,
            blockQuoteFolds = ordinary.blockQuoteFolds,
            blockQuoteFullyConcealed = ordinary.blockQuoteFullyConcealed,
            fencedCodeModels = ordinary.fencedCodeModels,
            fencedCodeInlays = ordinary.fencedCodeInlays,
            fencedCodeFolds = ordinary.fencedCodeFolds,
            fencedCodeFullyConcealed = ordinary.fencedCodeFullyConcealed,
            fencedCodeInfos = ordinary.fencedCodeInfos,
            indentedCodeModels = ordinary.indentedCodeModels,
            indentedCodeInlays = ordinary.indentedCodeInlays,
            indentedCodeFolds = ordinary.indentedCodeFolds,
            indentedCodeFullyConcealed = ordinary.indentedCodeFullyConcealed,
            listModels = ordinary.listModels,
            listRows = ordinary.listRows,
            listInlays = ordinary.listInlays,
            listFolds = ordinary.listFolds,
            listFullyConcealed = ordinary.listFullyConcealed,
            listMaxDepth = ordinary.listMaxDepth,
            listDepths = ordinary.listDepths,
            listMarkers = ordinary.listMarkers,
            taskRows = ordinary.taskRows,
            checkedTasks = ordinary.checkedTasks,
            taskToggles = ordinary.taskToggles,
            footnoteModels = footnotes.models,
            footnoteReferences = footnotes.references,
            footnoteDefinitions = footnotes.definitions,
            footnoteInlays = footnotes.ownedInlays,
            footnoteFolds = footnotes.ownedFolds,
            footnoteHighlighters = footnotes.ownedHighlighters,
            footnoteFullyPresented = footnotes.fullyPresented,
            footnoteMouseReveals = footnotes.mouseReveals,
            footnoteAccessibilityFallbacks = footnotes.accessibilityFallbacks,
            refreshesApplied = refreshesApplied,
            refreshesScheduled = refreshesScheduled,
            sourceFallbacks = sourceFallbacks,
        )
    }

    fun visualStructureListGeometryEvidence(): String =
        ordinaryPresentation.visualStructureListGeometryEvidence()

    fun headingPilotEvidenceSnapshot(): NativeHeadingPresentationEvidence =
        ordinaryPresentation.headingPilotEvidenceSnapshot()

    fun footnoteEvidenceSnapshot(): NativeFootnotePresentationEvidence =
        footnotePresentation.evidenceSnapshot()

    fun tableEvidenceSnapshot(): NativeTablePresentationEvidence = tablePresentation.evidenceSnapshot()

    fun hostResourceEvidenceSnapshot(): NativeHostResourcePresentationEvidence? =
        hostResources?.evidenceSnapshot()

    fun derivedEvidenceSnapshot(): NativeDerivedPresentationEvidence? =
        derivedPresentation?.evidenceSnapshot()

    internal fun armArtifactDecodeHoldForDiagnostics(): NativeArtifactDecodeHold =
        requireNotNull(derivedPresentation).armArtifactDecodeHoldForDiagnostics()

    fun rawHtmlEvidenceSnapshot(): NativeRawHtmlPresentationEvidence? =
        rawHtmlPresentation?.evidenceSnapshot()

    private fun refreshForScreenReaderTransition() {
        val application = ApplicationManager.getApplication()
        // ScreenReader's property notification can occur outside the EDT. Check lifetime and
        // read the current mode only in the editor's owner thread. An EDT transition revokes
        // old presentation and pending generations before a queued renderer completion.
        val refresh: () -> Unit = {
            if (!disposed && !editor.isDisposed) {
                if (screenReaderNotificationInProgress || sourceOnlyTransitionInProgress ||
                    screenReaderFoldingLease?.reconciliationInProgress == true
                ) {
                    // A nested mode notification must not start another owner
                    // plan or enter an in-progress geometry mutation.
                    deferNestedSourceMode()
                } else {
                    screenReaderNotificationInProgress = true
                    try {
                        // Every transition revokes the previous generation before
                        // planning. Only an actual lease/layout failure with
                        // successful source cleanup is a recoverable warning.
                        val reportLayout: (IllegalStateException) -> Unit = {
                            LOG.warn("MarkFlow native accessibility layout refresh failed", it)
                        }
                        if (ScreenReader.isActive() || revokeAfterScreenReaderLeaseReconciliation(
                                reportLayout, retainNavigationOnLeaseFailure = true,
                            )
                        ) {
                            refreshNow(reportLayout)
                        }
                    } catch (failure: Throwable) {
                        // The platform dispatches property listeners synchronously:
                        // escaping failure can prevent later MarkFlow listeners
                        // from seeing this mode. Revoke only their own presentation
                        // before rethrowing the original prioritized failure.
                        val recovery = runCatching { recoverOwnedSiblingsAfterFailure?.invoke(this) }.exceptionOrNull()
                        throw if (recovery == null) failure else combineNativePresentationFailures(failure, recovery)
                    } finally {
                        screenReaderNotificationInProgress = false
                    }
                }
            }
        }
        if (application.isDispatchThread) refresh() else application.invokeLater(refresh)
    }

    private fun sourceModeChangedSince(active: Boolean, generation: Long): Boolean =
        ScreenReader.isActive() != active || deferredSourceModeGeneration != generation

    private fun sourceSafeLayoutReporter(
        report: ((IllegalStateException) -> Unit)?,
    ): ((IllegalStateException) -> Unit)? = report?.let { onRecovery ->
        { failure ->
            if (ScreenReader.isActive()) {
                // The lease already attempted its verified prior-mode rollback,
                // and the phase-specific helper has completed owner cleanup.
                // A collapsed foreign region or unfinished geometry means actual
                // raw source is not safely exposed; do not report it as fallback.
                val visibility = runCatching {
                    screenReaderFoldingLease?.geometryVerified != false &&
                        editor.foldingModel.allFoldRegions.none {
                            it.isValid && !it.isExpanded && it.startOffset < it.endOffset
                        }
                }
                val visibilityFailure = visibility.exceptionOrNull()
                if (visibilityFailure != null) throw combineNativePresentationFailures(failure, visibilityFailure)
                if (visibility.getOrThrow() != true) {
                    LOG.warn("MarkFlow accessibility ON is incomplete; safe source visibility could not be verified", failure)
                    throw failure
                }
            }
            onRecovery(failure)
        }
    }

    private fun deferNestedSourceMode() {
        sourceRefreshDeferred = true
        deferredSourceModeGeneration += 1
        if (screenReaderFoldingLease?.reconciliationInProgress == true) {
            // The outer lease drain owns model mutation. ON may always retain
            // raw mode, but nested OFF must wait until exact owner cleanup
            // succeeds; otherwise it can re-enable a still-collapsed old fold.
            val active = ScreenReader.isActive()
            if (active || !sourceCleanupPending) screenReaderFoldingLease.reconcile(active)
        }
    }

    /** A failed sibling interrupted the global notification; no replacement planner here. */
    internal fun recoverScreenReaderSourceAfterSiblingFailure() {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (screenReaderNotificationInProgress || sourceOnlyTransitionInProgress ||
            screenReaderFoldingLease?.reconciliationInProgress == true
        ) {
            deferNestedSourceMode()
            return
        }
        revokeAfterScreenReaderLeaseReconciliation()
    }

    private fun revokeAfterScreenReaderLeaseReconciliation(
        reportRecoverableLayout: ((IllegalStateException) -> Unit)? = null,
        retainNavigationOnLeaseFailure: Boolean = false,
    ): Boolean {
        sourceRefreshDeferred = true
        if (sourceOnlyTransitionInProgress) {
            deferNestedSourceMode()
            return false
        }
        sourceOnlyTransitionInProgress = true
        fun revokeLeaseSource() {
            // A verified prior layout may still provide the old explicit link
            // coordinate mapping. An unfinished rollback cannot establish it.
            revokeForSource(retainNavigationOnLeaseFailure && screenReaderFoldingLease?.geometryVerified != false)
        }
        try {
            // If an ON cleanup failed while the model was source-safe, an OFF
            // transition must not re-enable an old still-collapsed owned fold.
            val retryBeforeRestore = !ScreenReader.isActive() && sourceCleanupPending
            if (retryBeforeRestore) revokeForSource()
            val startingMode = ScreenReader.isActive()
            val startingGeneration = deferredSourceModeGeneration
            // Mark cleanup owed *before* geometry can notify the controller.
            // A nested OFF is now deferred even inside the ON acquisition.
            if (!retryBeforeRestore) sourceCleanupPending = true
            if (!reconcileNativeAccessibilityLease(
                    reconcile = { screenReaderFoldingLease?.reconcile(startingMode) },
                    revokeSource = ::revokeLeaseSource,
                    revokeAfterSuccess = !retryBeforeRestore,
                    reportRecoverableLayout = sourceSafeLayoutReporter(reportRecoverableLayout),
                )
            ) return false
            if (sourceModeChangedSince(startingMode, startingGeneration)) {
                // Reconcile the latest mode once after cleanup, including a
                // net-unchanged mode reached through multiple nested requests.
                // The lease now owns bounded reentry without old owned folds.
                if (reportRecoverableLayout == null) {
                    screenReaderFoldingLease?.reconcile(ScreenReader.isActive())
                } else if (!reconcileNativeAccessibilityLease(
                        reconcile = { screenReaderFoldingLease?.reconcile(ScreenReader.isActive()) },
                        revokeSource = ::revokeLeaseSource,
                        revokeAfterSuccess = false,
                        reportRecoverableLayout = sourceSafeLayoutReporter(reportRecoverableLayout),
                    )
                ) return false
            }
            hostResources?.invalidateNavigation()
            return true
        } finally {
            // This also covers an exceptional subsequent direct lease
            // reconciliation, where no source-revocation callback runs.
            if (screenReaderFoldingLease?.geometryVerified == false) hostResources?.invalidateNavigation()
            sourceOnlyTransitionInProgress = false
        }
    }

    private fun revokeForSource(retainValidatedNavigation: Boolean = false) {
        // Drop the authoritative plan and all asynchronous generations without
        // invoking the parser, configuration provider or replacement planners.
        sourceRefreshDeferred = true
        sourceCleanupPending = true
        currentPlan = null
        refreshRequestGeneration += 1
        activityRefreshRequestGeneration += 1
        if (!retainValidatedNavigation) hostResources?.invalidateNavigation()
        try {
            completeNativePresentationDisposal(
                { ordinaryPresentation.clearPresentation() },
                { footnotePresentation.revokeForSource() },
                { tablePresentation.revokeForSource() },
                { hostResources?.revokeForSource(retainValidatedNavigation) },
                { derivedPresentation?.revokeForSource() },
                { rawHtmlPresentation?.revokeForSource() },
            )
        } catch (failure: Throwable) {
            // An owner cleanup failure is not a geometry-only recovery.
            hostResources?.invalidateNavigation()
            throw failure
        }
        sourceCleanupPending = false
    }

    private fun scheduleRefresh() {
        if (disposed) return
        val request = ++refreshRequestGeneration
        refreshesScheduled += 1
        ApplicationManager.getApplication().invokeLater {
            if (disposed || editor.isDisposed || request != refreshRequestGeneration) return@invokeLater
            // Apply the same narrow layout-failure boundary as the transition
            // listener, only for an outstanding accessibility recovery. A failed
            // retry leaves the recovery marker for later settled activity, never
            // schedules itself, and does not turn ordinary refresh errors or
            // cancellation/fatal failures into benign warnings.
            val deferredAccessibilityRetry =
                sourceRefreshDeferred || screenReaderFoldingLease?.restorationDeferred == true
            when {
                deferredAccessibilityRetry -> refreshDeferredAccessibility()
                shouldPlanAsynchronously() -> submitAsyncPlan(request, initialAttach = false)
                else -> refreshNow()
            }
        }
    }

    private fun shouldPlanAsynchronouslyForInitialAttach(): Boolean =
        asyncInitialAttach &&
            !ScreenReader.isActive() &&
            editor.document.textLength >= asyncPlanThresholdChars

    private fun shouldPlanAsynchronously(): Boolean {
        if (ScreenReader.isActive() || sourceCleanupPending) return false
        if (sourceOnlyTransitionInProgress || screenReaderFoldingLease?.reconciliationInProgress == true) return false
        return editor.document.textLength >= asyncPlanThresholdChars
    }

    private fun isAsyncPlanExpired(request: Long): Boolean =
        disposed || editor.isDisposed || request != refreshRequestGeneration

    private fun clearStalePresentationForAsyncReplan() {
        if (currentPlan == null) return
        currentPlan = null
        activityRefreshRequestGeneration += 1
        hostResources?.invalidateNavigation()
        completeNativePresentationDisposal(
            { ordinaryPresentation.clearPresentation() },
            { footnotePresentation.revokeForSource() },
            { tablePresentation.revokeForSource() },
            { hostResources?.revokeForSource(retainValidatedNavigation = false) },
            { derivedPresentation?.suspendVisualPresentationForAsyncReplan() },
            { rawHtmlPresentation?.revokeForSource() },
        )
    }

    private fun revokePresentationForAsyncFailure() {
        currentPlan = null
        activityRefreshRequestGeneration += 1
        hostResources?.invalidateNavigation()
        completeNativePresentationDisposal(
            { ordinaryPresentation.clearPresentation() },
            { footnotePresentation.revokeForSource() },
            { tablePresentation.revokeForSource() },
            { hostResources?.revokeForSource(retainValidatedNavigation = false) },
            { derivedPresentation?.revokeForSource() },
            { rawHtmlPresentation?.revokeForSource() },
        )
    }

    private fun submitAsyncPlan(request: Long, initialAttach: Boolean) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (isAsyncPlanExpired(request)) return
        if (sourceOnlyTransitionInProgress || screenReaderFoldingLease?.reconciliationInProgress == true) {
            deferNestedSourceMode()
            return
        }
        if (!initialAttach) {
            clearStalePresentationForAsyncReplan()
        }
        hostResources?.invalidateNavigation()
        val modeBeforePlan = ScreenReader.isActive()
        val modeGenerationBeforePlan = deferredSourceModeGeneration
        val snapshot = ProjectionSnapshot.capture(editor.document, configGeneration())
        asyncPlansSubmitted += 1
        val candidate = PendingAsyncPlan(
            request = request,
            initialAttach = initialAttach,
            modeBeforePlan = modeBeforePlan,
            modeGenerationBeforePlan = modeGenerationBeforePlan,
            snapshot = snapshot,
        )
        val shouldDispatch = synchronized(asyncPlanLock) {
            if (disposed) return@synchronized false
            pendingAsyncPlan = candidate
            if (asyncPlanRunning) {
                false
            } else {
                asyncPlanRunning = true
                true
            }
        }
        if (!shouldDispatch) return
        // Projection planning operates strictly on the immutable snapshot, so run it
        // off the EDT without holding the IntelliJ read lock against editor writes.
        val dispatchFailure = runCatching {
            asyncPlanExecutor.execute(::drainAsyncPlans)
        }.exceptionOrNull()
        if (dispatchFailure != null) {
            val rejected = synchronized(asyncPlanLock) {
                asyncPlanRunning = false
                pendingAsyncPlan.also { pendingAsyncPlan = null }
            }
            handleAsyncPlanFailure(rejected?.initialAttach ?: initialAttach, dispatchFailure)
        }
    }

    private fun drainAsyncPlans() {
        var completedNormally = false
        try {
            while (true) {
                val job = takeNextAsyncPlanOrStop() ?: break
                executeSingleAsyncPlan(job)
            }
            completedNormally = true
        } finally {
            if (!completedNormally) {
                synchronized(asyncPlanLock) {
                    asyncPlanRunning = false
                    pendingAsyncPlan = null
                }
            }
        }
    }

    private fun takeNextAsyncPlanOrStop(): PendingAsyncPlan? =
        synchronized(asyncPlanLock) {
            val next = pendingAsyncPlan
            pendingAsyncPlan = null
            if (next == null || disposed) {
                asyncPlanRunning = false
                null
            } else {
                next
            }
        }

    private fun executeSingleAsyncPlan(job: PendingAsyncPlan) {
        if (isAsyncPlanExpired(job.request)) return
        val outcome = runCatching { planner(job.snapshot) }
        val failure = outcome.exceptionOrNull()
        if (failure != null && failure.isNativePresentationControlFlow()) {
            if (!isAsyncPlanExpired(job.request)) {
                ApplicationManager.getApplication().invokeLater(
                    {
                        if (!disposed && !editor.isDisposed) asyncPlansRejectedStale += 1
                    },
                    ModalityState.defaultModalityState(),
                )
            }
            return
        }
        if (isAsyncPlanExpired(job.request)) return
        ApplicationManager.getApplication().invokeLater(
            { finishAsyncPlan(job, outcome) },
            ModalityState.defaultModalityState(),
        )
    }

    private fun finishAsyncPlan(
        job: PendingAsyncPlan,
        outcome: Result<NativeProjectionPlan>,
    ) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (isAsyncPlanExpired(job.request)) {
            asyncPlansRejectedStale += 1
            return
        }
        if (sourceOnlyTransitionInProgress || screenReaderFoldingLease?.reconciliationInProgress == true) {
            deferNestedSourceMode()
            return
        }
        if (sourceModeChangedSince(job.modeBeforePlan, job.modeGenerationBeforePlan)) {
            revokeAfterScreenReaderLeaseReconciliation(null)
            return
        }
        val planFailure = outcome.exceptionOrNull()
        if (planFailure != null) {
            handleAsyncPlanFailure(job.initialAttach, planFailure)
            return
        }
        applyResolvedAsyncPlan(
            job.request,
            job.modeBeforePlan,
            job.modeGenerationBeforePlan,
            job.initialAttach,
            outcome.getOrThrow(),
        )
    }

    private fun applyResolvedAsyncPlan(
        request: Long,
        modeBeforePlan: Boolean,
        modeGenerationBeforePlan: Long,
        initialAttach: Boolean,
        plan: NativeProjectionPlan,
    ) {
        val applyOutcome = runCatching { tryApply(plan, reportRecoverableLayout = null) }
        val applyFailure = applyOutcome.exceptionOrNull()
        if (applyFailure != null) {
            handleAsyncPlanFailure(initialAttach, applyFailure)
            return
        }
        val result = applyOutcome.getOrThrow()
        if (result == ProjectionApplyResult.STALE_REJECTED) {
            asyncPlansRejectedStale += 1
            if (!isAsyncPlanExpired(request)) scheduleRefresh()
            return
        }
        if (sourceModeChangedSince(modeBeforePlan, modeGenerationBeforePlan)) {
            revokeAfterScreenReaderLeaseReconciliation(null)
            return
        }
        if (result == ProjectionApplyResult.APPLIED) {
            hostResources?.publishAppliedNavigation(plan)
            asyncPlansApplied += 1
        }
        if (currentPlan != null) sourceRefreshDeferred = false
    }

    private fun handleAsyncPlanFailure(initialAttach: Boolean, failure: Throwable) {
        if (failure.isNativePresentationControlFlow()) {
            asyncPlansRejectedStale += 1
            return
        }
        if (initialAttach) {
            if (onAsyncInitialAttachFailure != null) {
                onAsyncInitialAttachFailure.invoke(this, failure)
                return
            }
            val cleanupFailure = runCatching { disposeAndRetireTree() }.exceptionOrNull()
            val combined = cleanupFailure?.let { combineNativePresentationFailures(failure, it) } ?: failure
            if (combined is Error || cleanupFailure != null) {
                throw combined
            }
            LOG.warn("MarkFlow native async initial attach failed; controller retired for exact source editing", combined)
            return
        }
        val cleanupFailure = runCatching { revokePresentationForAsyncFailure() }.exceptionOrNull()
        val combined = cleanupFailure?.let { combineNativePresentationFailures(failure, it) } ?: failure
        if (combined is Error || cleanupFailure != null) {
            throw combined
        }
        sourceFallbacks += 1
        LOG.warn("MarkFlow native async projection failed; exact source editor remains available", combined)
    }

    /**
     * Mouse reveal handlers move the caret while the IDE is still dispatching the gesture.
     * Caret listeners therefore provide the immediate source-reveal transition, then this
     * coalesced EDT turn performs one final all-owner reconciliation after platform folding and
     * the remaining mouse listeners have settled. Keyboard/programmatic caret moves keep their
     * existing synchronous path.
     */
    private fun schedulePostMouseActivityReconciliation() {
        if (disposed || editor.isDisposed) return
        val request = ++activityRefreshRequestGeneration
        ApplicationManager.getApplication().invokeLater {
            if (disposed || editor.isDisposed || request != activityRefreshRequestGeneration) {
                return@invokeLater
            }
            refreshActivityPresentation()
        }
    }

    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document, configGeneration())

    private fun refreshActivityPresentation() {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        // A folding geometry callback belongs to the outer reconciliation.
        // Its eventual plan handles the current caret; never mutate folds or
        // inlays from a synchronous layout rebuild callback.
        if (sourceOnlyTransitionInProgress || screenReaderNotificationInProgress ||
            screenReaderFoldingLease?.reconciliationInProgress == true
        ) return
        // A source-only revocation (including sibling recovery) and a failed
        // lease restoration are retried only on later settled editor activity.
        if (sourceRefreshDeferred || screenReaderFoldingLease?.restorationDeferred == true) scheduleRefresh()
        val plan = currentPlan ?: return
        if (!matchesCurrentIdentity(plan.identity)) return

        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)
        val caretActivity = CaretActivitySnapshot.capture(editor)

        val richEnabled = isRichPresentationEnabled()
        ordinaryPresentation.refreshActivity(plan, richEnabled, caretActivity)
        footnotePresentation.refreshActivity(plan, richEnabled, caretActivity)
        tablePresentation.refreshActivity(plan, caretActivity)
        hostResources?.refreshActivity(plan, caretActivity)
        derivedPresentation?.refreshActivity(plan, caretActivity)

        neutralityGuard.verifyUnchanged("native presentation activity refresh")
    }

    private fun isRichPresentationEnabled(): Boolean =
        runCatching(richPresentationEnabled).getOrDefault(false)

    private fun requireAlive() {
        check(!disposed) { "native presentation controller is disposed" }
        check(!editor.isDisposed) { "native editor is disposed" }
    }

    internal fun prepareLiveRelease(): Boolean {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (sourceOnlyTransitionInProgress || screenReaderFoldingLease?.reconciliationInProgress == true) return false
        sourceOnlyTransitionInProgress = true
        try {
            // Do not detach the registry or restore a still-live editor until
            // its own folds and other visual ownership have been retired.
            revokeForSource()
            return screenReaderFoldingLease?.prepareLiveRelease() != false
        } finally {
            sourceOnlyTransitionInProgress = false
        }
    }

    internal fun restorationDeferredForDiagnostics(): Boolean =
        screenReaderFoldingLease?.restorationDeferred == true

    internal fun prepareForOwnedEditorRelease() {
        ApplicationManager.getApplication().assertIsDispatchThread()
        ownedEditorBeingReleased = true
    }

    override fun dispose() {
        if (disposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        // Enter terminal state before any child cleanup or synchronous folding/layout
        // callbacks. A failed or reentrant disposal must never re-run presentation owners.
        disposed = true
        synchronized(asyncPlanLock) {
            pendingAsyncPlan = null
        }
        currentPlan = null
        refreshRequestGeneration += 1
        activityRefreshRequestGeneration += 1
        completeNativePresentationDisposal(
            { Disposer.dispose(screenReaderListenerLifetime) },
            { ordinaryPresentation.dispose() },
            { footnotePresentation.dispose() },
            { tablePresentation.dispose() },
            { hostResources?.dispose() },
            { derivedPresentation?.dispose() },
            { rawHtmlPresentation?.let(::retireNativePresentationTree) },
            // Restore ordinary safe policy even if an earlier child fails. Only
            // final owned editor destruction permits skipping an unsafe reenable.
            { screenReaderFoldingLease?.close(ownedEditorBeingReleased) },
        )
    }

    internal fun disposeAndRetireTree() = retireNativePresentationTree(this)

    companion object {
        internal const val DEFAULT_ASYNC_PLAN_THRESHOLD_CHARS = 32_768
        private val LOG = Logger.getInstance(NativePresentationController::class.java)
    }
}


/** Control flow must escape rather than becoming an ordinary logged presentation failure. */
internal fun Throwable.isNativePresentationControlFlow(): Boolean =
    this is CancellationException || this is ControlFlowException

/** The existing accessibility boundary treats only ordinary invalid-layout state as recoverable. */
internal fun Throwable.isRecoverableNativeAccessibilityLayoutFailure(): Boolean =
    this is IllegalStateException && !isNativePresentationControlFlow()

/**
 * Only a failure from the actual lease operation is eligible for layout recovery.
 * Independent source cleanup always runs on failure. Cleanup failure or any
 * nonordinary lease failure propagates, never being relabeled as layout success.
 */
internal fun reconcileNativeAccessibilityLease(
    reconcile: () -> Unit,
    revokeSource: () -> Unit,
    revokeAfterSuccess: Boolean,
    reportRecoverableLayout: ((IllegalStateException) -> Unit)?,
): Boolean {
    val leaseFailure = runCatching(reconcile).exceptionOrNull()
    val sourceFailure = if (revokeAfterSuccess || leaseFailure != null) {
        runCatching(revokeSource).exceptionOrNull()
    } else null
    if (sourceFailure != null) {
        throw if (leaseFailure == null) sourceFailure else combineNativePresentationFailures(leaseFailure, sourceFailure)
    }
    if (leaseFailure != null) {
        if (leaseFailure is IllegalStateException && leaseFailure.isRecoverableNativeAccessibilityLayoutFailure() &&
            reportRecoverableLayout != null
        ) {
            reportRecoverableLayout(leaseFailure)
            return false
        }
        throw leaseFailure
    }
    return true
}

private fun nativePresentationFailurePriority(failure: Throwable): Int = when {
    failure is Error -> 2
    failure.isNativePresentationControlFlow() -> 1
    else -> 0
}

/** First ordinary failure wins; cancellation/fatal errors must never be hidden under it. */
internal fun combineNativePresentationFailures(first: Throwable, next: Throwable): Throwable {
    if (first === next) return first
    val firstPriority = nativePresentationFailurePriority(first)
    val nextPriority = nativePresentationFailurePriority(next)
    if (nextPriority > firstPriority) {
        if (firstPriority == 0) next.addSuppressed(first)
        return next
    }
    // Never attach a cancellation to an error that a caller may log as an
    // ordinary failure. Ordinary secondary evidence remains on the primary.
    if (nextPriority == 0 || nextPriority == 2) first.addSuppressed(next)
    return first
}

/** Attempt each independent cleanup once; preserve actionable failure and cancellation semantics. */
internal fun completeNativePresentationDisposal(vararg operations: () -> Unit) =
    completeNativePresentationCleanup(operations.asList()) { it() }

/** Owner-local independent cleanup, including each exact entry in a snapshot. */
internal fun <T> completeNativePresentationCleanup(items: Iterable<T>, cleanup: (T) -> Unit) {
    var failure: Throwable? = null
    for (item in items) {
        try {
            cleanup(item)
        } catch (next: Throwable) {
            failure = failure?.let { combineNativePresentationFailures(it, next) } ?: next
        }
    }
    failure?.let { throw it }
}


/** Keep an exact owned reference until its cleanup returns successfully. */
internal fun <K, V : Any> MutableMap<K, V>.retireNativeOwnedEntry(key: K, cleanup: (V) -> Unit) {
    val entry = this[key] ?: return
    cleanup(entry)
    if (this[key] === entry) remove(key)
}

/**
 * These MarkFlow owners enter terminal state before cleanup. Capture their
 * original failure directly, then retire registered platform listener children;
 * the second dispose() invocation is inert rather than re-running cleanup.
 */
internal fun retireNativePresentationTree(owner: Disposable) =
    completeNativePresentationDisposal({ owner.dispose() }, { Disposer.dispose(owner) })
