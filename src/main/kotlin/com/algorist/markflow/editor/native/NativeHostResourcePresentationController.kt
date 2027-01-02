package com.algorist.markflow.editor.native

import com.algorist.markflow.trust.ExternalNavigationPolicy
import com.algorist.markflow.trust.NativeLocalImageArtifact
import com.algorist.markflow.trust.NativeLocalImageResolver
import com.algorist.markflow.trust.NativeLocalImageResult
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.beans.PropertyChangeListener
import java.net.URI
import java.nio.file.Path
import java.util.LinkedHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class NativeHostResourcePresentationEvidence(
    val planIdentity: ProjectionSourceIdentity?,
    val navigationIdentity: ProjectionSourceIdentity?,
    val localImages: Int,
    val externalLinks: Int,
    val pendingImageLoads: Int,
    val decodedImages: Int,
    val ownedImageInlays: Int,
    val ownedImageFolds: Int,
    val staleImageResultsRejected: Long,
    val imageFailures: Long,
    val accessibilityFallbacks: Long,
    val navigationAccepted: Long,
    val navigationRejected: Long,
)

/**
 * Per-editor #147 owner for host-resolved local images and explicit external navigation.
 *
 * This class has no JCEF, loopback HTTP, browser-realm, filesystem-token or source-write path.
 * Local image bytes are resolved/decoded off EDT into inert host [BufferedImage] artifacts. Only an
 * exact-current projection generation may install source-neutral folds/inlays. A caret/selection in
 * an image construct reveals exact Markdown immediately. External navigation requires an explicit
 * modifier-left-click over a parser-derived link activation range and is re-authorized by the host
 * policy immediately before invoking the platform browser utility.
 */
internal class NativeHostResourcePresentationController(
    private val editor: Editor,
    private val documentPathProvider: () -> Path? = {
        FileDocumentManager.getInstance().getFile(editor.document)?.path?.let(Path::of)
    },
    private val imageResolver: (Path, String) -> NativeLocalImageResult = NativeLocalImageResolver::resolve,
    private val externalNavigator: (URI) -> Unit = { uri -> BrowserUtil.browse(uri.toString()) },
    private val richPresentationEnabled: () -> Boolean = { !ScreenReader.isActive() },
    private val artifactBudget: NativePresentationArtifactBudget = NativePresentationArtifactBudget(),
) : Disposable {
    private var currentPlanIdentity: ProjectionSourceIdentity? = null
    private var currentResources = emptyList<NativeHostResourceProjection>()
    private var navigationSnapshot: NavigationSnapshot? = null
    private val decodedImages = LinkedHashMap<ResourceKey, NativeLocalImageArtifact>()
    private val ownedImages = LinkedHashMap<ResourceKey, OwnedImagePresentation>()
    private val admissionQueue = NativeViewportAdmissionQueue<ResourceKey, QueuedImageLoad> {
        it.projection.sourceRange
    }
    private val presentationBatch = artifactBudget.batchFor(editor)
    private val completedImageLoads = NativeEdtDeliveryQueue<CompletedImageLoad>(::flushCompletedImageLoads)
    private val imageActivityTracker = NativeRangeActivityTracker<ResourceKey, NativeHostResourceProjection>(
        keyOf = ResourceKey::of,
        rangeOf = NativeHostResourceProjection::sourceRange,
    )
    private val foldingListenerLifetime: Disposable =
        Disposer.newDisposable("MarkFlow native host-resource viewport folding listener")
    private var disposed = false
    private var requestGeneration = 0L
    private var viewportAdmissionGeneration = 0L
    private var pumpingImageLoads = false
    private var pendingImageLoads = 0
    private var inFlightImageLoads = 0
    private var staleImageResultsRejected = 0L
    private var imageFailures = 0L
    private var accessibilityFallbacks = 0L
    private var navigationAccepted = 0L
    private var navigationRejected = 0L
    private var lastVisibleAreaWidth = editor.scrollingModel.visibleArea.width
    private var lastObservedVisibleArea = Rectangle(editor.scrollingModel.visibleArea)

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val newRect = event.newRectangle
            val width = newRect.width
            if (width != lastVisibleAreaWidth) {
                lastVisibleAreaWidth = width
                updateOwnedImageGeometry()
            }
            if (newRect != lastObservedVisibleArea) {
                lastObservedVisibleArea = Rectangle(newRect)
                scheduleViewportAdmission()
            }
        }
    }

    private val fontListener = PropertyChangeListener {
        if (disposed || editor.isDisposed) return@PropertyChangeListener
        ApplicationManager.getApplication().invokeLater { updateOwnedImageGeometry() }
    }

    private val editorFontListener = PropertyChangeListener { event ->
        if (event.propertyName != EditorEx.PROP_FONT_SIZE_2D || disposed || editor.isDisposed) {
            return@PropertyChangeListener
        }
        ApplicationManager.getApplication().invokeLater { updateOwnedImageGeometry() }
    }

    private val mouseListener = object : EditorMouseListener {
        override fun mouseClicked(event: EditorMouseEvent) {
            handleExplicitNavigation(event.mouseEvent)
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
        artifactBudget.registerViewportAdmissionListener(NativeArtifactOwner.HOST_RESOURCE) {
            if (!disposed && !editor.isDisposed && admissionQueue.hasPendingWork()) {
                scheduleViewportAdmission()
            }
        }
        editor.contentComponent.addPropertyChangeListener("font", fontListener)
        (editor as? EditorEx)?.addPropertyChangeListener(editorFontListener)
    }

    private fun updateOwnedImageGeometry() {
        if (disposed || editor.isDisposed) return
        ownedImages.values.forEach { presentation ->
            if (presentation.inlay.isValid) presentation.inlay.update()
        }
    }

    internal fun invalidateNavigation() {
        navigationSnapshot = null
    }

    fun revokeForSource(retainValidatedNavigation: Boolean = false) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        requestGeneration += 1
        viewportAdmissionGeneration += 1
        pendingImageLoads = 0
        admissionQueue.clear()
        artifactBudget.releaseOwner(NativeArtifactOwner.HOST_RESOURCE)
        currentPlanIdentity = null
        currentResources = emptyList()
        decodedImages.clear()
        imageActivityTracker.clear()
        // Only a pre-planning lease failure may retain the previously validated
        // link intent. It is independent of retired visual/image generations.
        if (!retainValidatedNavigation) invalidateNavigation()
        try {
            clearOwnedImages()
        } catch (failure: Throwable) {
            invalidateNavigation()
            throw failure
        }
    }

    fun applyPlan(plan: NativeProjectionPlan, publishNavigation: Boolean = true) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        requestGeneration += 1
        viewportAdmissionGeneration += 1
        pendingImageLoads = 0
        admissionQueue.clear()
        artifactBudget.releaseOwner(NativeArtifactOwner.HOST_RESOURCE)
        // Replacement, including degraded or failed planning, invalidates old
        // navigation authority; only successful parser-derived intents replace it.
        navigationSnapshot = null
        val nextResources = NativeHostResourceProjectionPlanner.plan(plan)
        val imageResources = nextResources.filter { it.kind == NativeHostResourceKind.LOCAL_IMAGE }
        val richEnabled = runCatching(richPresentationEnabled).getOrDefault(false)
        val caretActivity = CaretActivitySnapshot.capture(editor)
        presentationBatch.run(NativeArtifactOwner.HOST_RESOURCE) {
            clearOwnedImages()
            decodedImages.clear()
            currentPlanIdentity = plan.identity
            currentResources = nextResources
            if (plan.status != ProjectionPlanStatus.READY || imageResources.isEmpty()) {
                imageActivityTracker.clear()
            } else {
                imageActivityTracker.reset(imageResources, caretActivity, richEnabled)
            }
            if (plan.status != ProjectionPlanStatus.READY || currentResources.isEmpty()) return@run
            applyImages(plan)
            if (publishNavigation) publishAppliedNavigation(plan)
        }
    }

    /** Parent publication happens only after the complete, still-current plan succeeds. */
    internal fun publishAppliedNavigation(plan: NativeProjectionPlan) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        invalidateNavigation()
        if (plan.status != ProjectionPlanStatus.READY || currentPlanIdentity != plan.identity ||
            !matchesCurrentIdentity(plan.identity)
        ) return
        val externalLinks = currentResources.filter { it.kind == NativeHostResourceKind.EXTERNAL_LINK }
        if (externalLinks.isNotEmpty()) navigationSnapshot = NavigationSnapshot(plan.identity, externalLinks)
    }

    private fun applyImages(plan: NativeProjectionPlan) {
        val imageProjections = currentResources.filter { it.kind == NativeHostResourceKind.LOCAL_IMAGE }
        if (imageProjections.isEmpty()) return
        if (!runCatching(richPresentationEnabled).getOrDefault(false)) {
            accessibilityFallbacks += imageProjections.size
            return
        }
        val documentPath = runCatching(documentPathProvider).getOrNull()
        if (documentPath == null) {
            imageFailures += imageProjections.size
            return
        }

        val generation = requestGeneration
        imageProjections.forEach { projection ->
            admissionQueue.enqueue(
                ResourceKey.of(projection),
                QueuedImageLoad(
                    generation = generation,
                    planIdentity = plan.identity,
                    documentPath = documentPath,
                    projection = projection,
                ),
            )
        }
        pumpImageLoadQueue()
    }

    internal fun refreshViewportAdmission() {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        val identity = currentPlanIdentity ?: return
        if (!isCurrent(identity)) return
        val viewport = artifactBudget.viewportWindow(editor)
        admissionQueue.promoteEvictedInViewport(
            viewport = viewport,
            inFlightCount = inFlightImageLoads,
        ) { extraArtifacts, extraPixels, extraBytes ->
            artifactBudget.canFitWithoutEvictingVisible(extraArtifacts, extraPixels, extraBytes, viewport)
        }
        currentResources.forEach { projection ->
            if (projection.kind == NativeHostResourceKind.LOCAL_IMAGE) {
                val key = ResourceKey.of(projection)
                if (key in decodedImages && viewport.admits(projection.sourceRange)) {
                    artifactBudget.touch(NativeArtifactOwner.HOST_RESOURCE, key)
                }
            }
        }
        pumpImageLoadQueue()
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

    private fun pumpImageLoadQueue() {
        if (pumpingImageLoads || disposed || editor.isDisposed) return
        if (!runCatching(richPresentationEnabled).getOrDefault(false)) return
        val viewport = artifactBudget.viewportWindow(editor)
        val anchorOffset = editor.caretModel.primaryCaret.offset
        pumpingImageLoads = true
        try {
            while (!disposed && !editor.isDisposed && inFlightImageLoads < artifactBudget.maxInFlightImageLoads) {
                val (key, load) = admissionQueue.pollNextAdmitted(viewport, anchorOffset) ?: break
                if (load.generation != requestGeneration || !isCurrent(load.planIdentity) || key in decodedImages) {
                    continue
                }
                dispatchImageLoad(load)
            }
        } finally {
            pumpingImageLoads = false
        }
    }

    private fun dispatchImageLoad(load: QueuedImageLoad) {
        pendingImageLoads += 1
        inFlightImageLoads += 1
        var delivered = false
        var scheduled = false
        try {
            ApplicationManager.getApplication().executeOnPooledThread {
                val result = runCatching { imageResolver(load.documentPath, load.projection.target) }
                    .getOrElse { NativeLocalImageResult.Failure(com.algorist.markflow.trust.NativeLocalImageFailureCode.DECODE_FAILED) }
                completedImageLoads.offer(
                    CompletedImageLoad(
                        load = load,
                        result = result,
                        onDelivered = {
                            if (!delivered) {
                                delivered = true
                                inFlightImageLoads = max(0, inFlightImageLoads - 1)
                            }
                        },
                    ),
                )
            }
            scheduled = true
        } finally {
            if (!scheduled && !delivered) {
                delivered = true
                inFlightImageLoads = max(0, inFlightImageLoads - 1)
                if (load.generation == requestGeneration && pendingImageLoads > 0) {
                    pendingImageLoads -= 1
                }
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
        imageActivityTracker.reconcile(
            batch = presentationBatch,
            caretActivity = caretActivity,
            richEnabled = richEnabled,
            hasOwned = ownedImages.isNotEmpty(),
            batchOwner = NativeArtifactOwner.HOST_RESOURCE,
            onDisableRich = ::clearOwnedImages,
            onFullEnable = { activeKeys ->
                currentResources
                    .asSequence()
                    .filter { it.kind == NativeHostResourceKind.LOCAL_IMAGE }
                    .forEach { projection ->
                        val key = ResourceKey.of(projection)
                        if (key in activeKeys) {
                            removeOwnedImage(key)
                        } else {
                            decodedImages[key]?.let { artifact -> installIfCurrent(plan.identity, projection, artifact) }
                        }
                    }
            },
            onIncremental = { toActivate, toDeactivate ->
                toActivate.forEach(::removeOwnedImage)
                toDeactivate.forEach { projection ->
                    val key = ResourceKey.of(projection)
                    decodedImages[key]?.let { artifact -> installIfCurrent(plan.identity, projection, artifact) }
                }
            },
        )
    }

    fun evidenceSnapshot(): NativeHostResourcePresentationEvidence = NativeHostResourcePresentationEvidence(
        planIdentity = currentPlanIdentity,
        navigationIdentity = navigationSnapshot?.identity,
        localImages = currentResources.count { it.kind == NativeHostResourceKind.LOCAL_IMAGE },
        externalLinks = navigationSnapshot?.links?.size ?: 0,
        pendingImageLoads = pendingImageLoads,
        decodedImages = decodedImages.size,
        ownedImageInlays = ownedImages.values.count { it.inlay.isValid },
        ownedImageFolds = ownedImages.values.count { it.fold.isValid },
        staleImageResultsRejected = staleImageResultsRejected,
        imageFailures = imageFailures,
        accessibilityFallbacks = accessibilityFallbacks,
        navigationAccepted = navigationAccepted,
        navigationRejected = navigationRejected,
    )

    internal fun activateExternalLinkAt(offset: Int, explicitUserGesture: Boolean): Boolean {
        if (disposed || editor.isDisposed || !explicitUserGesture) {
            navigationRejected += 1
            return false
        }
        val navigation = navigationSnapshot
        if (navigation == null || !matchesCurrentIdentity(navigation.identity)) {
            navigationSnapshot = null
            navigationRejected += 1
            return false
        }
        val projection = navigation.links.firstOrNull { candidate ->
            candidate.activationRange?.containsStrict(offset) == true
        }
        if (projection == null) {
            navigationRejected += 1
            return false
        }
        val uri = ExternalNavigationPolicy.validateHttpUrl(projection.target)
        if (uri == null) {
            navigationRejected += 1
            return false
        }
        return try {
            externalNavigator(uri)
            navigationAccepted += 1
            true
        } catch (_: RuntimeException) {
            navigationRejected += 1
            false
        }
    }

    internal fun handleExplicitNavigation(mouse: MouseEvent) {
        if (disposed || editor.isDisposed) return
        if (mouse.button != MouseEvent.BUTTON1 || (!mouse.isControlDown && !mouse.isMetaDown)) return
        // Revoked navigation may follow an unverified folding rollback. Avoid
        // querying the editor's potentially invalid coordinate mapping at all.
        if (navigationSnapshot == null) {
            navigationRejected += 1
            return
        }
        val offset = editor.logicalPositionToOffset(editor.xyToLogicalPosition(mouse.point))
        if (activateExternalLinkAt(offset, explicitUserGesture = true)) {
            mouse.consume()
        }
    }

    private fun flushCompletedImageLoads(batch: List<CompletedImageLoad>) {
        if (batch.isEmpty()) return
        try {
            var batchFailure = collectBatchDeliveryFailures(batch) { it.onDelivered() }
            if (!disposed && !editor.isDisposed) {
                ApplicationManager.getApplication().assertIsDispatchThread()
                val toInstall = mutableListOf<RecordedImageLoad>()
                presentationBatch.run(NativeArtifactOwner.HOST_RESOURCE) {
                    val recordFailure = collectBatchDeliveryFailures(batch) { item ->
                        recordCompletedImageLoad(item, toInstall)
                    }
                    batchFailure = mergeBatchDeliveryFailure(batchFailure, recordFailure)
                    val installFailure = collectBatchDeliveryFailures(toInstall) { recorded ->
                        installRecordedImageLoad(recorded)
                    }
                    batchFailure = mergeBatchDeliveryFailure(batchFailure, installFailure)
                }
            }
            batchFailure?.let { throw it }
        } finally {
            if (!disposed && !editor.isDisposed) {
                pumpImageLoadQueue()
            }
        }
    }

    private fun recordCompletedImageLoad(
        item: CompletedImageLoad,
        toInstall: MutableList<RecordedImageLoad>,
    ) {
        val load = item.load
        if (load.generation == requestGeneration && pendingImageLoads > 0) {
            pendingImageLoads -= 1
        }
        if (load.generation != requestGeneration || !isCurrent(load.planIdentity)) {
            staleImageResultsRejected += 1
            return
        }
        when (val result = item.result) {
            is NativeLocalImageResult.Failure -> imageFailures += 1
            is NativeLocalImageResult.Success -> recordLoadedImage(load, result.artifact, toInstall)
        }
    }

    private fun recordLoadedImage(
        load: QueuedImageLoad,
        artifact: NativeLocalImageArtifact,
        toInstall: MutableList<RecordedImageLoad>,
    ) {
        val key = ResourceKey.of(load.projection)
        decodedImages[key] = artifact
        val currentViewport = artifactBudget.viewportWindow(editor)
        try {
            artifactBudget.record(
                owner = NativeArtifactOwner.HOST_RESOURCE,
                key = key,
                image = artifact.image,
                sourceRange = load.projection.sourceRange,
                currentViewport = currentViewport,
            ) { evictedAtWindow, evictedPixels, evictedBytes ->
                evictDecodedImage(
                    key,
                    load.generation,
                    load.planIdentity,
                    load.documentPath,
                    load.projection,
                    evictedAtWindow,
                    evictedPixels,
                    evictedBytes,
                )
            }
        } finally {
            if (decodedImages[key] === artifact) {
                toInstall += RecordedImageLoad(key, load, artifact)
            }
        }
    }

    private fun installRecordedImageLoad(recorded: RecordedImageLoad) {
        if (decodedImages[recorded.key] !== recorded.artifact) return
        if (!isActive(recorded.load.projection)) {
            installIfCurrent(recorded.load.planIdentity, recorded.load.projection, recorded.artifact)
        } else {
            imageActivityTracker.markRevealed(recorded.key)
        }
    }

    private fun evictDecodedImage(
        key: ResourceKey,
        generation: Long,
        planIdentity: ProjectionSourceIdentity,
        documentPath: Path,
        projection: NativeHostResourceProjection,
        evictedAtWindow: NativeViewportWindow,
        evictedPixels: Long,
        evictedBytes: Long,
    ) {
        decodedImages.remove(key)
        removeOwnedImage(key)
        if (!disposed && !editor.isDisposed && generation == requestGeneration && currentPlanIdentity == planIdentity) {
            admissionQueue.recordEvicted(
                key,
                QueuedImageLoad(
                    generation = generation,
                    planIdentity = planIdentity,
                    documentPath = documentPath,
                    projection = projection,
                ),
                evictedAtWindow = evictedAtWindow,
                evictedPixels = evictedPixels,
                evictedBytes = evictedBytes,
            )
        }
    }

    private fun installIfCurrent(
        planIdentity: ProjectionSourceIdentity,
        projection: NativeHostResourceProjection,
        artifact: NativeLocalImageArtifact,
    ) {
        if (!isCurrent(planIdentity) || isActive(projection)) return
        val key = ResourceKey.of(projection)
        if (ownedImages[key]?.let { it.fold.isValid && it.inlay.isValid } == true) return
        removeOwnedImage(key)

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
            if (!canInstallImageInlay(key, planIdentity, projection, artifact, installedFold)) {
                presentationBatch.removeFolds(listOf(installedFold))
                return@afterFolding
            }
            val inlay = editor.inlayModel.addBlockElement(
                projection.sourceRange.endOffset,
                true,
                true,
                0,
                NativeLocalImageInlayRenderer(editor, artifact.image),
            )
            if (inlay == null) {
                presentationBatch.removeFolds(listOf(installedFold))
                return@afterFolding
            }
            ownedImages[key] = OwnedImagePresentation(installedFold, inlay)

            neutralityGuard.verifyUnchanged("native local-image presentation")
        }
    }

    private fun canInstallImageInlay(
        key: ResourceKey,
        planIdentity: ProjectionSourceIdentity,
        projection: NativeHostResourceProjection,
        artifact: NativeLocalImageArtifact,
        installedFold: FoldRegion,
    ): Boolean {
        if (disposed || !installedFold.isValid || installedFold.isExpanded) return false
        if (ownedImages[key] != null || decodedImages[key] !== artifact) return false
        return isCurrent(planIdentity) && !isActive(projection)
    }

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        // This predicate is used only for image results/install, not explicit link navigation.
        runCatching(richPresentationEnabled).getOrDefault(false) &&
            currentPlanIdentity == identity && matchesCurrentIdentity(identity)

    // Host link/resource intents depend on parser-authoritative source, not
    // rendering configuration. Compare the current source and stamp to the
    // already validated plan; the parent checks current configuration on replacement.
    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        identity.matchesDocument(editor.document)

    private fun isActive(projection: NativeHostResourceProjection): Boolean {
        val range = projection.sourceRange
        return editor.caretModel.allCarets.any { caret ->
            (caret.offset >= range.startOffset && caret.offset <= range.endOffset) ||
                (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
        }
    }

    private fun clearOwnedImages() {
        presentationBatch.run(NativeArtifactOwner.HOST_RESOURCE) {
            completeNativePresentationCleanup(ownedImages.keys.toList(), ::removeOwnedImage)
        }
    }

    private fun removeOwnedImage(key: ResourceKey) = ownedImages.retireNativeOwnedEntry(key) { presentation ->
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
        check(!disposed) { "native host-resource presentation controller is disposed" }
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
        requestGeneration += 1
        viewportAdmissionGeneration += 1
        pendingImageLoads = 0
        admissionQueue.clear()
        completedImageLoads.clear()
        artifactBudget.unregisterViewportAdmissionListener(NativeArtifactOwner.HOST_RESOURCE)
        artifactBudget.releaseOwner(NativeArtifactOwner.HOST_RESOURCE)
        decodedImages.clear()
        currentResources = emptyList()
        currentPlanIdentity = null
        navigationSnapshot = null
        completeNativePresentationDisposal(
            { Disposer.dispose(foldingListenerLifetime) },
            { editor.removeEditorMouseListener(mouseListener) },
            { editor.scrollingModel.removeVisibleAreaListener(visibleAreaListener) },
            { editor.contentComponent.removePropertyChangeListener("font", fontListener) },
            { (editor as? EditorEx)?.removePropertyChangeListener(editorFontListener) },
            { clearOwnedImages() },
        )
    }

    private data class CompletedImageLoad(
        val load: QueuedImageLoad,
        val result: NativeLocalImageResult,
        val onDelivered: () -> Unit,
    )

    private data class RecordedImageLoad(
        val key: ResourceKey,
        val load: QueuedImageLoad,
        val artifact: NativeLocalImageArtifact,
    )

    private data class QueuedImageLoad(
        val generation: Long,
        val planIdentity: ProjectionSourceIdentity,
        val documentPath: Path,
        val projection: NativeHostResourceProjection,
    )

    private data class NavigationSnapshot(
        val identity: ProjectionSourceIdentity,
        val links: List<NativeHostResourceProjection>,
    )

    private data class ResourceKey(
        val startOffset: Int,
        val endOffset: Int,
        val target: String,
    ) {
        companion object {
            fun of(projection: NativeHostResourceProjection): ResourceKey = ResourceKey(
                projection.sourceRange.startOffset,
                projection.sourceRange.endOffset,
                projection.target,
            )
        }
    }

    private data class OwnedImagePresentation(
        val fold: FoldRegion,
        val inlay: Inlay<*>,
    )

    companion object {
        private const val ZERO_WIDTH_PLACEHOLDER = "\u200B"
    }
}

internal fun calculateNativeLocalImageDimensions(
    imageWidth: Int,
    imageHeight: Int,
    viewportWidth: Int,
): Pair<Int, Int> {
    require(imageWidth > 0 && imageHeight > 0)
    val availableWidth = max(1, viewportWidth)
    val scale = min(
        1.0,
        min(
            availableWidth.toDouble() / imageWidth.toDouble(),
            MAX_LOCAL_IMAGE_PRESENTATION_HEIGHT.toDouble() / imageHeight.toDouble(),
        )
    )
    return max(1, (imageWidth * scale).roundToInt()) to max(1, (imageHeight * scale).roundToInt())
}

private class NativeLocalImageInlayRenderer(
    private val editor: Editor,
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
        val graphics2D = g as? Graphics2D
        val previousInterpolation = graphics2D?.getRenderingHint(RenderingHints.KEY_INTERPOLATION)
        graphics2D?.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(image, targetRegion.x, targetRegion.y, width, height, null)
        if (previousInterpolation != null) {
            graphics2D.setRenderingHint(RenderingHints.KEY_INTERPOLATION, previousInterpolation)
        }
    }

    private fun dimensions(): Pair<Int, Int> = calculateNativeLocalImageDimensions(
        imageWidth = image.width,
        imageHeight = image.height,
        viewportWidth = layoutPolicy.blockContentWidth { image.width },
    )
}

private fun ProjectionRange.containsStrict(offset: Int): Boolean = offset >= startOffset && offset < endOffset

private const val MAX_LOCAL_IMAGE_PRESENTATION_HEIGHT = 1024
