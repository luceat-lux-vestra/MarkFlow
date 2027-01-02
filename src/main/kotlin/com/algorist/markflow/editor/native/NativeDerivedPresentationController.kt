package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererIdentity
import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.renderer.retainOrReplaceRendererRuntime
import com.algorist.markflow.settings.MarkFlowSettingsService
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.google.gson.Gson
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.beans.PropertyChangeListener
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MAX_NATIVE_PRESENTATION_DIMENSION = 4096

internal fun normalizeMermaidPresentationWidth(width: Int): Int? =
    width.takeIf { it > 0 }?.coerceAtMost(MAX_NATIVE_PRESENTATION_DIMENSION)

internal fun mermaidLayoutPolicy(editor: Editor) =
    editorSchemeLayoutPolicy(editor)

internal fun mermaidChromeInset(layoutPolicy: NativePresentationLayoutPolicy): Int =
    layoutPolicy.compactInset() + layoutPolicy.typographicGutter()

internal fun mermaidPresentationAvailableWidth(
    visibleAreaWidth: Int,
    viewportInset: Int,
    mermaidChromeInset: Int,
): Int? {
    if (visibleAreaWidth <= 0) return null
    val contentWidth = max(
        1,
        visibleAreaWidth - max(0, viewportInset) * 2 - max(0, mermaidChromeInset) * 2,
    )
    return normalizeMermaidPresentationWidth(contentWidth)
}

/**
 * Gantt lays out labels inside the raster; pass the live card's content width rather
 * than asking Mermaid to lay out at the outer editor width and then shrinking its result.
 */
internal fun mermaidPresentationAvailableWidth(editor: Editor): Int? {
    val policy = mermaidLayoutPolicy(editor)
    return mermaidPresentationAvailableWidth(
        visibleAreaWidth = editor.scrollingModel.visibleArea.width,
        viewportInset = policy.blockViewportInset(),
        mermaidChromeInset = mermaidChromeInset(policy),
    )
}

/** Revoke the selected host requests before a backend can complete/cancel any of them. */
internal fun <T> revokeNativeRendererRequests(
    pending: MutableMap<String, T>,
    predicate: (T) -> Boolean,
    cancel: (String) -> Unit,
) {
    val requestIds = pending.entries
        .filter { (_, request) -> predicate(request) }
        .map { (requestId, _) -> requestId }
    // A synchronous or reentrant callback cannot regain this or another selected
    // request's ownership, even if the first backend cancellation throws.
    requestIds.forEach { pending.remove(it) }
    var failure: Throwable? = null
    requestIds.forEach { requestId ->
        try {
            cleanupOptionalRuntime { cancel(requestId) }
        } catch (next: Throwable) {
            failure = failure?.let { combineNativePresentationFailures(it, next) } ?: next
        }
    }
    failure?.let { throw it }
}

/** Optional backend failures never block native editing; control flow/fatal errors still escape. */
private fun cleanupOptionalRuntime(operation: () -> Unit) {
    try {
        operation()
    } catch (failure: Throwable) {
        if (failure is Error || failure.isNativePresentationControlFlow()) throw failure
    }
}

internal data class NativeDerivedPresentationEvidence(
    val planIdentity: ProjectionSourceIdentity?,
    val derivedFragments: Int,
    val pendingRequests: Int,
    val decodedArtifacts: Int,
    val ownedInlays: Int,
    val ownedFolds: Int,
    val collapsedFolds: Int,
    val ownedErrorInlays: Int,
    val staleResultsRejected: Long,
    val rendererFailures: Long,
    val missingArtifacts: Long,
    val accessibilityFallbacks: Long,
    val mouseReveals: Long,
    val renderRequests: Long,
    val lastPlanCarriedArtifacts: Int,
)

/**
 * Backend-neutral #148 consumer for one native [Editor].
 *
 * It consumes only [DerivedRendererRuntime] and bounded inert PNG artifacts. It never imports JCEF,
 * Mermaid, KaTeX, browser, navigation, filesystem, or source-mutation APIs. The authoritative
 * Document stays visible until a valid artifact for the exact current source/config generation is
 * available. Active caret/selection ranges always reveal exact source. Screen-reader mode keeps the
 * authoritative Markdown visible and does not request rich presentation artifacts.
 */
internal class NativeDerivedPresentationController(
    private val editor: Editor,
    private var runtime: DerivedRendererRuntime?,
    private val runtimeProvider: (() -> DerivedRendererRuntime?)? = null,
    private val settingsProvider: () -> MarkFlowRuntimeSettings = {
        MarkFlowSettingsService.getInstance().runtimeSettings()
    },
    private val richPresentationEnabled: () -> Boolean = { !ScreenReader.isActive() },
    private val presentationWidthProvider: () -> Int? = {
        mermaidPresentationAvailableWidth(editor)
    },
    private val executeArtifactDecode: ((() -> Unit) -> Unit) = { task ->
        ApplicationManager.getApplication().executeOnPooledThread { task() }
    },
    private val artifactBudget: NativePresentationArtifactBudget = NativePresentationArtifactBudget(),
) : Disposable {
    private val gson = Gson()
    private val pending = LinkedHashMap<String, PendingRequest>()
    private val decoded = LinkedHashMap<ProjectionKey, DecodedArtifact>()
    private val reservedFolds = LinkedHashMap<ProjectionKey, FoldRegion>()
    private val ownedInlays = LinkedHashMap<ProjectionKey, Inlay<*>>()
    private val errorMessages = LinkedHashMap<ProjectionKey, String>()
    private val errorInlays = LinkedHashMap<ProjectionKey, Inlay<*>>()
    private val admissionQueue = NativeViewportAdmissionQueue<ProjectionKey, QueuedRender> {
        it.projection.sourceRange
    }
    private val presentationBatch = artifactBudget.batchFor(editor)
    private val completedDecodes = NativeEdtDeliveryQueue<CompletedDecode>(::flushCompletedDecodes)
    private val activityTracker = NativeRangeActivityTracker<ProjectionKey, NativeDerivedProjection>(
        keyOf = ProjectionKey::of,
        rangeOf = NativeDerivedProjection::sourceRange,
        inclusiveEnd = false,
    )
    private var currentPlanIdentity: ProjectionSourceIdentity? = null
    private var currentPlan: NativeProjectionPlan? = null
    private var currentDerived = emptyList<NativeDerivedProjection>()
    private var currentSettings: MarkFlowRuntimeSettings? = null
    private val foldingListenerLifetime: Disposable =
        Disposer.newDisposable("MarkFlow native derived viewport folding listener")
    private var disposed = false
    private var viewportRefreshGeneration = 0L
    private var viewportAdmissionGeneration = 0L
    private var mermaidDecodeGeneration = 0L
    private var planDecodeGeneration = 0L
    private var activeDecodes = 0
    private var pumpingQueue = false
    private var lastObservedVisibleAreaWidth = editor.scrollingModel.visibleArea.width
    private var lastObservedVisibleArea = Rectangle(editor.scrollingModel.visibleArea)
    private var lastRequestedPresentationWidth: Int? = null
    private var targetPresentationWidth: Int? = null
    private var staleResultsRejected = 0L
    private var nextArtifactDecodeHoldForDiagnostics: NativeArtifactDecodeHold? = null
    private var rendererFailures = 0L
    private var missingArtifacts = 0L
    private var accessibilityFallbacks = 0L
    private var mouseReveals = 0L
    private var renderRequests = 0L
    private var lastPlanCarriedArtifacts = 0

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val newRect = event.newRectangle
            val width = newRect.width
            if (width != lastObservedVisibleAreaWidth) {
                lastObservedVisibleAreaWidth = width
                updateBlockInlayGeometry()
                schedulePresentationWidthRefresh()
            }
            if (newRect != lastObservedVisibleArea) {
                lastObservedVisibleArea = Rectangle(newRect)
                scheduleViewportAdmission()
            }
        }
    }

    private val fontListener = PropertyChangeListener {
        if (disposed || editor.isDisposed) return@PropertyChangeListener
        ApplicationManager.getApplication().invokeLater { updateBlockInlayGeometry() }
        schedulePresentationWidthRefresh()
    }

    private val editorFontListener = PropertyChangeListener { event ->
        if (event.propertyName != EditorEx.PROP_FONT_SIZE_2D || disposed || editor.isDisposed) {
            return@PropertyChangeListener
        }
        ApplicationManager.getApplication().invokeLater { updateBlockInlayGeometry() }
        schedulePresentationWidthRefresh()
    }

    private fun updateBlockInlayGeometry() {
        if (disposed || editor.isDisposed) return
        ownedInlays.forEach { (key, inlay) ->
            if ((key.kind == NativeDerivedProjectionKind.KATEX_DISPLAY ||
                    key.kind == NativeDerivedProjectionKind.MERMAID) && inlay.isValid
            ) {
                inlay.update()
            }
        }
        errorInlays.values.forEach { inlay ->
            if (inlay.isValid) inlay.update()
        }
    }

    private val mouseListener = object : EditorMouseListener {
        override fun mousePressed(event: EditorMouseEvent) {
            // IDEA moves the caret during the default press handling for inline inlays. Reveal
            // inline KaTeX first, while EditorMouseEvent still owns the exact clicked inlay.
            val renderer = event.inlay?.renderer as? NativeRasterInlayRenderer ?: return
            if (!renderer.projection.block) handleMouseReveal(event)
        }

        override fun mouseClicked(event: EditorMouseEvent) {
            // Block Mermaid/display-KaTeX inlays retain the normal click phase; unlike inline
            // inlays their source fold remains stable across the preceding mouse press.
            val renderer = event.inlay?.renderer as? NativeRasterInlayRenderer ?: return
            if (renderer.projection.block) handleMouseReveal(event)
        }
    }

    private val foldingListener = object : FoldingListener {
        override fun onFoldProcessingEnd() {
            if (!disposed && !editor.isDisposed && !presentationBatch.isActive && admissionQueue.hasPendingWork()) {
                scheduleViewportAdmission()
            }
        }
    }

    init {
        ApplicationManager.getApplication().assertIsDispatchThread()
        editor.addEditorMouseListener(mouseListener)
        editor.scrollingModel.addVisibleAreaListener(visibleAreaListener)
        (editor.foldingModel as? FoldingModelEx)?.addListener(foldingListener, foldingListenerLifetime)
        artifactBudget.registerViewportAdmissionListener(NativeArtifactOwner.DERIVED) {
            if (!disposed && !editor.isDisposed && admissionQueue.hasPendingWork()) {
                scheduleViewportAdmission()
            }
        }
        editor.contentComponent.addPropertyChangeListener("font", fontListener)
        (editor as? EditorEx)?.addPropertyChangeListener(editorFontListener)
    }

    /**
     * Immediately drops stale visual inlays, errors, and collapsed folds while an async replan is
     * pending, without discarding bounded decoded artifacts that the replacement plan can carry.
     */
    internal fun suspendVisualPresentationForAsyncReplan() {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        planDecodeGeneration++
        viewportRefreshGeneration++
        viewportAdmissionGeneration++
        admissionQueue.clear()
        currentPlan = null
        errorMessages.clear()
        activityTracker.clear()
        completeNativePresentationDisposal(
            { cancelPending() },
            { clearErrorPresentation() },
            {
                presentationBatch.run(NativeArtifactOwner.DERIVED) {
                    completeNativePresentationDisposal(
                        { completeNativePresentationCleanup(ownedInlays.keys.toList(), ::removeOwnedInlay) },
                        { expandReservedFolds() },
                    )
                }
            },
        )
    }

    private fun expandReservedFolds() {
        if (editor.isDisposed || reservedFolds.isEmpty()) return
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            reservedFolds.values.forEach { fold ->
                if (fold.isValid && !fold.isExpanded) fold.isExpanded = true
            }
        }
    }

    fun revokeForSource() {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        planDecodeGeneration++
        mermaidDecodeGeneration++
        viewportRefreshGeneration++
        viewportAdmissionGeneration++
        admissionQueue.clear()
        artifactBudget.releaseOwner(NativeArtifactOwner.DERIVED)
        currentPlanIdentity = null
        currentPlan = null
        currentDerived = emptyList()
        currentSettings = null
        lastRequestedPresentationWidth = null
        targetPresentationWidth = null
        lastPlanCarriedArtifacts = 0
        decoded.clear()
        errorMessages.clear()
        activityTracker.clear()
        completeNativePresentationDisposal(
            { cancelPending() },
            { clearOwnedPresentation() },
            { clearErrorPresentation() },
        )
    }

    fun applyPlan(plan: NativeProjectionPlan) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()

        // A same-source reapplication (notably screen reader ON/OFF) still revokes
        // asynchronous decodes. Document/config identity alone cannot distinguish it.
        planDecodeGeneration++
        val nextDerived = NativeDerivedProjectionPlanner.plan(plan)
        val richEnabled = runCatching(richPresentationEnabled).getOrDefault(false)
        val presentationWidth = currentPresentationWidth()
        if (presentationWidth != lastRequestedPresentationWidth) mermaidDecodeGeneration++
        val canCarryDecoded = canCarryDecodedForPlan(plan, richEnabled, presentationWidth)

        cancelPendingOrRevoke()
        admissionQueue.clear()
        presentationBatch.run(NativeArtifactOwner.DERIVED) {
            val carriedKeys = reconcileCarriedPresentation(canCarryDecoded, nextDerived)

            currentPlanIdentity = plan.identity
            currentPlan = plan
            currentDerived = nextDerived
            val hasMermaid = currentDerived.any { it.kind == NativeDerivedProjectionKind.MERMAID }
            if (!hasCarriedMermaid(carriedKeys)) {
                lastRequestedPresentationWidth = null
            }
            targetPresentationWidth = if (hasMermaid) {
                presentationWidth ?: lastRequestedPresentationWidth
            } else {
                null
            }
            val survivingCarried = syncCarriedBudgetEntries(carriedKeys)
            lastPlanCarriedArtifacts = survivingCarried.size
            val caretActivity = CaretActivitySnapshot.capture(editor)
            if (plan.status != ProjectionPlanStatus.READY || currentDerived.isEmpty()) {
                activityTracker.clear()
                return@run
            }
            val activeKeys = activityTracker.reset(currentDerived, caretActivity, richEnabled)
            if (!richEnabled) {
                accessibilityFallbacks += currentDerived.size
                return@run
            }
            reconcileCarriedActivity(plan, survivingCarried, activeKeys)
            // Intentionally pass original carriedKeys: any carried item evicted during
            // syncCarriedBudgetEntries is already recorded in admissionQueue.evicted and
            // re-enqueueing it in this same applyPlan pass would thrash under a tight budget.
            scheduleMissingDerivedRenders(plan, carriedKeys, presentationWidth)
        }
    }

    private fun canCarryDecodedForPlan(
        plan: NativeProjectionPlan,
        richEnabled: Boolean,
        presentationWidth: Int?,
    ): Boolean {
        val hasDecodedMermaid = currentDerived.any { projection ->
            projection.kind == NativeDerivedProjectionKind.MERMAID &&
                ProjectionKey.of(projection) in decoded
        }
        val mermaidCarryCompatible =
            !hasDecodedMermaid ||
                (presentationWidth != null && presentationWidth == lastRequestedPresentationWidth)
        return plan.status == ProjectionPlanStatus.READY &&
            richEnabled &&
            currentPlanIdentity?.configGeneration == plan.identity.configGeneration &&
            mermaidCarryCompatible
    }

    private fun cancelPendingOrRevoke() {
        try {
            cancelPending()
        } catch (failure: Throwable) {
            // A postponed replacement must not retain stale derived presentation
            // after cancellation/control flow interrupted its generation handoff.
            val cleanup = runCatching { revokeForSource() }.exceptionOrNull()
            throw if (cleanup == null) failure else combineNativePresentationFailures(failure, cleanup)
        }
    }

    private fun reconcileCarriedPresentation(
        canCarryDecoded: Boolean,
        nextDerived: List<NativeDerivedProjection>,
    ): Set<ProjectionKey> {
        if (canCarryDecoded) {
            val carried = carryForwardStableDecoded(nextDerived)
            if (carried.isEmpty()) {
                artifactBudget.releaseOwner(NativeArtifactOwner.DERIVED)
            }
            return carried
        }
        clearOwnedPresentation()
        clearErrorPresentation()
        decoded.clear()
        errorMessages.clear()
        artifactBudget.releaseOwner(NativeArtifactOwner.DERIVED)
        return emptySet()
    }

    private fun syncCarriedBudgetEntries(carriedKeys: Set<ProjectionKey>): Set<ProjectionKey> {
        artifactBudget.releaseOwner(NativeArtifactOwner.DERIVED)
        if (carriedKeys.isEmpty()) return emptySet()
        val viewport = artifactBudget.viewportWindow(editor)
        currentDerived.forEach { projection ->
            val key = ProjectionKey.of(projection)
            if (key in carriedKeys) {
                decoded[key]?.let { artifact ->
                    artifactBudget.record(
                        owner = NativeArtifactOwner.DERIVED,
                        key = key,
                        image = artifact.image,
                        sourceRange = projection.sourceRange,
                        currentViewport = viewport,
                    ) { evictedAtWindow, evictedPixels, evictedBytes ->
                        evictDecodedArtifact(key, projection, evictedAtWindow, evictedPixels, evictedBytes)
                    }
                }
            }
        }
        return carriedKeys.filterTo(LinkedHashSet()) { it in decoded }
    }

    private fun hasCarriedMermaid(carriedKeys: Set<ProjectionKey>): Boolean =
        currentDerived.any { projection ->
            projection.kind == NativeDerivedProjectionKind.MERMAID &&
                ProjectionKey.of(projection) in carriedKeys
        }

    private fun scheduleMissingDerivedRenders(
        plan: NativeProjectionPlan,
        carriedKeys: Set<ProjectionKey>,
        presentationWidth: Int?,
    ) {
        val projectionsToRender = currentDerived.filter { ProjectionKey.of(it) !in carriedKeys }
        if (projectionsToRender.isEmpty()) return
        if (runtimeForRequest() == null) {
            rendererFailures += projectionsToRender.size
            return
        }
        val settings = runCatching(settingsProvider).getOrElse {
            rendererFailures += projectionsToRender.size
            return
        }
        currentSettings = settings
        projectionsToRender.forEach { projection ->
            // Reserve the exact derived source range while it is still expanded. This keeps exact
            // Markdown visible while rendering is pending/queued, and prevents later platform
            // Markdown folding from claiming the same range before the renderer artifact arrives.
            reserveFold(projection)
            val key = ProjectionKey.of(projection)
            admissionQueue.enqueue(
                key,
                QueuedRender(
                    planIdentity = plan.identity,
                    projection = projection,
                    presentationWidth = presentationWidth,
                ),
            )
        }
        pumpRenderQueue()
    }

    private fun reconcileCarriedActivity(
        plan: NativeProjectionPlan,
        carriedKeys: Set<ProjectionKey>,
        activeKeys: Set<ProjectionKey>,
    ) {
        if (carriedKeys.isEmpty()) return
        currentDerived.forEach { projection ->
            val key = ProjectionKey.of(projection)
            if (key in carriedKeys) {
                applyDerivedActivityFor(plan.identity, projection, active = key in activeKeys)
            }
        }
    }

    private fun applyDerivedActivityFor(
        identity: ProjectionSourceIdentity,
        projection: NativeDerivedProjection,
        active: Boolean,
    ) {
        val key = ProjectionKey.of(projection)
        if (active) {
            revealOwned(key)
            removeErrorInlay(key)
        } else {
            decoded[key]?.let { artifact -> installIfCurrent(identity, projection, artifact) }
            errorMessages[key]?.let { message -> installErrorIfCurrent(identity, projection, message) }
        }
    }

    internal fun refreshMermaidPresentationWidth(width: Int) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        val normalizedWidth = normalizeMermaidPresentationWidth(width) ?: return
        if (normalizedWidth == targetPresentationWidth) return

        val plan = currentPlan ?: return
        if (plan.status != ProjectionPlanStatus.READY ||
            plan.identity != currentPlanIdentity ||
            !matchesCurrentIdentity(plan.identity) ||
            !runCatching(richPresentationEnabled).getOrDefault(false)
        ) {
            return
        }

        val mermaid = currentDerived.filter { it.kind == NativeDerivedProjectionKind.MERMAID }
        if (mermaid.isEmpty()) return

        // PNG decoding outlives pending renderer requests. Revoke before releasing their inlays.
        mermaidDecodeGeneration++
        targetPresentationWidth = normalizedWidth
        admissionQueue.removeIf { _, queued -> queued.projection.kind == NativeDerivedProjectionKind.MERMAID }
        completeNativePresentationDisposal(
            {
                cancelPending { pendingRequest ->
                    pendingRequest.projection.kind == NativeDerivedProjectionKind.MERMAID
                }
            },
            {
                presentationBatch.run(NativeArtifactOwner.DERIVED) {
                    mermaid.forEach { projection ->
                        val key = ProjectionKey.of(projection)
                        decoded.remove(key)
                        artifactBudget.release(NativeArtifactOwner.DERIVED, key)
                        errorMessages.remove(key)
                        releaseOwned(key)
                        removeErrorInlay(key)
                    }
                }
            },
        )

        presentationBatch.run(NativeArtifactOwner.DERIVED) {
            if (runtimeForRequest() == null) {
                rendererFailures += mermaid.size
                return@run
            }
            val settings = runCatching(settingsProvider).getOrNull()
            if (settings == null) {
                rendererFailures += mermaid.size
                return@run
            }
            currentSettings = settings

            mermaid.forEach { projection ->
                reserveFold(projection)
                val key = ProjectionKey.of(projection)
                admissionQueue.enqueue(
                    key,
                    QueuedRender(
                        planIdentity = plan.identity,
                        projection = projection,
                        presentationWidth = normalizedWidth,
                    ),
                )
            }
            pumpRenderQueue()
            refreshActivity(plan)
        }
    }

    internal fun refreshViewportAdmission() {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        val plan = currentPlan ?: return
        if (currentDerived.isEmpty()) return
        if (plan.status != ProjectionPlanStatus.READY ||
            plan.identity != currentPlanIdentity ||
            !matchesCurrentIdentity(plan.identity) ||
            !runCatching(richPresentationEnabled).getOrDefault(false)
        ) {
            return
        }
        val viewport = artifactBudget.viewportWindow(editor)
        admissionQueue.promoteEvictedInViewport(
            viewport = viewport,
            inFlightCount = pending.size + activeDecodes,
        ) { extraArtifacts, extraPixels, extraBytes ->
            artifactBudget.canFitWithoutEvictingVisible(extraArtifacts, extraPixels, extraBytes, viewport)
        }
        touchVisibleDecoded(viewport)
        pumpRenderQueue()
    }

    private fun scheduleViewportAdmission() {
        if (disposed || editor.isDisposed) return
        val requestGeneration = ++viewportAdmissionGeneration
        ApplicationManager.getApplication().invokeLater {
            if (disposed || editor.isDisposed || requestGeneration != viewportAdmissionGeneration) {
                return@invokeLater
            }
            refreshViewportAdmission()
        }
    }

    private fun pumpRenderQueue() {
        if (pumpingQueue || disposed || editor.isDisposed) return
        if (!runCatching(richPresentationEnabled).getOrDefault(false)) return
        val viewport = artifactBudget.viewportWindow(editor)
        touchVisibleDecoded(viewport)
        // Keep JCEF initialization lazy when there is no queued work to dispatch.
        if (!admissionQueue.hasQueued()) return
        val selectedRuntime = runtimeForRequest() ?: return
        val settings = currentSettings ?: runCatching(settingsProvider).getOrNull() ?: return
        currentSettings = settings
        pumpingQueue = true
        try {
            dispatchAdmittedRenders(selectedRuntime, settings, viewport)
        } finally {
            pumpingQueue = false
        }
    }

    private fun touchVisibleDecoded(viewport: NativeViewportWindow) {
        if (decoded.isEmpty()) return
        currentDerived.forEach { projection ->
            val key = ProjectionKey.of(projection)
            if (key in decoded && viewport.admits(projection.sourceRange)) {
                artifactBudget.touch(NativeArtifactOwner.DERIVED, key)
            }
        }
    }

    private fun dispatchAdmittedRenders(
        selectedRuntime: DerivedRendererRuntime,
        settings: MarkFlowRuntimeSettings,
        viewport: NativeViewportWindow,
    ) {
        val anchorOffset = editor.caretModel.primaryCaret.offset
        while (
            !disposed &&
            !editor.isDisposed &&
            pending.size + activeDecodes < artifactBudget.maxInFlightDerivedRequests
        ) {
            val (key, queued) = admissionQueue.pollNextAdmitted(viewport, anchorOffset) ?: break
            if (!isCurrent(queued.planIdentity) || key in decoded) continue
            // Reserve the exact derived source range while it is still expanded. This keeps exact
            // Markdown visible while rendering is pending, but prevents later platform Markdown
            // folding from claiming the same range before the renderer artifact arrives.
            reserveFold(queued.projection)
            request(
                selectedRuntime,
                queued.planIdentity,
                queued.projection,
                settings,
                presentationWidth = queued.presentationWidth,
            )
        }
    }

    private fun schedulePresentationWidthRefresh() {
        if (disposed || editor.isDisposed) return
        val requestGeneration = ++viewportRefreshGeneration
        ApplicationManager.getApplication().invokeLater {
            if (disposed || editor.isDisposed || requestGeneration != viewportRefreshGeneration) {
                return@invokeLater
            }
            val width = currentPresentationWidth() ?: return@invokeLater
            refreshMermaidPresentationWidth(width)
        }
    }

    private fun currentPresentationWidth(): Int? =
        presentationWidthProvider()?.let(::normalizeMermaidPresentationWidth)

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
            hasOwned = ownedInlays.isNotEmpty() || errorInlays.isNotEmpty(),
            batchOwner = NativeArtifactOwner.DERIVED,
            onDisableRich = {
                currentDerived.forEach { projection ->
                    val key = ProjectionKey.of(projection)
                    revealOwned(key)
                    removeErrorInlay(key)
                }
            },
            onFullEnable = { activeKeys ->
                currentDerived.forEach { projection ->
                    applyDerivedActivityFor(plan.identity, projection, active = ProjectionKey.of(projection) in activeKeys)
                }
            },
            onIncremental = { toActivate, toDeactivate ->
                toActivate.forEach { key ->
                    revealOwned(key)
                    removeErrorInlay(key)
                }
                toDeactivate.forEach { projection ->
                    applyDerivedActivityFor(plan.identity, projection, active = false)
                }
            },
        )
    }

    /**
     * Preserve already-decoded presentation for source-identical projections across a Document
     * generation change. IntelliJ fold/inlay ranges track edits, so their current offsets provide
     * the authoritative remap target after an edit elsewhere in the document.
     *
     * A projection being edited changes its renderer source and is therefore never carried. Only
     * unrelated, source-identical projections survive the plan replacement without a visible
     * source/rendered oscillation or redundant renderer request.
     */
    private fun carryForwardStableDecoded(
        nextDerived: List<NativeDerivedProjection>,
    ): Set<ProjectionKey> {
        if (decoded.isEmpty() || reservedFolds.isEmpty()) {
            clearOwnedPresentation()
            clearErrorPresentation()
            decoded.clear()
            errorMessages.clear()
            return emptySet()
        }

        val oldProjectionByKey = currentDerived.associateBy { ProjectionKey.of(it) }
        val carriedOldKeys = linkedSetOf<ProjectionKey>()
        val carriedNextKeys = linkedSetOf<ProjectionKey>()
        val nextDecoded = LinkedHashMap<ProjectionKey, DecodedArtifact>()
        val nextFolds = LinkedHashMap<ProjectionKey, FoldRegion>()
        val nextInlays = LinkedHashMap<ProjectionKey, Inlay<*>>()

        decoded.forEach { (oldKey, artifact) ->
            val oldProjection = oldProjectionByKey[oldKey] ?: return@forEach
            val fold = reservedFolds[oldKey]?.takeIf(FoldRegion::isValid) ?: return@forEach
            val nextProjection = nextDerived.firstOrNull { candidate ->
                val candidateKey = ProjectionKey.of(candidate)
                candidateKey !in carriedNextKeys &&
                    candidate.kind == oldProjection.kind &&
                    candidate.source == oldProjection.source &&
                    candidate.sourceRange.startOffset == fold.startOffset &&
                    candidate.sourceRange.endOffset == fold.endOffset
            } ?: return@forEach

            val nextKey = ProjectionKey.of(nextProjection)
            carriedOldKeys += oldKey
            carriedNextKeys += nextKey
            nextDecoded[nextKey] = artifact
            nextFolds[nextKey] = fold

            ownedInlays[oldKey]?.takeIf { it.isValid }?.let { inlay ->
                (inlay.renderer as? NativeRasterInlayRenderer)?.projection = nextProjection
                nextInlays[nextKey] = inlay
            }
        }

        val staleOwnedKeys = linkedSetOf<ProjectionKey>().apply {
            addAll(reservedFolds.keys)
            addAll(ownedInlays.keys)
            removeAll(carriedOldKeys)
        }
        staleOwnedKeys.forEach(::releaseOwned)

        clearErrorPresentation()
        errorMessages.clear()

        decoded.clear()
        decoded.putAll(nextDecoded)
        reservedFolds.clear()
        reservedFolds.putAll(nextFolds)
        ownedInlays.clear()
        ownedInlays.putAll(nextInlays)

        return carriedNextKeys
    }

    fun evidenceSnapshot(): NativeDerivedPresentationEvidence = NativeDerivedPresentationEvidence(
        planIdentity = currentPlanIdentity,
        derivedFragments = currentDerived.size,
        pendingRequests = pending.size,
        decodedArtifacts = decoded.size,
        ownedInlays = ownedInlays.values.count { it.isValid },
        ownedFolds = reservedFolds.values.count { it.isValid },
        collapsedFolds = reservedFolds.values.count { it.isValid && !it.isExpanded },
        ownedErrorInlays = errorInlays.values.count { it.isValid },
        staleResultsRejected = staleResultsRejected,
        rendererFailures = rendererFailures,
        missingArtifacts = missingArtifacts,
        accessibilityFallbacks = accessibilityFallbacks,
        mouseReveals = mouseReveals,
        renderRequests = renderRequests,
        lastPlanCarriedArtifacts = lastPlanCarriedArtifacts,
    )

    /**
     * Direct product interaction for #351. IntelliJ resolves the clicked inlay before dispatch,
     * so accept only a currently owned native derived raster and never infer ownership from pixels.
     * Revealing expands the exact source fold without mutating the Document, then places the
     * primary caret at the renderer-input boundary so normal editor typing can start immediately.
     */
    internal fun revealDerivedAt(event: EditorMouseEvent): Boolean {
        if (disposed || editor.isDisposed || event.isConsumed) return false
        if (event.editor !== editor || event.area != EditorMouseEventArea.EDITING_AREA) return false
        if (event.mouseEvent.button != MouseEvent.BUTTON1) return false
        if (currentPlanIdentity?.let(::matchesCurrentIdentity) != true) return false
        val renderer = event.inlay?.renderer as? NativeRasterInlayRenderer ?: return false
        val projection = renderer.projection
        val key = ProjectionKey.of(projection)
        val inlay = ownedInlays[key] ?: return false
        val fold = reservedFolds[key] ?: return false
        if (!inlay.isValid || inlay.renderer !== renderer || !fold.isValid) return false

        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)
        revealOwned(key)
        activityTracker.markRevealed(key)
        if (!fold.isValid || !fold.isExpanded) return false

        editor.selectionModel.removeSelection()
        editor.caretModel.primaryCaret.moveToOffset(projection.contentRange.startOffset)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        mouseReveals += 1

        neutralityGuard.verifyUnchanged("derived inlay source reveal")
        return true
    }

    internal fun handleMouseReveal(event: EditorMouseEvent): Boolean {
        val revealed = revealDerivedAt(event)
        if (revealed) event.consume()
        return revealed
    }

    private fun request(
        selectedRuntime: DerivedRendererRuntime,
        planIdentity: ProjectionSourceIdentity,
        projection: NativeDerivedProjection,
        settings: MarkFlowRuntimeSettings,
        presentationWidth: Int?,
    ) {
        val requestId = "native-${REQUEST_SEQUENCE.incrementAndGet()}"
        val rendererIdentity = DerivedRendererIdentity(
            sourceGeneration = buildString {
                append(planIdentity.modificationStamp)
                append(':')
                append(projection.sourceRange.startOffset)
                append(':')
                append(projection.sourceRange.endOffset)
            },
            configGeneration = planIdentity.configGeneration.toString(),
        )
        val configJson = when (projection.kind) {
            NativeDerivedProjectionKind.MERMAID -> {
                val config = linkedMapOf<String, Any>("runtimeSettings" to settings)
                presentationWidth?.let { width ->
                    config["presentationWidthPx"] = width
                    lastRequestedPresentationWidth = width
                }
                gson.toJson(config)
            }
            NativeDerivedProjectionKind.KATEX_INLINE,
            NativeDerivedProjectionKind.KATEX_DISPLAY,
            -> gson.toJson(
                mapOf(
                    "displayMode" to projection.block,
                    "displayDensity" to settings.katexDisplayDensity,
                    "baseFontSizePx" to settings.baseFontSizePx,
                    "foreground" to settings.ideColorScheme["foreground"],
                )
            )
        }
        val request = DerivedRendererRuntimeRequest(
            requestId = requestId,
            kind = projection.kind.rendererKind,
            source = projection.source,
            configJson = configJson,
            identity = rendererIdentity,
        )
        pending[requestId] = PendingRequest(
            planIdentity = planIdentity,
            projection = projection,
            rendererIdentity = rendererIdentity,
            mermaidErrorDisplay = settings.mermaidErrorDisplay,
            mermaidErrorMessage = settings.mermaidSyntaxErrorMessage,
        )
        renderRequests += 1
        selectedRuntime.render(request) { result -> onRendererResult(requestId, result) }
    }

    private fun onRendererResult(requestId: String, result: DerivedRendererRuntimeResult) {
        onEdt {
            val expected = pending.remove(requestId) ?: return@onEdt
            if (disposed || editor.isDisposed) return@onEdt
            try {
                if (result.identity != expected.rendererIdentity || !isCurrent(expected.planIdentity)) {
                    staleResultsRejected += 1
                    if (isCurrent(expected.planIdentity)) {
                        releaseOwned(ProjectionKey.of(expected.projection))
                    }
                    return@onEdt
                }
                if (result.status != "success") {
                    rendererFailures += 1
                    val key = ProjectionKey.of(expected.projection)
                    releaseOwned(key)
                    LOG.warn(
                        "MarkFlow native derived renderer failed kind=${expected.projection.kind} " +
                            "code=${result.code ?: "unknown"} retryable=${result.retryable}"
                    )
                    if (
                        expected.projection.kind == NativeDerivedProjectionKind.MERMAID &&
                        expected.mermaidErrorDisplay == MERMAID_INLINE_ERROR_BOX
                    ) {
                        val message = expected.mermaidErrorMessage.take(MAX_ERROR_MESSAGE_CHARS)
                        errorMessages[key] = message
                        if (!isActive(expected.projection)) {
                            installErrorIfCurrent(expected.planIdentity, expected.projection, message)
                        } else {
                            activityTracker.markRevealed(key)
                        }
                    }
                    return@onEdt
                }
                val artifact = result.presentationArtifact
                if (artifact == null) {
                    missingArtifacts += 1
                    releaseOwned(ProjectionKey.of(expected.projection))
                    return@onEdt
                }
                decodeArtifactAsync(expected, artifact)
            } finally {
                pumpRenderQueue()
            }
        }
    }

    /** Only the isolated owned-editor probe can request a one-shot real decode witness. */
    internal fun armArtifactDecodeHoldForDiagnostics(): NativeArtifactDecodeHold {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        check(!System.getProperty(OwnedNativeFileEditorRuntimeProbe.OUTPUT_PROPERTY).isNullOrBlank()) {
            "artifact decode hold requires isolated owned-editor probe"
        }
        check(nextArtifactDecodeHoldForDiagnostics == null) { "artifact decode hold already armed" }
        return NativeArtifactDecodeHold(executeArtifactDecode).also { nextArtifactDecodeHoldForDiagnostics = it }
    }

    private fun decodeArtifactAsync(
        expected: PendingRequest,
        artifact: DerivedRendererPresentationArtifact,
    ) {
        val decodeGeneration = planDecodeGeneration
        val mermaidGeneration = mermaidDecodeGeneration.takeIf {
            expected.projection.kind == NativeDerivedProjectionKind.MERMAID
        }
        // Only this exact captured task may acknowledge its own stale EDT delivery.
        // Other pending decodes cannot satisfy the diagnostic observation.
        var heldWitness: NativeArtifactDecodeHold? = null
        var decodeCounted = false
        activeDecodes += 1
        val decodeTask: () -> Unit = {
            val decodedArtifact = decodeArtifact(artifact)
            val onCounted = {
                if (!decodeCounted) {
                    decodeCounted = true
                    activeDecodes = max(0, activeDecodes - 1)
                }
            }
            completedDecodes.offer(
                CompletedDecode(
                    expected = expected,
                    decodeGeneration = decodeGeneration,
                    mermaidGeneration = mermaidGeneration,
                    decodedArtifact = decodedArtifact,
                    heldWitness = heldWitness,
                    onCounted = onCounted,
                ),
            )
        }
        // A real accepted backend artifact has already arrived at this point. No
        // synthetic result is injected. Default production scheduling is unchanged.
        val hold = nextArtifactDecodeHoldForDiagnostics
        if (hold?.capture(expected.projection.kind.name, artifact, decodeTask) == true) {
            heldWitness = hold
        } else {
            var scheduled = false
            try {
                executeArtifactDecode(decodeTask)
                scheduled = true
            } finally {
                if (!scheduled && !decodeCounted) {
                    decodeCounted = true
                    activeDecodes = max(0, activeDecodes - 1)
                }
            }
        }
    }

    private fun flushCompletedDecodes(batch: List<CompletedDecode>) {
        if (batch.isEmpty()) return
        try {
            var batchFailure = collectBatchDeliveryFailures(batch) { it.onCounted() }
            if (!disposed && !editor.isDisposed) {
                val toInstall = mutableListOf<RecordedDecode>()
                presentationBatch.run(NativeArtifactOwner.DERIVED) {
                    // Step A: validate, record, and resolve all evictions inside one folding batch.
                    val recordFailure = collectBatchDeliveryFailures(batch) { item ->
                        recordCompletedDecode(item, toInstall)
                    }
                    batchFailure = mergeBatchDeliveryFailure(batchFailure, recordFailure)
                    // Step B: reserve/collapse folds and queue inlays only for surviving artifacts.
                    val installFailure = collectBatchDeliveryFailures(toInstall) { recorded ->
                        installRecordedDecode(recorded)
                    }
                    batchFailure = mergeBatchDeliveryFailure(batchFailure, installFailure)
                }
            }
            batchFailure?.let { throw it }
        } finally {
            if (!disposed && !editor.isDisposed) {
                pumpRenderQueue()
            }
        }
    }

    private fun isStaleDecode(item: CompletedDecode): Boolean {
        val generationMismatch = item.decodeGeneration != planDecodeGeneration
        val mermaidMismatch = item.mermaidGeneration != null && item.mermaidGeneration != mermaidDecodeGeneration
        return generationMismatch || mermaidMismatch || !isCurrent(item.expected.planIdentity)
    }

    private fun recordCompletedDecode(
        item: CompletedDecode,
        toInstall: MutableList<RecordedDecode>,
    ) {
        val expected = item.expected
        val decodedArtifact = item.decodedArtifact
        if (isStaleDecode(item)) {
            staleResultsRejected += 1
            // A failed decode is still stale, but cannot prove that a valid
            // decoded artifact was prevented from installing rich presentation.
            if (decodedArtifact != null) item.heldWitness?.acknowledgeStaleRejection()
            return
        }
        val key = ProjectionKey.of(expected.projection)
        if (decodedArtifact == null) {
            missingArtifacts += 1
            releaseOwned(key)
            return
        }
        decoded[key] = decodedArtifact
        val currentViewport = artifactBudget.viewportWindow(editor)
        try {
            artifactBudget.record(
                owner = NativeArtifactOwner.DERIVED,
                key = key,
                image = decodedArtifact.image,
                sourceRange = expected.projection.sourceRange,
                currentViewport = currentViewport,
            ) { evictedAtWindow, evictedPixels, evictedBytes ->
                evictDecodedArtifact(key, expected.projection, evictedAtWindow, evictedPixels, evictedBytes)
            }
        } finally {
            if (decoded[key] === decodedArtifact) {
                toInstall += RecordedDecode(key, expected, decodedArtifact)
            }
        }
    }

    private fun installRecordedDecode(recorded: RecordedDecode) {
        if (decoded[recorded.key] !== recorded.artifact) return
        if (!isActive(recorded.expected.projection)) {
            installIfCurrent(recorded.expected.planIdentity, recorded.expected.projection, recorded.artifact)
        } else {
            activityTracker.markRevealed(recorded.key)
        }
    }

    private fun decodeArtifact(artifact: DerivedRendererPresentationArtifact): DecodedArtifact? {
        if (artifact.mediaType != "image/png") return null
        if (artifact.width !in 1..MAX_ARTIFACT_DIMENSION || artifact.height !in 1..MAX_ARTIFACT_DIMENSION) return null
        if (artifact.width.toLong() * artifact.height.toLong() > MAX_ARTIFACT_PIXELS) return null
        val bytes = runCatching { Base64.getDecoder().decode(artifact.contentBase64) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_DECODED_PNG_BYTES) return null
        val image = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return null
        if (image.width != artifact.width || image.height != artifact.height) return null
        return DecodedArtifact(image)
    }

    private fun installIfCurrent(
        planIdentity: ProjectionSourceIdentity,
        projection: NativeDerivedProjection,
        artifact: DecodedArtifact,
    ) {
        if (!isCurrent(planIdentity)) return
        val key = ProjectionKey.of(projection)
        if (isActive(projection)) {
            revealOwned(key)
            return
        }
        removeErrorInlay(key)

        val fold = reserveFold(projection) ?: return
        if (ownedInlays[key]?.isValid == true && fold.isValid && !fold.isExpanded) return
        removeOwnedInlay(key)

        val neutralityGuard = NativeDocumentNeutralityGuard(editor.document)
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            if (fold.isValid) fold.isExpanded = false
        }
        if (!fold.isValid || fold.isExpanded) return

        presentationBatch.afterFolding(
            onAbort = {
                presentationBatch.runAfterInlayFolding {
                    if (fold.isValid) fold.isExpanded = true
                }
            },
        ) {
            if (!canInstallDerivedInlay(key, planIdentity, projection, artifact)) {
                presentationBatch.runAfterInlayFolding {
                    if (fold.isValid) fold.isExpanded = true
                }
                return@afterFolding
            }
            if (ownedInlays[key]?.isValid == true || !fold.isValid || fold.isExpanded) return@afterFolding
            val renderer = NativeRasterInlayRenderer(
                editor = editor,
                projection = projection,
                image = artifact.image,
                settingsProvider = settingsProvider,
            )
            val inlay = if (projection.block) {
                editor.inlayModel.addBlockElement(
                    projection.sourceRange.endOffset,
                    true,
                    true,
                    0,
                    renderer,
                )
            } else {
                editor.inlayModel.addInlineElement(
                    projection.sourceRange.endOffset,
                    true,
                    renderer,
                )
            }
            if (inlay == null) {
                presentationBatch.runAfterInlayFolding {
                    if (fold.isValid) fold.isExpanded = true
                }
                return@afterFolding
            }
            ownedInlays[key] = inlay

            neutralityGuard.verifyUnchanged("native derived presentation")
        }
    }

    private fun canInstallDerivedInlay(
        key: ProjectionKey,
        planIdentity: ProjectionSourceIdentity,
        projection: NativeDerivedProjection,
        artifact: DecodedArtifact,
    ): Boolean {
        if (disposed || decoded[key] !== artifact) return false
        return isCurrent(planIdentity) && !isActive(projection)
    }

    private fun reserveFold(projection: NativeDerivedProjection): FoldRegion? {
        val key = ProjectionKey.of(projection)
        reservedFolds[key]?.takeIf(FoldRegion::isValid)?.let { return it }
        reservedFolds.remove(key)

        var fold: FoldRegion? = null
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            fold = editor.foldingModel.addFoldRegion(
                projection.sourceRange.startOffset,
                projection.sourceRange.endOffset,
                ZERO_WIDTH_PLACEHOLDER,
            )
        }
        return fold?.also { installed ->
            // addFoldRegion starts expanded. Keep it that way until a valid artifact is decoded.
            reservedFolds[key] = installed
        }
    }

    private fun installErrorIfCurrent(
        planIdentity: ProjectionSourceIdentity,
        projection: NativeDerivedProjection,
        message: String,
    ) {
        if (!isCurrent(planIdentity) || isActive(projection)) return
        val key = ProjectionKey.of(projection)
        if (errorInlays[key]?.isValid == true) return
        removeErrorInlay(key)
        presentationBatch.afterFolding {
            if (disposed || !isCurrent(planIdentity) || isActive(projection)) return@afterFolding
            if (errorInlays[key]?.isValid == true) return@afterFolding
            val inlay = editor.inlayModel.addBlockElement(
                projection.sourceRange.endOffset,
                true,
                true,
                0,
                NativeDerivedErrorInlayRenderer(editor, message),
            ) ?: return@afterFolding
            errorInlays[key] = inlay
        }
    }

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        runCatching(richPresentationEnabled).getOrDefault(false) &&
            currentPlanIdentity == identity && matchesCurrentIdentity(identity)

    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document)

    private fun isActive(projection: NativeDerivedProjection): Boolean {
        val range = projection.sourceRange
        return editor.caretModel.allCarets.any { caret ->
            (caret.offset >= range.startOffset && caret.offset < range.endOffset) ||
                (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
        }
    }

    private fun runtimeForRequest(): DerivedRendererRuntime? {
        runtime = retainOrReplaceRendererRuntime(runtime, runtimeProvider)
        return runtime?.takeIf { it.acceptsRequests }
    }

    private fun cancelPending(
        selectedRuntime: DerivedRendererRuntime? = runtime,
        predicate: (PendingRequest) -> Boolean = { true },
    ) {
        revokeNativeRendererRequests(pending, predicate) { selectedRuntime?.cancel(it) }
    }

    private fun clearOwnedPresentation() {
        presentationBatch.run(NativeArtifactOwner.DERIVED) {
            completeNativePresentationDisposal(
                { completeNativePresentationCleanup(ownedInlays.keys.toList(), ::removeOwnedInlay) },
                {
                    if (editor.isDisposed) {
                        reservedFolds.clear()
                    } else if (reservedFolds.isNotEmpty()) {
                        completeNativePresentationCleanup(reservedFolds.keys.toList()) { key ->
                            reservedFolds.retireNativeOwnedEntry(key) { fold ->
                                if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
                            }
                        }
                    }
                },
            )
        }
    }

    private fun revealOwned(key: ProjectionKey) {
        removeOwnedInlay(key)
        val fold = reservedFolds[key] ?: return
        if (!fold.isValid || editor.isDisposed) return
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            if (fold.isValid) fold.isExpanded = true
        }
    }

    private fun releaseOwned(key: ProjectionKey) = completeNativePresentationDisposal(
        { removeOwnedInlay(key) },
        {
            reservedFolds.retireNativeOwnedEntry(key) { fold ->
                if (fold.isValid && !editor.isDisposed) {
                    editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                        if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
                    }
                }
            }
        },
    )

    private fun removeOwnedInlay(key: ProjectionKey) = ownedInlays.retireNativeOwnedEntry(key) { inlay ->
        presentationBatch.disposeInlay(inlay)
    }

    private fun clearErrorPresentation() {
        presentationBatch.run(NativeArtifactOwner.DERIVED) {
            completeNativePresentationCleanup(errorInlays.keys.toList(), ::removeErrorInlay)
        }
    }

    private fun removeErrorInlay(key: ProjectionKey) = errorInlays.retireNativeOwnedEntry(key) { inlay ->
        presentationBatch.disposeInlay(inlay)
    }

    private fun requireAlive() {
        check(!disposed) { "native derived presentation controller is disposed" }
        check(!editor.isDisposed) { "native editor is disposed" }
    }

    override fun dispose() {
        if (disposed) return
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeAndWait { dispose() }
            return
        }
        // Commit terminal ownership before any callbacks, even if cancellation
        // or runtime disposal throws. Every independent cleanup is attempted once.
        disposed = true
        viewportRefreshGeneration += 1
        viewportAdmissionGeneration += 1
        planDecodeGeneration++
        mermaidDecodeGeneration++
        admissionQueue.clear()
        completedDecodes.clear()
        artifactBudget.unregisterViewportAdmissionListener(NativeArtifactOwner.DERIVED)
        artifactBudget.releaseOwner(NativeArtifactOwner.DERIVED)
        val hold = nextArtifactDecodeHoldForDiagnostics
        nextArtifactDecodeHoldForDiagnostics = null
        val ownedRuntime = runtime
        runtime = null
        decoded.clear()
        errorMessages.clear()
        currentDerived = emptyList()
        currentSettings = null
        currentPlanIdentity = null
        currentPlan = null
        lastRequestedPresentationWidth = null
        targetPresentationWidth = null
        completeNativePresentationDisposal(
            { hold?.close() },
            { Disposer.dispose(foldingListenerLifetime) },
            { editor.removeEditorMouseListener(mouseListener) },
            { editor.scrollingModel.removeVisibleAreaListener(visibleAreaListener) },
            { editor.contentComponent.removePropertyChangeListener("font", fontListener) },
            { (editor as? EditorEx)?.removePropertyChangeListener(editorFontListener) },
            { cancelPending(selectedRuntime = ownedRuntime) },
            { clearOwnedPresentation() },
            { clearErrorPresentation() },
            { cleanupOptionalRuntime { ownedRuntime?.dispose() } },
        )
    }

    private fun onEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }

    private fun evictDecodedArtifact(
        key: ProjectionKey,
        projection: NativeDerivedProjection,
        evictedAtWindow: NativeViewportWindow,
        evictedPixels: Long,
        evictedBytes: Long,
    ) {
        decoded.remove(key)
        releaseOwned(key)
        val identity = currentPlanIdentity ?: return
        if (disposed || editor.isDisposed) return
        if (currentDerived.none { ProjectionKey.of(it) == key }) return
        val width = if (projection.kind == NativeDerivedProjectionKind.MERMAID) {
            targetPresentationWidth ?: lastRequestedPresentationWidth
        } else {
            null
        }
        admissionQueue.recordEvicted(
            key,
            QueuedRender(
                planIdentity = identity,
                projection = projection,
                presentationWidth = width,
            ),
            evictedAtWindow = evictedAtWindow,
            evictedPixels = evictedPixels,
            evictedBytes = evictedBytes,
        )
    }

    private data class CompletedDecode(
        val expected: PendingRequest,
        val decodeGeneration: Long,
        val mermaidGeneration: Long?,
        val decodedArtifact: DecodedArtifact?,
        val heldWitness: NativeArtifactDecodeHold?,
        val onCounted: () -> Unit,
    )

    private data class RecordedDecode(
        val key: ProjectionKey,
        val expected: PendingRequest,
        val artifact: DecodedArtifact,
    )

    private data class QueuedRender(
        val planIdentity: ProjectionSourceIdentity,
        val projection: NativeDerivedProjection,
        val presentationWidth: Int?,
    )

    private data class PendingRequest(
        val planIdentity: ProjectionSourceIdentity,
        val projection: NativeDerivedProjection,
        val rendererIdentity: DerivedRendererIdentity,
        val mermaidErrorDisplay: String,
        val mermaidErrorMessage: String,
    )

    private data class ProjectionKey(
        val kind: NativeDerivedProjectionKind,
        val startOffset: Int,
        val endOffset: Int,
    ) {
        companion object {
            fun of(projection: NativeDerivedProjection) = ProjectionKey(
                projection.kind,
                projection.sourceRange.startOffset,
                projection.sourceRange.endOffset,
            )
        }
    }

    private data class DecodedArtifact(
        val image: BufferedImage,
    )

    companion object {
        private val LOG = Logger.getInstance(NativeDerivedPresentationController::class.java)
        private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
        private const val MERMAID_INLINE_ERROR_BOX = "INLINE_ERROR_BOX"
        private const val MAX_ERROR_MESSAGE_CHARS = 240
        private const val MAX_ARTIFACT_DIMENSION = MAX_NATIVE_PRESENTATION_DIMENSION
        private const val MAX_ARTIFACT_PIXELS = 8L * 1024L * 1024L
        private const val MAX_DECODED_PNG_BYTES = 48 * 1024 * 1024
        private val REQUEST_SEQUENCE = AtomicLong(0)
    }
}

// Inert derived PNGs have finite intrinsic resolution. FIT_TO_VIEWPORT remains
// width-responsive for wide charts, but small Mermaid rasters must not be
// enlarged without bound merely because an editor viewport is wide.
// UI zoom is accounted for before applying this upper limit.
private const val MAX_MERMAID_FIT_RASTER_UPSCALE = 2.0

internal fun calculateNativeRasterDimensions(
    kind: NativeDerivedProjectionKind,
    imageWidth: Int,
    imageHeight: Int,
    viewportWidth: Int,
    lineHeight: Int,
    mermaidSizeMode: String = "FIT_TO_VIEWPORT",
    mermaidZoomPercent: Int = 100,
): Pair<Int, Int> {
    require(imageWidth > 0 && imageHeight > 0)
    val boundedViewportWidth = max(1, viewportWidth)
    val boundedLineHeight = max(1, lineHeight)
    val baseScale = when (kind) {
        NativeDerivedProjectionKind.MERMAID -> {
            val zoom = mermaidZoomPercent.coerceIn(50, 200) / 100.0
            val widthScale = when (mermaidSizeMode) {
                "ACTUAL_SIZE_SCROLL" -> 1.0
                "SHRINK_TO_FIT" -> min(1.0, boundedViewportWidth.toDouble() / imageWidth.toDouble())
                else -> boundedViewportWidth.toDouble() / imageWidth.toDouble()
            }
            val requestedScale = widthScale * zoom
            if (mermaidSizeMode == "FIT_TO_VIEWPORT") {
                min(MAX_MERMAID_FIT_RASTER_UPSCALE, requestedScale)
            } else {
                requestedScale
            }
        }

        NativeDerivedProjectionKind.KATEX_INLINE ->
            min(1.0, boundedLineHeight.toDouble() / imageHeight.toDouble())

        NativeDerivedProjectionKind.KATEX_DISPLAY ->
            min(1.0, boundedViewportWidth.toDouble() / imageWidth.toDouble())
    }
    val maxHeight = if (kind.block) 1024 else boundedLineHeight
    val scaledWidth = max(1, (imageWidth * baseScale).roundToInt())
    val scaledHeight = max(1, (imageHeight * baseScale).roundToInt())
    // #352: ACTUAL_SIZE_SCROLL is the explicit detail-preserving mode. Do not
    // silently shrink a tall Mermaid raster to the generic block-height guard;
    // the editor's real scroll model owns reachability for oversized content.
    if (kind == NativeDerivedProjectionKind.MERMAID &&
        mermaidSizeMode == "ACTUAL_SIZE_SCROLL") {
        return scaledWidth to scaledHeight
    }
    if (scaledHeight <= maxHeight) return scaledWidth to scaledHeight
    val heightScale = maxHeight.toDouble() / scaledHeight.toDouble()
    return max(1, (scaledWidth * heightScale).roundToInt()) to maxHeight
}

internal data class NativeDerivedInlayLayout(
    val inlayWidth: Int,
    val inlayHeight: Int,
    val drawXOffset: Int,
    val drawYOffset: Int,
    val drawWidth: Int,
    val drawHeight: Int,
)

/**
 * Compute host block/inline inlay box dimensions and raster draw offset.
 *
 * For #554, KaTeX display rasters strip KaTeX's outer `.katex-display` vertical CSS margin so the
 * host block inlay owns both horizontal centering across available editor width and vertical rhythm
 * above the collapsed `\u200B` source line.
 */
internal fun calculateNativeDerivedInlayLayout(
    kind: NativeDerivedProjectionKind,
    imageWidth: Int,
    imageHeight: Int,
    availableWidth: Int,
    lineHeight: Int,
    compactInset: Int,
    mermaidChromeInset: Int = 0,
    mermaidSizeMode: String = "FIT_TO_VIEWPORT",
    mermaidZoomPercent: Int = 100,
    katexDisplayDensity: String = "COMFORTABLE",
): NativeDerivedInlayLayout {
    val boundedAvailableWidth = max(1, availableWidth)
    val chromeInset = if (kind == NativeDerivedProjectionKind.MERMAID) max(0, mermaidChromeInset) else 0
    val contentAvailableWidth = if (kind == NativeDerivedProjectionKind.MERMAID) {
        max(1, boundedAvailableWidth - chromeInset * 2)
    } else {
        boundedAvailableWidth
    }
    val drawDimensions = calculateNativeRasterDimensions(
        kind = kind,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        viewportWidth = contentAvailableWidth,
        lineHeight = lineHeight,
        mermaidSizeMode = mermaidSizeMode,
        mermaidZoomPercent = mermaidZoomPercent,
    )
    val drawWidth = drawDimensions.first
    val drawHeight = drawDimensions.second
    if (kind == NativeDerivedProjectionKind.MERMAID) {
        return NativeDerivedInlayLayout(
            inlayWidth = drawWidth + chromeInset * 2,
            inlayHeight = drawHeight + chromeInset * 2,
            drawXOffset = chromeInset,
            drawYOffset = chromeInset,
            drawWidth = drawWidth,
            drawHeight = drawHeight,
        )
    }
    if (kind != NativeDerivedProjectionKind.KATEX_DISPLAY) {
        return NativeDerivedInlayLayout(
            inlayWidth = drawWidth,
            inlayHeight = drawHeight,
            drawXOffset = 0,
            drawYOffset = 0,
            drawWidth = drawWidth,
            drawHeight = drawHeight,
        )
    }
    val inlayWidth = max(drawWidth, boundedAvailableWidth)
    // Block inlays are attached with showAbove=true directly above the collapsed source line,
    // which already provides trailing vertical separation. Keep bottom padding zero so display
    // math does not double-space below while preserving a density-sensitive top rhythm.
    val topPadding = if (katexDisplayDensity == "COMPACT") 0 else max(0, compactInset)
    val inlayHeight = drawHeight + topPadding
    val drawXOffset = max(0, (inlayWidth - drawWidth) / 2)
    return NativeDerivedInlayLayout(
        inlayWidth = inlayWidth,
        inlayHeight = inlayHeight,
        drawXOffset = drawXOffset,
        drawYOffset = topPadding,
        drawWidth = drawWidth,
        drawHeight = drawHeight,
    )
}

internal data class NativeMermaidSurfacePalette(
    val background: Color,
    val border: Color,
)

/**
 * Resolve the host-painted Mermaid diagram surface palette for #555.
 *
 * Mermaid 13 emits a transparent `<svg>` root and `captureSvg()` preserves alpha when rasterizing
 * to PNG. Painting the diagram surface in the native host inlay keeps corners/borders crisp across
 * DPI and zoom levels while guaranteeing contrast for `LIGHT`, `DARK`, and `IDE_SYNC` modes.
 *
 * For `IDE_SYNC`, the card background blends 4% of the editor foreground into `editorBackground`
 * so diagrams remain subtly separated from pure-white (`#ffffff`) Light editors while staying
 * close to the IDE scheme.
 */
internal fun resolveMermaidSurfacePalette(
    themeSource: String,
    editorBackground: Color,
    editorForeground: Color,
    ideBorderHex: String? = null,
): NativeMermaidSurfacePalette = when (themeSource) {
    "LIGHT" -> NativeMermaidSurfacePalette(
        background = Color(0xFF, 0xFF, 0xFF),
        border = Color(0x11, 0x18, 0x27, MERMAID_SURFACE_BORDER_ALPHA),
    )

    "DARK" -> NativeMermaidSurfacePalette(
        background = Color(0x11, 0x18, 0x27),
        border = Color(0xF9, 0xFA, 0xFB, MERMAID_SURFACE_BORDER_ALPHA),
    )

    "IDE_SYNC" -> ideSyncMermaidSurfacePalette(editorBackground, editorForeground, ideBorderHex)

    else -> ideSyncMermaidSurfacePalette(editorBackground, editorForeground, ideBorderHex)
}

private fun ideSyncMermaidSurfacePalette(
    editorBackground: Color,
    editorForeground: Color,
    ideBorderHex: String?,
): NativeMermaidSurfacePalette = NativeMermaidSurfacePalette(
    background = blendOpaqueSurface(editorBackground, editorForeground, IDE_SYNC_SURFACE_TINT_WEIGHT),
    border = parseOpaqueHexColor(ideBorderHex)
        ?: Color(
            editorForeground.red,
            editorForeground.green,
            editorForeground.blue,
            MERMAID_SURFACE_BORDER_ALPHA,
        ),
)

/** Blend [base] toward [tint] by [weight] and return a fully opaque (`alpha = 255`) [Color]. */
private fun blendOpaqueSurface(base: Color, tint: Color, weight: Double): Color {
    val clamped = weight.coerceIn(0.0, 1.0)
    val inverse = 1.0 - clamped
    val r = (base.red * inverse + tint.red * clamped).roundToInt().coerceIn(0, 255)
    val g = (base.green * inverse + tint.green * clamped).roundToInt().coerceIn(0, 255)
    val b = (base.blue * inverse + tint.blue * clamped).roundToInt().coerceIn(0, 255)
    return Color(r, g, b)
}

/** Parse `#RGB` or `#RRGGBB` into an opaque [Color], returning `null` for other formats. */
private fun parseOpaqueHexColor(raw: String?): Color? {
    val trimmed = raw?.trim() ?: return null
    if (!trimmed.startsWith('#')) return null
    return when (trimmed.length) {
        4 -> {
            val r = trimmed[1].digitToIntOrNull(16) ?: return null
            val g = trimmed[2].digitToIntOrNull(16) ?: return null
            val b = trimmed[3].digitToIntOrNull(16) ?: return null
            Color((r shl 4) or r, (g shl 4) or g, (b shl 4) or b)
        }
        7 -> {
            val rgb = trimmed.substring(1).toIntOrNull(16) ?: return null
            Color((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
        }
        else -> null
    }
}

// ~14% alpha (36/255) yields a crisp hairline card border without overpowering diagram strokes.
private const val MERMAID_SURFACE_BORDER_ALPHA = 36
// 4% foreground tint gives subtle card separation on pure-white Light editors under IDE_SYNC.
private const val IDE_SYNC_SURFACE_TINT_WEIGHT = 0.04

internal class NativeRasterInlayRenderer(
    private val editor: Editor,
    var projection: NativeDerivedProjection,
    private val image: BufferedImage,
    private val settingsProvider: () -> MarkFlowRuntimeSettings,
) : EditorCustomElementRenderer {
    private val layoutPolicy = NativePresentationLayoutPolicy(editor)
    private val mermaidLayoutPolicy = mermaidLayoutPolicy(editor)
    private var lastPaintedRasterBounds: Rectangle? = null

    override fun calcWidthInPixels(inlay: Inlay<*>): Int = layout().inlayWidth

    override fun calcHeightInPixels(inlay: Inlay<*>): Int = layout().inlayHeight

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val raster = rasterDrawBounds(targetRegion)
        lastPaintedRasterBounds = Rectangle(raster)
        val graphics = g.create()
        try {
            val graphics2D = graphics as? Graphics2D
            if (projection.kind == NativeDerivedProjectionKind.MERMAID) {
                paintMermaidSurfaceCard(graphics, graphics2D, targetRegion)
            }
            graphics2D?.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR,
            )
            graphics.drawImage(image, raster.x, raster.y, raster.width, raster.height, null)
        } finally {
            graphics.dispose()
        }
    }

    private fun paintMermaidSurfaceCard(
        graphics: Graphics,
        graphics2D: Graphics2D?,
        targetRegion: Rectangle,
    ) {
        val outerMargin = mermaidLayoutPolicy.compactInset()
        val arc = mermaidLayoutPolicy.cornerArc()
        val settings = runCatching(settingsProvider).getOrNull()
        val palette = resolveMermaidSurfacePalette(
            themeSource = settings?.themeSource ?: "LIGHT",
            editorBackground = editor.colorsScheme.defaultBackground,
            editorForeground = editor.colorsScheme.defaultForeground,
            ideBorderHex = settings?.ideColorScheme?.get("border"),
        )
        val cardX = targetRegion.x + outerMargin
        val cardY = targetRegion.y + outerMargin
        val cardWidth = max(1, targetRegion.width - outerMargin * 2)
        val cardHeight = max(1, targetRegion.height - outerMargin * 2)
        graphics2D?.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        graphics.color = palette.background
        graphics.fillRoundRect(cardX, cardY, cardWidth, cardHeight, arc, arc)
        if (cardWidth >= 2 && cardHeight >= 2) {
            graphics.color = palette.border
            graphics.drawRoundRect(cardX, cardY, cardWidth - 1, cardHeight - 1, arc, arc)
        }
    }

    val decodedRasterWidth: Int get() = image.width
    val decodedRasterHeight: Int get() = image.height

    fun lastPaintedRasterBounds(): Rectangle? = lastPaintedRasterBounds?.let(::Rectangle)

    fun rasterDrawBounds(targetRegion: Rectangle): Rectangle {
        val currentLayout = layout()
        val x = targetRegion.x + currentLayout.drawXOffset
        val y = targetRegion.y + currentLayout.drawYOffset +
            max(0, (targetRegion.height - currentLayout.inlayHeight) / 2)
        return Rectangle(x, y, currentLayout.drawWidth, currentLayout.drawHeight)
    }

    private fun layout(): NativeDerivedInlayLayout {
        val settings = runCatching(settingsProvider).getOrNull()
        val compactInset = layoutPolicy.compactInset()
        val chromeInset = if (projection.kind == NativeDerivedProjectionKind.MERMAID) {
            mermaidChromeInset(mermaidLayoutPolicy)
        } else {
            0
        }
        val availableWidth = when (projection.kind) {
            NativeDerivedProjectionKind.KATEX_DISPLAY ->
                layoutPolicy.availableContentWidth(compactInset) { image.width }
            NativeDerivedProjectionKind.MERMAID ->
                mermaidLayoutPolicy.blockContentWidth { image.width + chromeInset * 2 }
            NativeDerivedProjectionKind.KATEX_INLINE ->
                layoutPolicy.blockContentWidth { image.width }
        }
        return calculateNativeDerivedInlayLayout(
            kind = projection.kind,
            imageWidth = image.width,
            imageHeight = image.height,
            availableWidth = availableWidth,
            lineHeight = editor.lineHeight,
            compactInset = compactInset,
            mermaidChromeInset = chromeInset,
            mermaidSizeMode = settings?.mermaidSizeMode ?: "FIT_TO_VIEWPORT",
            mermaidZoomPercent = settings?.mermaidZoomPercent ?: 100,
            katexDisplayDensity = settings?.katexDisplayDensity ?: "COMFORTABLE",
        )
    }
}

private class NativeDerivedErrorInlayRenderer(
    private val editor: Editor,
    message: String,
) : EditorCustomElementRenderer {
    private val layoutPolicy = editorSchemeLayoutPolicy(editor)
    private val displayText = "Mermaid: $message"

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val chrome = layoutPolicy.errorBannerChrome()
        val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
        val metrics = editor.contentComponent.getFontMetrics(font)
        val intrinsic = chrome.intrinsicWidth(metrics.stringWidth(displayText))
        val available = layoutPolicy.availableContentWidth(chrome.viewportInset) { intrinsic }
        return min(available, intrinsic)
    }

    override fun calcHeightInPixels(inlay: Inlay<*>): Int = layoutPolicy.errorBannerChrome().height

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val chrome = layoutPolicy.errorBannerChrome()
        val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
        g.font = font
        g.color = textAttributes.foregroundColor ?: editor.colorsScheme.defaultForeground
        val metrics = g.getFontMetrics(font)
        val baseline = targetRegion.y + max(metrics.ascent, (targetRegion.height + metrics.ascent - metrics.descent) / 2)
        g.drawString(displayText, targetRegion.x + chrome.horizontalPadding, baseline)
    }
}
