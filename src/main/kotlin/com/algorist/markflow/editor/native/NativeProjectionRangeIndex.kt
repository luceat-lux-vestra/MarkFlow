package com.algorist.markflow.editor.native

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

private fun nextPowerOfTwo(n: Int): Int {
    var p = 1
    while (p < n) p = p shl 1
    return p
}

private fun lowerBound(array: IntArray, target: Int): Int {
    var lo = 0
    var hi = array.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (array[mid] < target) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun lastLessOrEqual(array: IntArray, target: Int): Int {
    var lo = 0
    var hi = array.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (array[mid] <= target) lo = mid + 1 else hi = mid
    }
    return lo - 1
}
