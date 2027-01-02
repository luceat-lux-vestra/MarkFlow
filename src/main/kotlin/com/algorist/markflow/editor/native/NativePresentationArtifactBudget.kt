package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import java.awt.Point
import java.awt.image.BufferedImage
import java.util.LinkedHashMap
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

    private class Entry(
        val pixels: Long,
        val bytes: Long,
        val sourceRange: ProjectionRange,
        val onEvict: () -> Unit,
    )

    // Access-ordered so iteration visits least-recently-used entries first.
    private val entries = LinkedHashMap<EntryKey, Entry>(16, 0.75f, true)
    private var livePixels = 0L
    private var liveBytes = 0L
    private var totalEvictions = 0L

    fun viewportWindow(editor: Editor): NativeViewportWindow =
        viewportWindowProvider?.invoke() ?: NativeViewportWindow.fromEditor(editor)

    fun record(
        owner: NativeArtifactOwner,
        key: Any,
        image: BufferedImage,
        sourceRange: ProjectionRange,
        currentViewport: NativeViewportWindow,
        onEvict: () -> Unit,
    ) {
        val entryKey = EntryKey(owner, key)
        val pixels = image.width.toLong() * image.height.toLong()
        val bytes = pixels * BYTES_PER_PIXEL_RGBA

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
            val victimKey = selectVictimKey(excludeKey = entryKey, currentViewport = currentViewport) ?: break
            val victim = entries.remove(victimKey) ?: break
            livePixels = max(0L, livePixels - victim.pixels)
            liveBytes = max(0L, liveBytes - victim.bytes)
            totalEvictions += 1L
            evictionCallbacks += victim.onEvict
        }
        if (evictionCallbacks.isNotEmpty()) {
            completeNativePresentationCleanup(evictionCallbacks) { callback -> callback() }
        }
    }

    fun touch(owner: NativeArtifactOwner, key: Any) {
        entries[EntryKey(owner, key)]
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

    private fun selectVictimKey(excludeKey: EntryKey, currentViewport: NativeViewportWindow): EntryKey? {
        var fallbackKey: EntryKey? = null
        for ((candidateKey, candidate) in entries) {
            if (candidateKey == excludeKey) continue
            if (!currentViewport.admits(candidate.sourceRange)) {
                return candidateKey
            }
            if (fallbackKey == null) {
                fallbackKey = candidateKey
            }
        }
        return fallbackKey
    }

    companion object {
        const val BYTES_PER_PIXEL_RGBA = 4L
        const val DEFAULT_MAX_TOTAL_ARTIFACTS = 96
        const val DEFAULT_MAX_TOTAL_PIXELS = 16L * 1024L * 1024L
        const val DEFAULT_MAX_TOTAL_BYTES = 64L * 1024L * 1024L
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
    private val queued = LinkedHashMap<K, T>()
    private val evicted = LinkedHashMap<K, T>()

    fun clear() {
        queued.clear()
        evicted.clear()
    }

    fun enqueue(key: K, item: T) {
        evicted.remove(key)
        queued[key] = item
    }

    fun remove(key: K) {
        queued.remove(key)
        evicted.remove(key)
    }

    fun removeIf(predicate: (K, T) -> Boolean) {
        queued.entries.removeIf { (key, item) -> predicate(key, item) }
        evicted.entries.removeIf { (key, item) -> predicate(key, item) }
    }

    fun recordEvicted(key: K, item: T) {
        if (key !in queued) {
            evicted[key] = item
        }
    }

    fun promoteEvictedInViewport(viewport: NativeViewportWindow) {
        if (viewport.unbounded || evicted.isEmpty()) return
        val iterator = evicted.entries.iterator()
        while (iterator.hasNext()) {
            val (key, item) = iterator.next()
            if (viewport.admits(rangeOf(item))) {
                queued.putIfAbsent(key, item)
                iterator.remove()
            }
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
        return selectedKey to selectedItem
    }
}
