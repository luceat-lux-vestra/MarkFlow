package com.algorist.markflow.editor.native

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.beans.PropertyChangeListener
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class NativeRawHtmlPresentationEvidence(
    val planIdentity: ProjectionSourceIdentity?,
    val fragments: Int,
    val pendingRequests: Int,
    val decodedArtifacts: Int,
    val ownedInlays: Int,
    val ownedFolds: Int,
    val blockedPreviews: Long,
    val rendererFailures: Long,
    val staleResultsRejected: Long,
    val accessibilityFallbacks: Long,
)

/**
 * Per-editor #149 owner for sanitized raw-HTML derived presentation.
 *
 * The controller owns only derived fold/inlay state. It never writes the Document, never persists a
 * second HTML source model and never grants renderer output navigation/resource authority. A source
 * mutation invalidates all owned presentation; the next authoritative projection plan may then be
 * applied by the parent native presentation owner. Screen-reader mode retains exact source only.
 */
internal class NativeRawHtmlPresentationController(
    private val editor: Editor,
    private val renderer: NativeRawHtmlRenderer = NativeSwingRawHtmlRenderer,
    private val richPresentationEnabled: () -> Boolean = { !ScreenReader.isActive() },
    private val artifactBudget: NativePresentationArtifactBudget = NativePresentationArtifactBudget(),
) : Disposable {
    private val pending = LinkedHashMap<Long, PendingRequest>()
    private val artifacts = LinkedHashMap<ProjectionKey, BufferedImage>()
    private val owned = LinkedHashMap<ProjectionKey, OwnedPresentation>()
    private val admissionQueue = NativeViewportAdmissionQueue<ProjectionKey, QueuedRawHtmlRender> {
        it.projection.sourceRange
    }
    private val presentationBatch = artifactBudget.batchFor(editor)
    private val completedRenderResults = NativeEdtDeliveryQueue<CompletedRenderResult>(::flushCompletedRenderResults)
    private val activityTracker = NativeRangeActivityTracker<ProjectionKey, NativeRawHtmlProjection>(
        keyOf = ProjectionKey::of,
        rangeOf = NativeRawHtmlProjection::sourceRange,
    )
    private var currentIdentity: ProjectionSourceIdentity? = null
    private var currentProjections = emptyList<NativeRawHtmlProjection>()
    private val foldingListenerLifetime: Disposable =
        Disposer.newDisposable("MarkFlow native raw-html viewport folding listener")
    private var disposed = false
    private var generation = 0L
    private var viewportAdmissionGeneration = 0L
    private var inFlightRenders = 0
    private var pumpingQueue = false
    private var blockedPreviews = 0L
    private var rendererFailures = 0L
    private var staleResultsRejected = 0L
    private var accessibilityFallbacks = 0L
    private var lastVisibleAreaWidth = editor.scrollingModel.visibleArea.width
    private var lastObservedVisibleArea = Rectangle(editor.scrollingModel.visibleArea)

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val newRect = event.newRectangle
            val width = newRect.width
            if (width != lastVisibleAreaWidth) {
                lastVisibleAreaWidth = width
                updateOwnedPresentationGeometry()
            }
            if (newRect != lastObservedVisibleArea) {
                lastObservedVisibleArea = Rectangle(newRect)
                scheduleViewportAdmission()
            }
        }
    }

    private val fontListener = PropertyChangeListener {
        if (disposed || editor.isDisposed) return@PropertyChangeListener
        ApplicationManager.getApplication().invokeLater { updateOwnedPresentationGeometry() }
    }

    private val editorFontListener = PropertyChangeListener { event ->
        if (event.propertyName != EditorEx.PROP_FONT_SIZE_2D || disposed || editor.isDisposed) {
            return@PropertyChangeListener
        }
        ApplicationManager.getApplication().invokeLater { updateOwnedPresentationGeometry() }
    }

    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            onEdt(::invalidateForSourceChange)
        }
    }

    private val caretListener = object : CaretListener {
        override fun caretPositionChanged(event: CaretEvent) = reconcileActivity()
        override fun caretAdded(event: CaretEvent) = reconcileActivity()
        override fun caretRemoved(event: CaretEvent) = reconcileActivity()
    }

    private val selectionListener = object : SelectionListener {
        override fun selectionChanged(event: SelectionEvent) = reconcileActivity()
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
        editor.document.addDocumentListener(documentListener, this)
        editor.caretModel.addCaretListener(caretListener, this)
        editor.selectionModel.addSelectionListener(selectionListener, this)
        editor.scrollingModel.addVisibleAreaListener(visibleAreaListener)
        (editor.foldingModel as? FoldingModelEx)?.addListener(foldingListener, foldingListenerLifetime)
        artifactBudget.registerViewportAdmissionListener(NativeArtifactOwner.RAW_HTML) {
            if (!disposed && !editor.isDisposed && admissionQueue.hasPendingWork()) {
                scheduleViewportAdmission()
            }
        }
        editor.contentComponent.addPropertyChangeListener("font", fontListener)
        (editor as? EditorEx)?.addPropertyChangeListener(editorFontListener)
    }

    private fun updateOwnedPresentationGeometry() {
        if (disposed || editor.isDisposed) return
        owned.values.forEach { presentation ->
            if (presentation.inlay.isValid) presentation.inlay.update()
        }
    }

    fun revokeForSource() {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        invalidatePendingGeneration(countAsStale = false)
        viewportAdmissionGeneration += 1
        admissionQueue.clear()
        artifactBudget.releaseOwner(NativeArtifactOwner.RAW_HTML)
        currentIdentity = null
        currentProjections = emptyList()
        artifacts.clear()
        activityTracker.clear()
        clearOwnedPresentation()
    }

    fun applyPlan(plan: NativeProjectionPlan) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        check(matchesDocument(plan.identity)) { "raw HTML plan is stale before application" }

        invalidatePendingGeneration(countAsStale = false)
        viewportAdmissionGeneration += 1
        admissionQueue.clear()
        artifactBudget.releaseOwner(NativeArtifactOwner.RAW_HTML)
        val nextProjections = NativeRawHtmlProjectionPlanner.plan(plan)
        val richEnabled = runCatching(richPresentationEnabled).getOrDefault(false)
        val caretActivity = CaretActivitySnapshot.capture(editor)
        presentationBatch.run(NativeArtifactOwner.RAW_HTML) {
            clearOwnedPresentation()
            artifacts.clear()
            currentIdentity = plan.identity
            currentProjections = nextProjections

            if (plan.status != ProjectionPlanStatus.READY || currentProjections.isEmpty()) {
                activityTracker.clear()
                return@run
            }
            activityTracker.reset(currentProjections, caretActivity, richEnabled)
            if (!richEnabled) {
                accessibilityFallbacks += currentProjections.size
                return@run
            }
            val currentGen = generation
            currentProjections.forEach { projection ->
                admissionQueue.enqueue(
                    ProjectionKey.of(projection),
                    QueuedRawHtmlRender(currentGen, plan.identity, projection),
                )
            }
            pumpRenderQueue()
        }
    }

    internal fun refreshViewportAdmission() {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        val identity = currentIdentity ?: return
        if (!runCatching(richPresentationEnabled).getOrDefault(false) || !isCurrent(identity)) return
        val viewport = artifactBudget.viewportWindow(editor)
        admissionQueue.promoteEvictedInViewport(
            viewport = viewport,
            inFlightCount = inFlightRenders,
        ) { extraArtifacts, extraPixels, extraBytes ->
            artifactBudget.canFitWithoutEvictingVisible(extraArtifacts, extraPixels, extraBytes, viewport)
        }
        currentProjections.forEach { projection ->
            val key = ProjectionKey.of(projection)
            if (key in artifacts && viewport.admits(projection.sourceRange)) {
                artifactBudget.touch(NativeArtifactOwner.RAW_HTML, key)
            }
        }
        pumpRenderQueue()
    }

    private fun scheduleViewportAdmission() {
        if (disposed || editor.isDisposed) return
        val requestGen = ++viewportAdmissionGeneration
        ApplicationManager.getApplication().invokeLater {
            if (disposed || editor.isDisposed || requestGen != viewportAdmissionGeneration) {
                return@invokeLater
            }
            refreshViewportAdmission()
        }
    }

    private fun pumpRenderQueue() {
        if (pumpingQueue || disposed || editor.isDisposed) return
        if (!runCatching(richPresentationEnabled).getOrDefault(false)) return
        val viewport = artifactBudget.viewportWindow(editor)
        val anchorOffset = editor.caretModel.primaryCaret.offset
        pumpingQueue = true
        try {
            while (!disposed && !editor.isDisposed && inFlightRenders < artifactBudget.maxInFlightRawHtmlRenders) {
                val (key, queued) = admissionQueue.pollNextAdmitted(viewport, anchorOffset) ?: break
                if (queued.generation != generation || !isCurrent(queued.identity) || key in artifacts) {
                    continue
                }
                request(queued.identity, queued.projection)
            }
        } finally {
            pumpingQueue = false
        }
    }

    fun evidenceSnapshot(): NativeRawHtmlPresentationEvidence = NativeRawHtmlPresentationEvidence(
        planIdentity = currentIdentity,
        fragments = currentProjections.size,
        pendingRequests = pending.size,
        decodedArtifacts = artifacts.size,
        ownedInlays = owned.values.count { it.inlay.isValid },
        ownedFolds = owned.values.count { it.fold.isValid },
        blockedPreviews = blockedPreviews,
        rendererFailures = rendererFailures,
        staleResultsRejected = staleResultsRejected,
        accessibilityFallbacks = accessibilityFallbacks,
    )

    private fun request(identity: ProjectionSourceIdentity, projection: NativeRawHtmlProjection) {
        val requestId = REQUEST_SEQUENCE.incrementAndGet()
        val request = PendingRequest(
            generation = generation,
            identity = identity,
            projection = projection,
        )
        pending[requestId] = request
        inFlightRenders += 1
        var delivered = false
        var scheduled = false
        try {
            renderer.render(projection.source) { result ->
                val onDelivered = {
                    if (!delivered) {
                        delivered = true
                        inFlightRenders = max(0, inFlightRenders - 1)
                    }
                }
                val item = CompletedRenderResult(requestId, result, onDelivered)
                if (ApplicationManager.getApplication().isDispatchThread && presentationBatch.isActive) {
                    deliverRenderResultOnEdt(item)
                } else {
                    completedRenderResults.offer(item)
                }
            }
            scheduled = true
        } finally {
            if (!scheduled) {
                if (!delivered) {
                    delivered = true
                    inFlightRenders = max(0, inFlightRenders - 1)
                }
                pending.remove(requestId)
            }
        }
    }

    private fun deliverRenderResultOnEdt(item: CompletedRenderResult) {
        try {
            item.onDelivered()
            if (disposed || editor.isDisposed) return
            presentationBatch.run(NativeArtifactOwner.RAW_HTML) {
                processSingleRenderResult(item)
            }
        } finally {
            if (!disposed && !editor.isDisposed) {
                pumpRenderQueue()
            }
        }
    }

    private fun processSingleRenderResult(item: CompletedRenderResult) {
        val toInstall = mutableListOf<RecordedRenderResult>()
        recordCompletedRenderResult(item, toInstall)
        toInstall.forEach(::installCompletedRenderResult)
    }

    private fun flushCompletedRenderResults(batch: List<CompletedRenderResult>) {
        if (batch.isEmpty()) return
        try {
            var batchFailure = collectBatchDeliveryFailures(batch) { it.onDelivered() }
            if (!disposed && !editor.isDisposed) {
                val toInstall = mutableListOf<RecordedRenderResult>()
                presentationBatch.run(NativeArtifactOwner.RAW_HTML) {
                    val recordFailure = collectBatchDeliveryFailures(batch) { item ->
                        recordCompletedRenderResult(item, toInstall)
                    }
                    batchFailure = mergeBatchDeliveryFailure(batchFailure, recordFailure)
                    val installFailure = collectBatchDeliveryFailures(toInstall) { recorded ->
                        installCompletedRenderResult(recorded)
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

    private fun recordCompletedRenderResult(
        item: CompletedRenderResult,
        toInstall: MutableList<RecordedRenderResult>,
    ) {
        val expected = pending.remove(item.requestId) ?: return
        if (isStaleRenderResult(expected)) {
            staleResultsRejected += 1
            return
        }
        when (val result = item.result) {
            is NativeRawHtmlRenderResult.Blocked -> blockedPreviews += 1
            is NativeRawHtmlRenderResult.Failure -> rendererFailures += 1
            is NativeRawHtmlRenderResult.Success -> handleRenderedImage(expected, result.image, toInstall)
        }
    }

    private fun installCompletedRenderResult(recorded: RecordedRenderResult) {
        if (artifacts[recorded.key] !== recorded.image) return
        if (!isActive(recorded.expected.projection)) {
            installIfCurrent(recorded.expected.identity, recorded.expected.projection, recorded.image)
        } else {
            activityTracker.markRevealed(recorded.key)
        }
    }

    private fun isStaleRenderResult(expected: PendingRequest): Boolean =
        !runCatching(richPresentationEnabled).getOrDefault(false) ||
            expected.generation != generation ||
            currentIdentity != expected.identity ||
            !matchesDocument(expected.identity)

    private fun isValidArtifactBounds(image: BufferedImage): Boolean =
        image.width > 0 && image.height > 0 &&
            image.width <= NativeSwingRawHtmlRenderer.MAX_WIDTH &&
            image.height <= NativeSwingRawHtmlRenderer.MAX_HEIGHT &&
            image.width.toLong() * image.height.toLong() <= NativeSwingRawHtmlRenderer.MAX_PIXELS

    private fun handleRenderedImage(
        expected: PendingRequest,
        image: BufferedImage,
        toInstall: MutableList<RecordedRenderResult>,
    ) {
        if (!isValidArtifactBounds(image)) {
            rendererFailures += 1
            return
        }
        val key = ProjectionKey.of(expected.projection)
        artifacts[key] = image
        val currentViewport = artifactBudget.viewportWindow(editor)
        try {
            artifactBudget.record(
                owner = NativeArtifactOwner.RAW_HTML,
                key = key,
                image = image,
                sourceRange = expected.projection.sourceRange,
                currentViewport = currentViewport,
            ) { evictedAtWindow, evictedPixels, evictedBytes ->
                evictDecodedArtifact(
                    key,
                    expected.generation,
                    expected.identity,
                    expected.projection,
                    evictedAtWindow,
                    evictedPixels,
                    evictedBytes,
                )
            }
        } finally {
            if (artifacts[key] === image) {
                toInstall += RecordedRenderResult(key, expected, image)
            }
        }
    }

    private fun evictDecodedArtifact(
        key: ProjectionKey,
        requestGeneration: Long,
        identity: ProjectionSourceIdentity,
        projection: NativeRawHtmlProjection,
        evictedAtWindow: NativeViewportWindow,
        evictedPixels: Long,
        evictedBytes: Long,
    ) {
        artifacts.remove(key)
        removeOwned(key)
        if (!disposed && !editor.isDisposed && requestGeneration == generation && currentIdentity == identity) {
            admissionQueue.recordEvicted(
                key,
                QueuedRawHtmlRender(requestGeneration, identity, projection),
                evictedAtWindow = evictedAtWindow,
                evictedPixels = evictedPixels,
                evictedBytes = evictedBytes,
            )
        }
    }

    private fun installIfCurrent(
        identity: ProjectionSourceIdentity,
        projection: NativeRawHtmlProjection,
        image: BufferedImage,
    ) {
        if (!runCatching(richPresentationEnabled).getOrDefault(false) ||
            !isCurrent(identity) || isActive(projection)
        ) return
        val key = ProjectionKey.of(projection)
        if (owned[key]?.let { it.fold.isValid && it.inlay.isValid } == true) return
        removeOwned(key)

        val document = editor.document
        val neutralityGuard = NativeDocumentNeutralityGuard(document)
        val foldingModel = editor.foldingModel
        var fold: FoldRegion? = null
        foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            fold = foldingModel.addFoldRegion(
                projection.sourceRange.startOffset,
                projection.sourceRange.endOffset,
                ZERO_WIDTH_PLACEHOLDER,
            )
            fold?.isExpanded = false
        }
        val installedFold = fold ?: return
        if (installedFold.isExpanded) {
            foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                if (installedFold.isValid) foldingModel.removeFoldRegion(installedFold)
            }
            return
        }

        presentationBatch.afterFolding(
            onAbort = { presentationBatch.removeFolds(listOf(installedFold)) },
        ) {
            if (!canInstallRawHtmlInlay(key, identity, projection, image, installedFold)) {
                presentationBatch.removeFolds(listOf(installedFold))
                return@afterFolding
            }
            val inlayRenderer = NativeRawHtmlRasterInlayRenderer(editor, projection.block, image)
            val inlay = if (projection.block) {
                editor.inlayModel.addBlockElement(
                    projection.sourceRange.endOffset,
                    true,
                    true,
                    0,
                    inlayRenderer,
                )
            } else {
                editor.inlayModel.addInlineElement(
                    projection.sourceRange.endOffset,
                    true,
                    inlayRenderer,
                )
            }
            if (inlay == null) {
                presentationBatch.removeFolds(listOf(installedFold))
                return@afterFolding
            }
            owned[key] = OwnedPresentation(installedFold, inlay)

            neutralityGuard.verifyUnchanged("raw HTML derived presentation")
        }
    }

    private fun canInstallRawHtmlInlay(
        key: ProjectionKey,
        identity: ProjectionSourceIdentity,
        projection: NativeRawHtmlProjection,
        image: BufferedImage,
        installedFold: FoldRegion,
    ): Boolean {
        if (disposed || !installedFold.isValid || installedFold.isExpanded) return false
        if (owned[key] != null || artifacts[key] !== image) return false
        if (!runCatching(richPresentationEnabled).getOrDefault(false)) return false
        return isCurrent(identity) && !isActive(projection)
    }

    private fun reconcileActivity() {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        val identity = currentIdentity ?: return
        if (!isCurrent(identity)) {
            invalidateForSourceChange()
            return
        }
        val richEnabled = runCatching(richPresentationEnabled).getOrDefault(false)
        val caretActivity = CaretActivitySnapshot.capture(editor)
        activityTracker.reconcile(
            batch = presentationBatch,
            caretActivity = caretActivity,
            richEnabled = richEnabled,
            hasOwned = owned.isNotEmpty(),
            batchOwner = NativeArtifactOwner.RAW_HTML,
            onDisableRich = ::clearOwnedPresentation,
            onFullEnable = { activeKeys ->
                currentProjections.forEach { projection ->
                    val key = ProjectionKey.of(projection)
                    if (key in activeKeys) {
                        removeOwned(key)
                    } else {
                        artifacts[key]?.let { image -> installIfCurrent(identity, projection, image) }
                    }
                }
            },
            onIncremental = { toActivate, toDeactivate ->
                toActivate.forEach(::removeOwned)
                toDeactivate.forEach { projection ->
                    val key = ProjectionKey.of(projection)
                    artifacts[key]?.let { image -> installIfCurrent(identity, projection, image) }
                }
            },
        )
    }

    private fun isActive(projection: NativeRawHtmlProjection): Boolean {
        val range = projection.sourceRange
        return editor.caretModel.allCarets.any { caret ->
            range.touches(caret.offset) ||
                (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
        }
    }

    private fun invalidateForSourceChange() {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        invalidatePendingGeneration(countAsStale = true)
        viewportAdmissionGeneration += 1
        admissionQueue.clear()
        artifactBudget.releaseOwner(NativeArtifactOwner.RAW_HTML)
        clearOwnedPresentation()
        artifacts.clear()
        currentProjections = emptyList()
        currentIdentity = null
        activityTracker.clear()
    }

    private fun invalidatePendingGeneration(countAsStale: Boolean) {
        generation += 1
        if (countAsStale) staleResultsRejected += pending.size.toLong()
        pending.clear()
    }

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        currentIdentity == identity && matchesDocument(identity)

    private fun matchesDocument(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document)

    private fun clearOwnedPresentation() {
        presentationBatch.run(NativeArtifactOwner.RAW_HTML) {
            completeNativePresentationCleanup(owned.keys.toList(), ::removeOwned)
        }
    }

    private fun removeOwned(key: ProjectionKey) = owned.retireNativeOwnedEntry(key) { presentation ->
        completeNativePresentationDisposal(
            { presentationBatch.disposeInlay(presentation.inlay) },
            {
                if (presentation.fold.isValid && !editor.isDisposed) {
                    presentationBatch.runAfterInlayFolding {
                        if (presentation.fold.isValid) editor.foldingModel.removeFoldRegion(presentation.fold)
                    }
                }
            },
        )
    }

    private fun requireAlive() {
        check(!disposed) { "raw HTML presentation controller is disposed" }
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
        invalidatePendingGeneration(countAsStale = false)
        viewportAdmissionGeneration += 1
        admissionQueue.clear()
        completedRenderResults.clear()
        artifactBudget.unregisterViewportAdmissionListener(NativeArtifactOwner.RAW_HTML)
        artifactBudget.releaseOwner(NativeArtifactOwner.RAW_HTML)
        artifacts.clear()
        currentProjections = emptyList()
        currentIdentity = null
        activityTracker.clear()
        completeNativePresentationDisposal(
            { Disposer.dispose(foldingListenerLifetime) },
            { editor.scrollingModel.removeVisibleAreaListener(visibleAreaListener) },
            { editor.contentComponent.removePropertyChangeListener("font", fontListener) },
            { (editor as? EditorEx)?.removePropertyChangeListener(editorFontListener) },
            { clearOwnedPresentation() },
        )
    }

    private fun onEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }

    private data class CompletedRenderResult(
        val requestId: Long,
        val result: NativeRawHtmlRenderResult,
        val onDelivered: () -> Unit,
    )

    private data class RecordedRenderResult(
        val key: ProjectionKey,
        val expected: PendingRequest,
        val image: BufferedImage,
    )

    private data class QueuedRawHtmlRender(
        val generation: Long,
        val identity: ProjectionSourceIdentity,
        val projection: NativeRawHtmlProjection,
    )

    private data class PendingRequest(
        val generation: Long,
        val identity: ProjectionSourceIdentity,
        val projection: NativeRawHtmlProjection,
    )

    private data class ProjectionKey(
        val kind: NativeRawHtmlProjectionKind,
        val startOffset: Int,
        val endOffset: Int,
    ) {
        companion object {
            fun of(projection: NativeRawHtmlProjection) = ProjectionKey(
                projection.kind,
                projection.sourceRange.startOffset,
                projection.sourceRange.endOffset,
            )
        }
    }

    private data class OwnedPresentation(
        val fold: FoldRegion,
        val inlay: Inlay<*>,
    )

    companion object {
        private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
        private val REQUEST_SEQUENCE = AtomicLong(0)
    }
}

private class NativeRawHtmlRasterInlayRenderer(
    private val editor: Editor,
    private val block: Boolean,
    private val image: BufferedImage,
) : EditorCustomElementRenderer {
    private val layoutPolicy = editorSchemeLayoutPolicy(editor)

    override fun calcWidthInPixels(inlay: Inlay<*>): Int = dimensions().first

    override fun calcHeightInPixels(inlay: Inlay<*>): Int = dimensions().second

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val widthAndHeight = dimensions()
        val width = widthAndHeight.first
        val height = widthAndHeight.second
        val x = targetRegion.x
        val y = targetRegion.y + max(0, (targetRegion.height - height) / 2)
        val graphics2D = g as? Graphics2D
        val previousInterpolation = graphics2D?.getRenderingHint(RenderingHints.KEY_INTERPOLATION)
        graphics2D?.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(image, x, y, width, height, null)
        if (previousInterpolation != null) {
            graphics2D.setRenderingHint(RenderingHints.KEY_INTERPOLATION, previousInterpolation)
        }
    }

    private fun dimensions(): Pair<Int, Int> {
        val viewportWidth = layoutPolicy.blockContentWidth { image.width }
        val maxHeight = if (block) 1024 else max(1, editor.lineHeight)
        val widthScale = if (block) min(1.0, viewportWidth.toDouble() / image.width.toDouble()) else 1.0
        val heightScale = min(1.0, maxHeight.toDouble() / image.height.toDouble())
        val scale = min(widthScale, heightScale)
        return max(1, (image.width * scale).roundToInt()) to max(1, (image.height * scale).roundToInt())
    }
}
