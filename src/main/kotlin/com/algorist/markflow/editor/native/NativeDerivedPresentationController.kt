package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererIdentity
import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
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
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.util.ui.accessibility.ScreenReader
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
        normalizeMermaidPresentationWidth(editor.scrollingModel.visibleArea.width)
    },
) : Disposable {
    private val gson = Gson()
    private val pending = LinkedHashMap<String, PendingRequest>()
    private val decoded = LinkedHashMap<ProjectionKey, DecodedArtifact>()
    private val reservedFolds = LinkedHashMap<ProjectionKey, FoldRegion>()
    private val ownedInlays = LinkedHashMap<ProjectionKey, Inlay<*>>()
    private val errorMessages = LinkedHashMap<ProjectionKey, String>()
    private val errorInlays = LinkedHashMap<ProjectionKey, Inlay<*>>()
    private var currentPlanIdentity: ProjectionSourceIdentity? = null
    private var currentPlan: NativeProjectionPlan? = null
    private var currentDerived = emptyList<NativeDerivedProjection>()
    private var disposed = false
    private var viewportRefreshGeneration = 0L
    private var lastObservedVisibleAreaWidth = editor.scrollingModel.visibleArea.width
    private var lastRequestedPresentationWidth: Int? = null
    private var staleResultsRejected = 0L
    private var rendererFailures = 0L
    private var missingArtifacts = 0L
    private var accessibilityFallbacks = 0L
    private var mouseReveals = 0L
    private var renderRequests = 0L
    private var lastPlanCarriedArtifacts = 0

    private val visibleAreaListener = object : VisibleAreaListener {
        override fun visibleAreaChanged(event: VisibleAreaEvent) {
            if (disposed || editor.isDisposed) return
            val width = event.newRectangle.width
            if (width == lastObservedVisibleAreaWidth) return
            lastObservedVisibleAreaWidth = width
            updateKatexDisplayInlayGeometry()
            schedulePresentationWidthRefresh()
        }
    }

    private val fontListener = PropertyChangeListener {
        if (disposed || editor.isDisposed) return@PropertyChangeListener
        updateKatexDisplayInlayGeometry()
    }

    private fun updateKatexDisplayInlayGeometry() {
        ownedInlays.forEach { (key, inlay) ->
            if (key.kind == NativeDerivedProjectionKind.KATEX_DISPLAY && inlay.isValid) {
                inlay.update()
            }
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

    init {
        ApplicationManager.getApplication().assertIsDispatchThread()
        editor.addEditorMouseListener(mouseListener)
        editor.scrollingModel.addVisibleAreaListener(visibleAreaListener)
        editor.contentComponent.addPropertyChangeListener("font", fontListener)
    }

    fun applyPlan(plan: NativeProjectionPlan) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()

        val nextDerived = NativeDerivedProjectionPlanner.plan(plan)
        val richEnabled = runCatching(richPresentationEnabled).getOrDefault(false)
        val presentationWidth = currentPresentationWidth()
        val hasDecodedMermaid = currentDerived.any { projection ->
            projection.kind == NativeDerivedProjectionKind.MERMAID &&
                ProjectionKey.of(projection) in decoded
        }
        val mermaidCarryCompatible =
            !hasDecodedMermaid ||
                (presentationWidth != null && presentationWidth == lastRequestedPresentationWidth)
        val canCarryDecoded =
            plan.status == ProjectionPlanStatus.READY &&
                richEnabled &&
                currentPlanIdentity?.configGeneration == plan.identity.configGeneration &&
                mermaidCarryCompatible

        cancelPending()
        val carriedKeys = if (canCarryDecoded) {
            carryForwardStableDecoded(nextDerived)
        } else {
            clearOwnedPresentation()
            clearErrorPresentation()
            decoded.clear()
            errorMessages.clear()
            emptySet()
        }

        currentPlanIdentity = plan.identity
        currentPlan = plan
        currentDerived = nextDerived
        lastPlanCarriedArtifacts = carriedKeys.size
        val carriedMermaid = currentDerived.any { projection ->
            projection.kind == NativeDerivedProjectionKind.MERMAID &&
                ProjectionKey.of(projection) in carriedKeys
        }
        if (!carriedMermaid) {
            lastRequestedPresentationWidth = null
        }

        if (plan.status != ProjectionPlanStatus.READY || currentDerived.isEmpty()) return
        if (!richEnabled) {
            accessibilityFallbacks += currentDerived.size
            return
        }

        val projectionsToRender = currentDerived.filter { ProjectionKey.of(it) !in carriedKeys }
        if (projectionsToRender.isEmpty()) {
            refreshActivity(plan)
            return
        }

        val selectedRuntime = runtime
            ?: runtimeProvider?.invoke()?.also { runtime = it }
            ?: run {
                rendererFailures += projectionsToRender.size
                return
            }
        val settings = runCatching(settingsProvider).getOrElse {
            rendererFailures += projectionsToRender.size
            return
        }

        projectionsToRender.forEach { projection ->
            // Reserve the exact derived source range while it is still expanded. This keeps exact
            // Markdown visible while rendering is pending, but prevents later platform Markdown
            // folding from claiming the same range before the renderer artifact arrives.
            reserveFold(projection)
            request(
                selectedRuntime,
                plan.identity,
                projection,
                settings,
                presentationWidth = presentationWidth,
            )
        }
        refreshActivity(plan)
    }

    internal fun refreshMermaidPresentationWidth(width: Int) {
        requireAlive()
        ApplicationManager.getApplication().assertIsDispatchThread()
        val normalizedWidth = normalizeMermaidPresentationWidth(width) ?: return
        if (normalizedWidth == lastRequestedPresentationWidth) return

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

        cancelPending { pendingRequest ->
            pendingRequest.projection.kind == NativeDerivedProjectionKind.MERMAID
        }
        mermaid.forEach { projection ->
            val key = ProjectionKey.of(projection)
            decoded.remove(key)
            errorMessages.remove(key)
            releaseOwned(key)
            removeErrorInlay(key)
        }

        val selectedRuntime = runtime
            ?: runtimeProvider?.invoke()?.also { runtime = it }
            ?: run {
                rendererFailures += mermaid.size
                return
            }
        val settings = runCatching(settingsProvider).getOrElse {
            rendererFailures += mermaid.size
            return
        }

        mermaid.forEach { projection ->
            reserveFold(projection)
            request(
                selectedRuntime,
                plan.identity,
                projection,
                settings,
                presentationWidth = normalizedWidth,
            )
        }
        refreshActivity(plan)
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

    fun refreshActivity(plan: NativeProjectionPlan) {
        if (disposed || editor.isDisposed) return
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (plan.identity != currentPlanIdentity || !matchesCurrentIdentity(plan.identity)) return

        currentDerived.forEach { projection ->
            val key = ProjectionKey.of(projection)
            if (isActive(projection)) {
                revealOwned(key)
                removeErrorInlay(key)
            } else {
                decoded[key]?.let { artifact -> installIfCurrent(plan.identity, projection, artifact) }
                errorMessages[key]?.let { message -> installErrorIfCurrent(plan.identity, projection, message) }
            }
        }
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

        val sourceBefore = editor.document.immutableCharSequence.toString()
        val stampBefore = editor.document.modificationStamp
        revealOwned(key)
        if (!fold.isValid || !fold.isExpanded) return false

        editor.selectionModel.removeSelection()
        editor.caretModel.primaryCaret.moveToOffset(projection.contentRange.startOffset)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        mouseReveals += 1

        check(editor.document.modificationStamp == stampBefore) {
            "derived inlay source reveal changed the authoritative Document modification stamp"
        }
        check(editor.document.immutableCharSequence.toString() == sourceBefore) {
            "derived inlay source reveal changed the authoritative Markdown source"
        }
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
        }
    }

    private fun decodeArtifactAsync(
        expected: PendingRequest,
        artifact: DerivedRendererPresentationArtifact,
    ) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val decodedArtifact = decodeArtifact(artifact)
            ApplicationManager.getApplication().invokeLater {
                if (disposed || editor.isDisposed) return@invokeLater
                if (!isCurrent(expected.planIdentity)) {
                    staleResultsRejected += 1
                    return@invokeLater
                }
                if (decodedArtifact == null) {
                    missingArtifacts += 1
                    releaseOwned(ProjectionKey.of(expected.projection))
                    return@invokeLater
                }
                val key = ProjectionKey.of(expected.projection)
                decoded[key] = decodedArtifact
                if (!isActive(expected.projection)) {
                    installIfCurrent(expected.planIdentity, expected.projection, decodedArtifact)
                }
            }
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

        val sourceBefore = editor.document.immutableCharSequence.toString()
        val stampBefore = editor.document.modificationStamp
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            if (fold.isValid) fold.isExpanded = false
        }
        if (!fold.isValid || fold.isExpanded) return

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
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                if (fold.isValid) fold.isExpanded = true
            }
            return
        }
        ownedInlays[key] = inlay

        check(editor.document.modificationStamp == stampBefore) {
            "native derived presentation changed the authoritative Document modification stamp"
        }
        check(editor.document.immutableCharSequence.toString() == sourceBefore) {
            "native derived presentation changed the authoritative Document source"
        }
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
        val inlay = editor.inlayModel.addBlockElement(
            projection.sourceRange.endOffset,
            true,
            true,
            0,
            NativeDerivedErrorInlayRenderer(editor, message),
        ) ?: return
        errorInlays[key] = inlay
    }

    private fun isCurrent(identity: ProjectionSourceIdentity): Boolean =
        currentPlanIdentity == identity && matchesCurrentIdentity(identity)

    private fun matchesCurrentIdentity(identity: ProjectionSourceIdentity): Boolean =
        ProjectionSnapshot.capture(editor.document, identity.configGeneration).identity == identity

    private fun isActive(projection: NativeDerivedProjection): Boolean {
        val range = projection.sourceRange
        return editor.caretModel.allCarets.any { caret ->
            (caret.offset >= range.startOffset && caret.offset < range.endOffset) ||
                (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
        }
    }

    private fun cancelPending(
        predicate: (PendingRequest) -> Boolean = { true },
    ) {
        val selectedRuntime = runtime
        val requestIds = pending.entries
            .filter { (_, request) -> predicate(request) }
            .map { (requestId, _) -> requestId }
        requestIds.forEach { requestId ->
            // Revoke host ownership before backend cancellation. Some runtimes complete
            // cancellation synchronously; their callback must be ignored as stale instead of
            // being counted/rendered as an ordinary renderer failure.
            if (pending.remove(requestId) != null) {
                runCatching { selectedRuntime?.cancel(requestId) }
            }
        }
    }

    private fun clearOwnedPresentation() {
        ownedInlays.values.forEach { inlay ->
            if (inlay.isValid) inlay.dispose()
        }
        ownedInlays.clear()

        if (reservedFolds.isNotEmpty() && !editor.isDisposed) {
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                reservedFolds.values.forEach { fold ->
                    if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
                }
            }
        }
        reservedFolds.clear()
    }

    private fun revealOwned(key: ProjectionKey) {
        removeOwnedInlay(key)
        val fold = reservedFolds[key] ?: return
        if (!fold.isValid || editor.isDisposed) return
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            if (fold.isValid) fold.isExpanded = true
        }
    }

    private fun releaseOwned(key: ProjectionKey) {
        removeOwnedInlay(key)
        val fold = reservedFolds.remove(key) ?: return
        if (fold.isValid && !editor.isDisposed) {
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
            }
        }
    }

    private fun removeOwnedInlay(key: ProjectionKey) {
        val inlay = ownedInlays.remove(key) ?: return
        if (inlay.isValid) inlay.dispose()
    }

    private fun clearErrorPresentation() {
        errorInlays.keys.toList().forEach(::removeErrorInlay)
    }

    private fun removeErrorInlay(key: ProjectionKey) {
        val inlay = errorInlays.remove(key) ?: return
        if (inlay.isValid) inlay.dispose()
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
        viewportRefreshGeneration += 1
        editor.removeEditorMouseListener(mouseListener)
        editor.scrollingModel.removeVisibleAreaListener(visibleAreaListener)
        editor.contentComponent.removePropertyChangeListener("font", fontListener)
        cancelPending()
        clearOwnedPresentation()
        clearErrorPresentation()
        decoded.clear()
        errorMessages.clear()
        currentDerived = emptyList()
        currentPlanIdentity = null
        currentPlan = null
        disposed = true
        val ownedRuntime = runtime
        runtime = null
        runCatching { ownedRuntime?.dispose() }
    }

    private fun onEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) action() else application.invokeLater(action)
    }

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
    mermaidSizeMode: String = "FIT_TO_VIEWPORT",
    mermaidZoomPercent: Int = 100,
    katexDisplayDensity: String = "COMFORTABLE",
): NativeDerivedInlayLayout {
    val boundedAvailableWidth = max(1, availableWidth)
    val drawDimensions = calculateNativeRasterDimensions(
        kind = kind,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        viewportWidth = boundedAvailableWidth,
        lineHeight = lineHeight,
        mermaidSizeMode = mermaidSizeMode,
        mermaidZoomPercent = mermaidZoomPercent,
    )
    val drawWidth = drawDimensions.first
    val drawHeight = drawDimensions.second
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

internal class NativeRasterInlayRenderer(
    private val editor: Editor,
    var projection: NativeDerivedProjection,
    private val image: BufferedImage,
    private val settingsProvider: () -> MarkFlowRuntimeSettings,
) : EditorCustomElementRenderer {
    private val layoutPolicy = NativePresentationLayoutPolicy(editor)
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
        val graphics2D = g as? Graphics2D
        if (graphics2D != null) {
            val previousInterpolation = graphics2D.getRenderingHint(RenderingHints.KEY_INTERPOLATION)
            graphics2D.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR,
            )
            try {
                graphics2D.drawImage(image, raster.x, raster.y, raster.width, raster.height, null)
            } finally {
                if (previousInterpolation != null) {
                    graphics2D.setRenderingHint(RenderingHints.KEY_INTERPOLATION, previousInterpolation)
                }
            }
        } else {
            g.drawImage(image, raster.x, raster.y, raster.width, raster.height, null)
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
        val availableWidth = if (projection.kind == NativeDerivedProjectionKind.KATEX_DISPLAY) {
            layoutPolicy.availableContentWidth(compactInset) { image.width }
        } else {
            max(1, editor.scrollingModel.visibleArea.width - 24)
        }
        return calculateNativeDerivedInlayLayout(
            kind = projection.kind,
            imageWidth = image.width,
            imageHeight = image.height,
            availableWidth = availableWidth,
            lineHeight = editor.lineHeight,
            compactInset = compactInset,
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
    private val displayText = "Mermaid: $message"

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val font = editor.contentComponent.font
        val metrics = editor.contentComponent.getFontMetrics(font)
        val available = max(1, editor.scrollingModel.visibleArea.width - 24)
        return min(available, max(1, metrics.stringWidth(displayText) + 16))
    }

    override fun calcHeightInPixels(inlay: Inlay<*>): Int = editor.lineHeight + 8

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val font = editor.contentComponent.font
        g.font = font
        g.color = textAttributes.foregroundColor ?: editor.colorsScheme.defaultForeground
        val metrics = g.getFontMetrics(font)
        val baseline = targetRegion.y + max(metrics.ascent, (targetRegion.height + metrics.ascent - metrics.descent) / 2)
        g.drawString(displayText, targetRegion.x + 8, baseline)
    }
}
