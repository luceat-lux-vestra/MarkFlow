package com.algorist.markflow.editor.native

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import java.awt.Point
import java.awt.image.BufferedImage
import java.awt.image.DataBuffer
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

internal enum class NativeArtifactOwner {
    DERIVED,
    HOST_RESOURCE,
    RAW_HTML,
}

internal data class NativeArtifactBudgetSnapshot(
    val liveArtifacts: Int,
    val livePixels: Long,
    val liveBytes: Long,
    val totalEvictions: Long,
    val maxTotalArtifacts: Int,
    val maxTotalPixels: Long,
    val maxTotalBytes: Long,
    val maxInFlightDerivedRequests: Int,
    val maxInFlightImageLoads: Int,
    val maxInFlightRawHtmlRenders: Int,
)

internal data class NativeViewportWindow(
    val startOffset: Int,
    val endOffset: Int,
    val unbounded: Boolean = false,
) {
    fun admits(range: ProjectionRange): Boolean =
        unbounded || (range.startOffset <= endOffset && range.endOffset >= startOffset)

    fun distanceTo(range: ProjectionRange, anchorOffset: Int): Int {
        val midpoint = range.startOffset + ((range.endOffset - range.startOffset) ushr 1)
        return abs(midpoint - anchorOffset)
    }

    companion object {
        val UNBOUNDED = NativeViewportWindow(startOffset = 0, endOffset = Int.MAX_VALUE, unbounded = true)
        const val DEFAULT_OVERSCAN_PX = 600

        fun fromEditor(editor: Editor, overscanPx: Int = DEFAULT_OVERSCAN_PX): NativeViewportWindow {
            if (editor.isDisposed) return UNBOUNDED
            val textLength = editor.document.textLength
            if (textLength <= 0) return UNBOUNDED
            val visible = editor.scrollingModel.visibleArea
            if (visible.width <= 0 || visible.height <= 0) return UNBOUNDED

            val margin = max(overscanPx, visible.height)
            val topY = max(0, visible.y - margin)
            val bottomY = max(topY, visible.y + visible.height + margin)
            val startOffset = editor.logicalPositionToOffset(
                editor.xyToLogicalPosition(Point(0, topY)),
            ).coerceIn(0, textLength)
            val endLine = editor.xyToLogicalPosition(Point(0, bottomY)).line
                .coerceIn(0, max(0, editor.document.lineCount - 1))
            val endOffset = editor.document.getLineEndOffset(endLine).coerceIn(startOffset, textLength)
            return NativeViewportWindow(startOffset = startOffset, endOffset = endOffset, unbounded = false)
        }
    }
}

internal fun estimateBufferedImageBytes(image: BufferedImage): Long {
    val buffer = image.raster.dataBuffer
    val elementBytes = when (buffer.dataType) {
        DataBuffer.TYPE_BYTE -> 1L
        DataBuffer.TYPE_SHORT, DataBuffer.TYPE_USHORT -> 2L
        DataBuffer.TYPE_INT, DataBuffer.TYPE_FLOAT -> 4L
        DataBuffer.TYPE_DOUBLE -> 8L
        else -> NativePresentationArtifactBudget.BYTES_PER_PIXEL_RGBA
    }
    return max(buffer.numBanks.toLong() * buffer.size.toLong() * elementBytes, 1L)
}

/**
 * Per-editor, EDT-only aggregate memory and in-flight admission budget shared across
 * derived (Mermaid/KaTeX), host local-image, and raw-HTML raster presentation controllers.
 *
 * Preserves per-resource security ceilings owned by each decoder/resolver while bounding
 * combined decoded bitmap footprint and preventing burst queue overflow on dense documents.
 */
internal class NativePresentationArtifactBudget(
    val maxTotalArtifacts: Int = DEFAULT_MAX_TOTAL_ARTIFACTS,
    val maxTotalPixels: Long = DEFAULT_MAX_TOTAL_PIXELS,
    val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    val maxInFlightDerivedRequests: Int = DEFAULT_MAX_IN_FLIGHT_DERIVED,
    val maxInFlightImageLoads: Int = DEFAULT_MAX_IN_FLIGHT_IMAGES,
    val maxInFlightRawHtmlRenders: Int = DEFAULT_MAX_IN_FLIGHT_RAW_HTML,
    private val viewportWindowProvider: (() -> NativeViewportWindow)? = null,
) {
    init {
        require(maxTotalArtifacts > 0) { "maxTotalArtifacts must be positive" }
        require(maxTotalPixels > 0L) { "maxTotalPixels must be positive" }
        require(maxTotalBytes > 0L) { "maxTotalBytes must be positive" }
        require(maxInFlightDerivedRequests > 0) { "maxInFlightDerivedRequests must be positive" }
        require(maxInFlightImageLoads > 0) { "maxInFlightImageLoads must be positive" }
        require(maxInFlightRawHtmlRenders > 0) { "maxInFlightRawHtmlRenders must be positive" }
    }

    private data class EntryKey(
        val owner: NativeArtifactOwner,
        val key: Any,
    )

    private data class Entry(
        val pixels: Long,
        val bytes: Long,
        val sourceRange: ProjectionRange,
        val onEvict: (evictedAtWindow: NativeViewportWindow, evictedPixels: Long, evictedBytes: Long) -> Unit,
    )

    // Access-ordered so iteration visits least-recently-used entries first.
    private val entries = LinkedHashMap<EntryKey, Entry>(16, 0.75f, true)
    private var livePixels = 0L
    private var liveBytes = 0L
    private var totalEvictions = 0L
    private var sharedBatchEditor: Editor? = null
    private var sharedBatch: NativePresentationBatch? = null
    private val viewportAdmissionListeners = LinkedHashMap<NativeArtifactOwner, () -> Unit>()

    fun batchFor(editor: Editor): NativePresentationBatch {
        val current = sharedBatch
        if (current != null && sharedBatchEditor === editor) return current
        return NativePresentationBatch(editor) { completedOwners ->
            notifyViewportAdmissionListeners(completedOwners)
        }.also {
            sharedBatchEditor = editor
            sharedBatch = it
        }
    }

    fun registerViewportAdmissionListener(owner: NativeArtifactOwner, listener: () -> Unit) {
        viewportAdmissionListeners[owner] = listener
    }

    fun unregisterViewportAdmissionListener(owner: NativeArtifactOwner) {
        viewportAdmissionListeners.remove(owner)
    }

    private fun notifyViewportAdmissionListeners(completedOwners: Set<Any>) {
        if (viewportAdmissionListeners.isEmpty()) return
        val targets = mutableListOf<() -> Unit>()
        for ((owner, listener) in viewportAdmissionListeners) {
            if (owner !in completedOwners) {
                targets += listener
            }
        }
        if (targets.isNotEmpty()) {
            completeNativePresentationCleanup(targets) { it() }
        }
    }

    fun viewportWindow(editor: Editor): NativeViewportWindow =
        viewportWindowProvider?.invoke() ?: NativeViewportWindow.fromEditor(editor)

    fun canFitWithoutEvictingVisible(
        extraArtifacts: Int,
        extraPixels: Long,
        extraBytes: Long,
        currentViewport: NativeViewportWindow,
    ): Boolean {
        var visibleArtifacts = 0
        var visiblePixels = 0L
        var visibleBytes = 0L
        for (entry in entries.values) {
            if (currentViewport.admits(entry.sourceRange)) {
                visibleArtifacts += 1
                visiblePixels += entry.pixels
                visibleBytes += entry.bytes
            }
        }
        return visibleArtifacts + extraArtifacts <= maxTotalArtifacts &&
            visiblePixels + extraPixels <= maxTotalPixels &&
            visibleBytes + extraBytes <= maxTotalBytes
    }

    fun record(
        owner: NativeArtifactOwner,
        key: Any,
        image: BufferedImage,
        sourceRange: ProjectionRange,
        currentViewport: NativeViewportWindow,
        onEvict: (evictedAtWindow: NativeViewportWindow, evictedPixels: Long, evictedBytes: Long) -> Unit,
    ) {
        val entryKey = EntryKey(owner, key)
        val pixels = image.width.toLong() * image.height.toLong()
        val bytes = estimateBufferedImageBytes(image)
        val incomingAdmitted = currentViewport.admits(sourceRange)

        entries.remove(entryKey)?.let { previous ->
            livePixels = max(0L, livePixels - previous.pixels)
            liveBytes = max(0L, liveBytes - previous.bytes)
        }
        entries[entryKey] = Entry(
            pixels = pixels,
            bytes = bytes,
            sourceRange = sourceRange,
            onEvict = onEvict,
        )
        livePixels += pixels
        liveBytes += bytes

        val evictionCallbacks = mutableListOf<() -> Unit>()
        while (entries.size > 1 && isOverBudget()) {
            val victimKey = selectVictimKey(
                incomingKey = entryKey,
                incomingAdmitted = incomingAdmitted,
                currentViewport = currentViewport,
            ) ?: break
            val victim = entries.remove(victimKey) ?: break
            livePixels = max(0L, livePixels - victim.pixels)
            liveBytes = max(0L, liveBytes - victim.bytes)
            totalEvictions += 1L
            evictionCallbacks += { victim.onEvict(currentViewport, victim.pixels, victim.bytes) }
        }
        if (evictionCallbacks.isNotEmpty()) {
            completeNativePresentationCleanup(evictionCallbacks) { callback -> callback() }
        }
    }

    fun touch(owner: NativeArtifactOwner, key: Any) {
        if (entries[EntryKey(owner, key)] == null) return
    }

    fun release(owner: NativeArtifactOwner, key: Any) {
        entries.remove(EntryKey(owner, key))?.let { removed ->
            livePixels = max(0L, livePixels - removed.pixels)
            liveBytes = max(0L, liveBytes - removed.bytes)
        }
    }

    fun releaseOwner(owner: NativeArtifactOwner) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.owner == owner) {
                livePixels = max(0L, livePixels - entry.value.pixels)
                liveBytes = max(0L, liveBytes - entry.value.bytes)
                iterator.remove()
            }
        }
    }

    fun snapshot(): NativeArtifactBudgetSnapshot = NativeArtifactBudgetSnapshot(
        liveArtifacts = entries.size,
        livePixels = livePixels,
        liveBytes = liveBytes,
        totalEvictions = totalEvictions,
        maxTotalArtifacts = maxTotalArtifacts,
        maxTotalPixels = maxTotalPixels,
        maxTotalBytes = maxTotalBytes,
        maxInFlightDerivedRequests = maxInFlightDerivedRequests,
        maxInFlightImageLoads = maxInFlightImageLoads,
        maxInFlightRawHtmlRenders = maxInFlightRawHtmlRenders,
    )

    private fun isOverBudget(): Boolean =
        entries.size > maxTotalArtifacts || livePixels > maxTotalPixels || liveBytes > maxTotalBytes

    private fun selectVictimKey(
        incomingKey: EntryKey,
        incomingAdmitted: Boolean,
        currentViewport: NativeViewportWindow,
    ): EntryKey? {
        var fallbackKey: EntryKey? = null
        for ((candidateKey, candidate) in entries) {
            if (candidateKey == incomingKey) continue
            if (!currentViewport.admits(candidate.sourceRange)) {
                return candidateKey
            }
            if (fallbackKey == null) {
                fallbackKey = candidateKey
            }
        }
        // If all existing entries are visible and the late incoming result is off-screen,
        // evict the incoming result instead of displacing a visible preview.
        if (!incomingAdmitted) return incomingKey
        return fallbackKey
    }

    companion object {
        const val BYTES_PER_PIXEL_RGBA = 4L
        const val DEFAULT_MAX_TOTAL_ARTIFACTS = 96
        // Sized to keep two max-resolution (16 Mi px) local images in the same viewport without thrashing.
        const val DEFAULT_MAX_TOTAL_PIXELS = 32L * 1024L * 1024L
        const val DEFAULT_MAX_TOTAL_BYTES = 128L * 1024L * 1024L
        // Strictly below JcefDerivedRendererRuntime.MAX_PENDING_REQUESTS (64).
        const val DEFAULT_MAX_IN_FLIGHT_DERIVED = 24
        const val DEFAULT_MAX_IN_FLIGHT_IMAGES = 16
        const val DEFAULT_MAX_IN_FLIGHT_RAW_HTML = 16
    }
}

/**
 * Per-controller EDT-only viewport admission queue that prioritizes admitted work closest to
 * the caret/viewport anchor and holds evicted items until a bounded viewport re-admits them.
 */
internal class NativeViewportAdmissionQueue<K : Any, T : Any>(
    private val rangeOf: (T) -> ProjectionRange,
) {
    private data class EvictedEntry<T>(
        val item: T,
        val evictedOffscreen: Boolean,
        val evictedPixels: Long,
        val evictedBytes: Long,
    )

    private data class Footprint(
        val pixels: Long,
        val bytes: Long,
    )

    private val queued = LinkedHashMap<K, T>()
    private val queuedFootprints = LinkedHashMap<K, Footprint>()
    private val evicted = LinkedHashMap<K, EvictedEntry<T>>()

    fun clear() {
        queued.clear()
        queuedFootprints.clear()
        evicted.clear()
    }

    fun hasQueued(): Boolean = queued.isNotEmpty()

    fun hasPendingWork(): Boolean = queued.isNotEmpty() || evicted.isNotEmpty()

    fun enqueue(key: K, item: T) {
        evicted.remove(key)
        queuedFootprints.remove(key)
        queued[key] = item
    }

    fun remove(key: K) {
        queued.remove(key)
        queuedFootprints.remove(key)
        evicted.remove(key)
    }

    fun removeIf(predicate: (K, T) -> Boolean) {
        val removedKeys = mutableListOf<K>()
        queued.entries.removeIf { (key, item) ->
            predicate(key, item).also { removed -> if (removed) removedKeys += key }
        }
        removedKeys.forEach(queuedFootprints::remove)
        evicted.entries.removeIf { (key, entry) -> predicate(key, entry.item) }
    }

    fun recordEvicted(
        key: K,
        item: T,
        evictedAtWindow: NativeViewportWindow,
        evictedPixels: Long,
        evictedBytes: Long,
    ) {
        if (key !in queued) {
            evicted[key] = EvictedEntry(
                item = item,
                evictedOffscreen = !evictedAtWindow.admits(rangeOf(item)),
                evictedPixels = evictedPixels,
                evictedBytes = evictedBytes,
            )
        }
    }

    fun promoteEvictedInViewport(
        viewport: NativeViewportWindow,
        inFlightCount: Int = 0,
        canFitWithoutEvictingVisible: (extraArtifacts: Int, extraPixels: Long, extraBytes: Long) -> Boolean,
    ) {
        if (viewport.unbounded || evicted.isEmpty()) return
        var (reservedArtifacts, reservedPixels, reservedBytes) = countQueuedReserved(viewport, inFlightCount)
        // Pass 1: promote returning off-screen evicted items first and reserve their footprint.
        val offscreenIter = evicted.entries.iterator()
        while (offscreenIter.hasNext()) {
            val (key, entry) = offscreenIter.next()
            if (!entry.evictedOffscreen || !viewport.admits(rangeOf(entry.item))) continue
            promoteEntry(key, entry)
            offscreenIter.remove()
            reservedArtifacts += 1
            reservedPixels += entry.evictedPixels
            reservedBytes += entry.evictedBytes
        }
        // Pass 2: promote visible-evicted items only if they fit alongside existing visible + reserved work.
        val visibleIter = evicted.entries.iterator()
        while (visibleIter.hasNext()) {
            val (key, entry) = visibleIter.next()
            if (entry.evictedOffscreen || !viewport.admits(rangeOf(entry.item))) continue
            if (!canFitWithoutEvictingVisible(
                    reservedArtifacts + 1,
                    reservedPixels + entry.evictedPixels,
                    reservedBytes + entry.evictedBytes,
                )
            ) {
                continue
            }
            promoteEntry(key, entry)
            visibleIter.remove()
            reservedArtifacts += 1
            reservedPixels += entry.evictedPixels
            reservedBytes += entry.evictedBytes
        }
    }

    private fun countQueuedReserved(viewport: NativeViewportWindow, inFlightCount: Int): Triple<Int, Long, Long> {
        var artifacts = inFlightCount
        var pixels = 0L
        var bytes = 0L
        for ((key, item) in queued) {
            if (!viewport.admits(rangeOf(item))) continue
            artifacts += 1
            queuedFootprints[key]?.let { fp ->
                pixels += fp.pixels
                bytes += fp.bytes
            }
        }
        return Triple(artifacts, pixels, bytes)
    }

    private fun promoteEntry(key: K, entry: EvictedEntry<T>) {
        if (queued.putIfAbsent(key, entry.item) == null) {
            queuedFootprints[key] = Footprint(entry.evictedPixels, entry.evictedBytes)
        }
    }

    fun pollNextAdmitted(viewport: NativeViewportWindow, anchorOffset: Int): Pair<K, T>? {
        var bestKey: K? = null
        var bestItem: T? = null
        var bestDistance = Int.MAX_VALUE
        for ((key, item) in queued) {
            val range = rangeOf(item)
            if (!viewport.admits(range)) continue
            val distance = viewport.distanceTo(range, anchorOffset)
            if (bestKey == null || distance < bestDistance) {
                bestKey = key
                bestItem = item
                bestDistance = distance
                if (distance == 0) break
            }
        }
        val selectedKey = bestKey ?: return null
        val selectedItem = bestItem ?: return null
        queued.remove(selectedKey)
        queuedFootprints.remove(selectedKey)
        return selectedKey to selectedItem
    }
}

/**
 * Coalesces bursts of off-EDT completions into a single EDT flush callback so that
 * concurrent artifact arrivals and evictions share one folding/inlay batch.
 */
internal class NativeEdtDeliveryQueue<T : Any>(
    private val onFlush: (List<T>) -> Unit,
) {
    private val pending = ConcurrentLinkedQueue<T>()
    private val scheduled = AtomicBoolean(false)

    fun offer(item: T) {
        pending.add(item)
        scheduleFlush()
    }

    fun clear() {
        while (pending.poll() != null) {
            // Drain queued items without retaining stale callbacks.
        }
    }

    private fun scheduleFlush() {
        if (!scheduled.compareAndSet(false, true)) return
        var submitted = false
        try {
            ApplicationManager.getApplication().invokeLater { flush() }
            submitted = true
        } finally {
            if (!submitted) scheduled.set(false)
        }
    }

    private fun flush() {
        val batch = mutableListOf<T>()
        try {
            while (true) {
                val next = pending.poll() ?: break
                batch += next
            }
            if (batch.isNotEmpty()) {
                onFlush(batch)
            }
        } finally {
            scheduled.set(false)
            if (!pending.isEmpty()) {
                scheduleFlush()
            }
        }
    }
}

internal fun mergeBatchRuntimeFailure(
    current: RuntimeException?,
    next: RuntimeException?,
): RuntimeException? {
    if (next == null) return current
    if (current == null) return next
    if (current !== next) current.addSuppressed(next)
    return current
}

internal fun <T> collectBatchRuntimeFailures(
    items: Iterable<T>,
    action: (T) -> Unit,
): RuntimeException? {
    var failure: RuntimeException? = null
    for (item in items) {
        try {
            action(item)
        } catch (next: RuntimeException) {
            if (next.isNativePresentationControlFlow()) {
                failure?.let(next::addSuppressed)
                throw next
            }
            failure = mergeBatchRuntimeFailure(failure, next)
        }
    }
    return failure
}
