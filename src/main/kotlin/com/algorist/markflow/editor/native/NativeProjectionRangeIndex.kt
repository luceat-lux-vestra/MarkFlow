package com.algorist.markflow.editor.native

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor

/**
 * Shared O(N log N) interval-indexing primitives for native Markdown sub-planners (#739 P0-1).
 *
 * These helpers preserve exact containment, boundary, ordering, and duplicate-range semantics of
 * the original nested-loop scans without allocating per-query whole-document copies.
 */
private class IndexedProjection(
    val index: Int,
    val range: ProjectionRange,
)

internal fun filterTopLevelProjections(
    items: List<NativeProjection>,
    strictOnly: Boolean,
): List<NativeProjection> {
    if (items.size <= 1) return items
    val sorted = items.mapIndexed { idx, item -> IndexedProjection(idx, item.sourceRange) }
        .sortedWith(
            compareBy<IndexedProjection> { it.range.startOffset }
                .thenByDescending { it.range.endOffset }
        )
    val kept = if (strictOnly) {
        markStrictTopLevel(items.size, sorted)
    } else {
        markNonStrictTopLevel(items.size, sorted)
    }
    return buildList(items.size) {
        for (i in items.indices) {
            if (kept[i]) add(items[i])
        }
    }
}

private fun markStrictTopLevel(
    size: Int,
    sorted: List<IndexedProjection>,
): BooleanArray {
    val kept = BooleanArray(size)
    var maxEndStrictBefore = Int.MIN_VALUE
    var currentStart = Int.MIN_VALUE
    var maxEndAtCurrentStart = Int.MIN_VALUE
    for (entry in sorted) {
        val range = entry.range
        if (range.startOffset != currentStart) {
            if (maxEndAtCurrentStart > maxEndStrictBefore) {
                maxEndStrictBefore = maxEndAtCurrentStart
            }
            currentStart = range.startOffset
            maxEndAtCurrentStart = range.endOffset
        }
        if (range.endOffset > maxEndStrictBefore && range.endOffset >= maxEndAtCurrentStart) {
            kept[entry.index] = true
        }
    }
    return kept
}

private fun markNonStrictTopLevel(
    size: Int,
    sorted: List<IndexedProjection>,
): BooleanArray {
    val kept = BooleanArray(size)
    var maxEnd = Int.MIN_VALUE
    for (pos in sorted.indices) {
        val entry = sorted[pos]
        val range = entry.range
        // Equal ranges are adjacent under (start ASC, end DESC): the first duplicate is skipped
        // by dupWithNext and advances maxEnd, so every subsequent duplicate fails end > maxEnd.
        val dupWithNext = pos + 1 < sorted.size && sorted[pos + 1].range == range
        if (range.endOffset > maxEnd && !dupWithNext) {
            kept[entry.index] = true
        }
        if (range.endOffset > maxEnd) maxEnd = range.endOffset
    }
    return kept
}

/**
 * Sorted interval index backed by min-end and max-end segment trees over intervals ordered by
 * (startOffset ASC, endOffset ASC). Queries prune subtrees whose end bounds cannot satisfy the
 * containment or intersection constraint, running in O(log N + k log N) where k is the number
 * of matching intervals (O(log N) when k = 0).
 */
internal class SortedRangeIndex<T>(
    items: List<T>,
    rangeOf: (T) -> ProjectionRange,
) {
    private val sortedItems: List<T>
    private val starts: IntArray
    private val cap: Int
    private val minEndTree: IntArray
    private val maxEndTree: IntArray

    init {
        if (items.isEmpty()) {
            sortedItems = emptyList()
            starts = IntArray(0)
            cap = 0
            minEndTree = IntArray(0)
            maxEndTree = IntArray(0)
        } else {
            sortedItems = items.sortedWith(
                compareBy<T> { rangeOf(it).startOffset }
                    .thenBy { rangeOf(it).endOffset }
            )
            starts = IntArray(sortedItems.size)
            cap = nextPowerOfTwo(sortedItems.size)
            minEndTree = IntArray(cap * 2) { Int.MAX_VALUE }
            maxEndTree = IntArray(cap * 2) { Int.MIN_VALUE }
            for (i in sortedItems.indices) {
                val range = rangeOf(sortedItems[i])
                starts[i] = range.startOffset
                minEndTree[cap + i] = range.endOffset
                maxEndTree[cap + i] = range.endOffset
            }
            for (node in cap - 1 downTo 1) {
                val left = node shl 1
                val right = left or 1
                minEndTree[node] = minOf(minEndTree[left], minEndTree[right])
                maxEndTree[node] = maxOf(maxEndTree[left], maxEndTree[right])
            }
        }
    }

    fun containedIn(container: ProjectionRange): List<T> {
        if (sortedItems.isEmpty()) return emptyList()
        val lo = lowerBound(starts, container.startOffset)
        val hi = lowerBound(starts, container.endOffset)
        if (lo >= hi) return emptyList()
        return collectContained(1, 0, cap, lo, hi, container.endOffset, null) ?: emptyList()
    }

    fun anyContainedIn(
        container: ProjectionRange,
        predicate: (T) -> Boolean = { true },
    ): Boolean {
        if (sortedItems.isEmpty()) return false
        val lo = lowerBound(starts, container.startOffset)
        val hi = lowerBound(starts, container.endOffset)
        if (lo >= hi) return false
        return existsContained(1, 0, cap, lo, hi, container.endOffset, predicate)
    }

    fun intersecting(query: ProjectionRange): List<T> {
        if (sortedItems.isEmpty()) return emptyList()
        val hi = lowerBound(starts, query.endOffset)
        if (hi == 0) return emptyList()
        return collectIntersecting(1, 0, cap, hi, query.startOffset, null) ?: emptyList()
    }

    /** Boundary-inclusive query: all indexed ranges satisfying `startOffset <= offset <= endOffset`. */
    fun touching(offset: Int): List<T> {
        if (sortedItems.isEmpty()) return emptyList()
        val hi = upperBound(starts, offset)
        if (hi == 0) return emptyList()
        return collectTouching(1, 0, cap, hi, offset, null) ?: emptyList()
    }

    companion object {
        fun <T> empty(): SortedRangeIndex<T> = SortedRangeIndex(emptyList()) { error("empty index") }
    }

    private fun collectContained(
        node: Int,
        left: Int,
        right: Int,
        qLo: Int,
        qHi: Int,
        maxEnd: Int,
        acc: MutableList<T>?,
    ): MutableList<T>? {
        if (right <= qLo || left >= qHi || minEndTree[node] > maxEnd) return acc
        if (node >= cap) {
            val list = acc ?: mutableListOf()
            list.add(sortedItems[node - cap])
            return list
        }
        val mid = (left + right) ushr 1
        val afterLeft = collectContained(node shl 1, left, mid, qLo, qHi, maxEnd, acc)
        return collectContained((node shl 1) or 1, mid, right, qLo, qHi, maxEnd, afterLeft)
    }

    private fun existsContained(
        node: Int,
        left: Int,
        right: Int,
        qLo: Int,
        qHi: Int,
        maxEnd: Int,
        predicate: (T) -> Boolean,
    ): Boolean {
        if (right <= qLo || left >= qHi || minEndTree[node] > maxEnd) return false
        if (node >= cap) return predicate(sortedItems[node - cap])
        val mid = (left + right) ushr 1
        return existsContained(node shl 1, left, mid, qLo, qHi, maxEnd, predicate) ||
            existsContained((node shl 1) or 1, mid, right, qLo, qHi, maxEnd, predicate)
    }

    private fun collectIntersecting(
        node: Int,
        left: Int,
        right: Int,
        qHi: Int,
        minEndExclusive: Int,
        acc: MutableList<T>?,
    ): MutableList<T>? {
        if (left >= qHi || maxEndTree[node] <= minEndExclusive) return acc
        if (node >= cap) {
            val list = acc ?: mutableListOf()
            list.add(sortedItems[node - cap])
            return list
        }
        val mid = (left + right) ushr 1
        val afterLeft = collectIntersecting(node shl 1, left, mid, qHi, minEndExclusive, acc)
        return collectIntersecting((node shl 1) or 1, mid, right, qHi, minEndExclusive, afterLeft)
    }

    private fun collectTouching(
        node: Int,
        left: Int,
        right: Int,
        qHi: Int,
        minEndInclusive: Int,
        acc: MutableList<T>?,
    ): MutableList<T>? {
        if (left >= qHi || maxEndTree[node] < minEndInclusive) return acc
        if (node >= cap) {
            val list = acc ?: mutableListOf()
            list.add(sortedItems[node - cap])
            return list
        }
        val mid = (left + right) ushr 1
        val afterLeft = collectTouching(node shl 1, left, mid, qHi, minEndInclusive, acc)
        return collectTouching((node shl 1) or 1, mid, right, qHi, minEndInclusive, afterLeft)
    }
}

/**
 * Immutable snapshot of all carets and selections in an editor, captured in a single read action
 * per activity refresh (#739 P0-3).
 */
internal class CaretActivitySnapshot private constructor(
    private val caretOffsets: IntArray,
    private val selectionStarts: IntArray,
    private val selectionEnds: IntArray,
    private val minOffset: Int,
    private val maxOffset: Int,
) {
    fun isActive(range: ProjectionRange): Boolean {
        if (range.endOffset < minOffset || range.startOffset > maxOffset) return false
        for (offset in caretOffsets) {
            if (range.touches(offset)) return true
        }
        for (i in selectionStarts.indices) {
            if (range.intersects(selectionStarts[i], selectionEnds[i])) return true
        }
        return false
    }

    fun <T> queryActive(index: SortedRangeIndex<T>, inclusiveEnd: Boolean = true): List<T> {
        if (caretOffsets.isEmpty() && selectionStarts.isEmpty()) return emptyList()
        if (caretOffsets.size == 1 && selectionStarts.isEmpty()) {
            val offset = caretOffsets[0]
            return if (inclusiveEnd) {
                index.touching(offset)
            } else {
                index.intersecting(ProjectionRange(offset, offset + 1))
            }
        }
        val result = LinkedHashSet<T>()
        for (offset in caretOffsets) {
            val hits = if (inclusiveEnd) {
                index.touching(offset)
            } else {
                index.intersecting(ProjectionRange(offset, offset + 1))
            }
            hits.forEach { result.add(it) }
        }
        for (i in selectionStarts.indices) {
            index.intersecting(ProjectionRange(selectionStarts[i], selectionEnds[i])).forEach { result.add(it) }
        }
        return if (result.isEmpty()) emptyList() else result.toList()
    }

    companion object {
        fun capture(editor: Editor): CaretActivitySnapshot =
            ReadAction.computeBlocking<CaretActivitySnapshot, RuntimeException> {
                val carets = editor.caretModel.allCarets
                val offsets = IntArray(carets.size)
                var min = Int.MAX_VALUE
                var max = Int.MIN_VALUE
                var selectionCount = 0
                for (i in carets.indices) {
                    val caret = carets[i]
                    val offset = caret.offset
                    offsets[i] = offset
                    if (offset < min) min = offset
                    if (offset > max) max = offset
                    if (caret.hasSelection()) {
                        selectionCount += 1
                    }
                }
                val selStarts = IntArray(selectionCount)
                val selEnds = IntArray(selectionCount)
                var s = 0
                for (i in carets.indices) {
                    val caret = carets[i]
                    if (caret.hasSelection()) {
                        val start = caret.selectionStart
                        val end = caret.selectionEnd
                        if (end > start) {
                            selStarts[s] = start
                            selEnds[s] = end
                            if (start < min) min = start
                            if (end > max) max = end
                            s += 1
                        }
                    }
                }
                val finalStarts = if (s == selectionCount) selStarts else selStarts.copyOf(s)
                val finalEnds = if (s == selectionCount) selEnds else selEnds.copyOf(s)
                CaretActivitySnapshot(offsets, finalStarts, finalEnds, min, max)
            }
    }
}

/**
 * Per-controller range-local caret activity tracker (#739 P0-3).
 *
 * Indexes model ranges once per `applyPlan` and computes only newly activated/deactivated keys on
 * subsequent caret moves, avoiding O(M) scans and unnecessary `presentationBatch.run` calls.
 */
internal class NativeRangeActivityTracker<K : Any, M : Any>(
    private val keyOf: (M) -> K,
    private val rangeOf: (M) -> ProjectionRange,
    private val inclusiveEnd: Boolean = true,
) {
    sealed interface Delta<out K : Any, out M : Any> {
        data object DisableRich : Delta<Nothing, Nothing>
        data class FullEnable<K : Any>(val activeKeys: Set<K>) : Delta<K, Nothing>
        data class Incremental<K : Any, M : Any>(
            val toActivate: List<K>,
            val toDeactivate: List<M>,
        ) : Delta<K, M>
    }

    private class PendingDelta<K : Any, M : Any>(
        val delta: Delta<K, M>,
        private val nextRichEnabled: Boolean,
        private val nextActiveKeys: LinkedHashSet<K>,
        private val commitFn: (Boolean, LinkedHashSet<K>) -> Unit,
    ) {
        fun commit() = commitFn(nextRichEnabled, nextActiveKeys)
    }

    private var index: SortedRangeIndex<M> = SortedRangeIndex.empty()
    private val modelsByKey = LinkedHashMap<K, M>()
    private var activeKeys = LinkedHashSet<K>()
    private var lastRichEnabled = false

    fun modelFor(key: K): M? = modelsByKey[key]

    fun reset(
        models: List<M>,
        caretActivity: CaretActivitySnapshot,
        richEnabled: Boolean,
    ): Set<K> {
        modelsByKey.clear()
        for (model in models) {
            modelsByKey[keyOf(model)] = model
        }
        index = if (models.isEmpty()) SortedRangeIndex.empty() else SortedRangeIndex(models, rangeOf)
        lastRichEnabled = richEnabled
        activeKeys = if (richEnabled) {
            caretActivity.queryActive(index, inclusiveEnd).mapTo(LinkedHashSet(), keyOf)
        } else {
            LinkedHashSet()
        }
        return activeKeys
    }

    fun clear() {
        index = SortedRangeIndex.empty()
        modelsByKey.clear()
        activeKeys.clear()
        lastRichEnabled = false
    }

    fun markRevealed(key: K) {
        if (key in modelsByKey) {
            activeKeys.add(key)
        }
    }

    fun computeDelta(
        caretActivity: CaretActivitySnapshot,
        richEnabled: Boolean,
        hasOwned: Boolean = false,
    ): Delta<K, M>? {
        val pending = planDelta(caretActivity, richEnabled, hasOwned) ?: return null
        pending.commit()
        return pending.delta
    }

    /**
     * Runs the minimal delta inside [batch] and commits the updated active-key baseline ONLY after
     * [batch.run] returns normally, so a thrown mutation failure retries cleanly on the next pass.
     */
    fun reconcile(
        batch: NativePresentationBatch,
        caretActivity: CaretActivitySnapshot,
        richEnabled: Boolean,
        hasOwned: Boolean = false,
        batchOwner: Any? = null,
        onDisableRich: () -> Unit,
        onFullEnable: (Set<K>) -> Unit,
        onIncremental: (List<K>, List<M>) -> Unit,
    ): Boolean {
        val pending = planDelta(caretActivity, richEnabled, hasOwned) ?: return false
        batch.run(batchOwner) {
            when (val delta = pending.delta) {
                Delta.DisableRich -> onDisableRich()
                is Delta.FullEnable -> onFullEnable(delta.activeKeys)
                is Delta.Incremental -> onIncremental(delta.toActivate, delta.toDeactivate)
            }
        }
        pending.commit()
        return true
    }

    private fun planDelta(
        caretActivity: CaretActivitySnapshot,
        richEnabled: Boolean,
        hasOwned: Boolean,
    ): PendingDelta<K, M>? {
        val commitFn: (Boolean, LinkedHashSet<K>) -> Unit = { rich, keys ->
            lastRichEnabled = rich
            activeKeys = keys
        }
        if (!richEnabled) {
            val wasRich = lastRichEnabled
            if (!wasRich && !hasOwned) {
                lastRichEnabled = false
                activeKeys.clear()
                return null
            }
            return PendingDelta(Delta.DisableRich, false, LinkedHashSet(), commitFn)
        }
        val nextActive = caretActivity.queryActive(index, inclusiveEnd).mapTo(LinkedHashSet(), keyOf)
        if (!lastRichEnabled) {
            return PendingDelta(Delta.FullEnable(nextActive), true, nextActive, commitFn)
        }
        val toActivate = mutableListOf<K>()
        for (key in nextActive) {
            if (key !in activeKeys) toActivate.add(key)
        }
        val toDeactivate = mutableListOf<M>()
        for (key in activeKeys) {
            if (key !in nextActive) modelsByKey[key]?.let(toDeactivate::add)
        }
        if (toActivate.isEmpty() && toDeactivate.isEmpty()) return null
        return PendingDelta(Delta.Incremental(toActivate, toDeactivate), true, nextActive, commitFn)
    }
}

/**
 * O(log R) containment test against a fixed set of intervals.
 * Reduces input intervals to strictly increasing maximal (non-contained) ranges.
 */
internal class ContainedRangeFilter(ranges: List<ProjectionRange>) {
    private val starts: IntArray
    private val ends: IntArray

    init {
        if (ranges.isEmpty()) {
            starts = IntArray(0)
            ends = IntArray(0)
        } else {
            val sorted = ranges.sortedWith(
                compareBy<ProjectionRange> { it.startOffset }
                    .thenByDescending { it.endOffset }
            )
            val keptStarts = IntArray(sorted.size)
            val keptEnds = IntArray(sorted.size)
            var count = 0
            var maxEnd = -1
            for (range in sorted) {
                if (range.endOffset > maxEnd) {
                    keptStarts[count] = range.startOffset
                    keptEnds[count] = range.endOffset
                    count++
                    maxEnd = range.endOffset
                }
            }
            starts = keptStarts.copyOf(count)
            ends = keptEnds.copyOf(count)
        }
    }

    fun contains(query: ProjectionRange): Boolean {
        if (starts.isEmpty()) return false
        val idx = lastLessOrEqual(starts, query.startOffset)
        return idx >= 0 && ends[idx] >= query.endOffset
    }
}

private inline fun binarySearchFirst(size: Int, predicate: (Int) -> Boolean): Int {
    var lo = 0
    var hi = size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (predicate(mid)) hi = mid else lo = mid + 1
    }
    return lo
}

private fun nextPowerOfTwo(n: Int): Int {
    var p = 1
    while (p < n) p = p shl 1
    return p
}

private fun lowerBound(array: IntArray, target: Int): Int =
    binarySearchFirst(array.size) { array[it] >= target }

private fun upperBound(array: IntArray, target: Int): Int =
    binarySearchFirst(array.size) { array[it] > target }

private fun lastLessOrEqual(array: IntArray, target: Int): Int =
    upperBound(array, target) - 1
