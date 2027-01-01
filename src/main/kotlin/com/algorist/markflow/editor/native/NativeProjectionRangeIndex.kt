package com.algorist.markflow.editor.native

/**
 * Shared O(N log N) interval-indexing primitives for native Markdown sub-planners (#739 P0-1).
 *
 * These helpers preserve exact containment, boundary, ordering, and duplicate-range semantics of
 * the original nested-loop scans without allocating per-query whole-document copies.
 */
internal fun filterTopLevelProjections(
    items: List<NativeProjection>,
    strictOnly: Boolean,
): List<NativeProjection> {
    if (items.size <= 1) return items
    val sortedIndices = Array(items.size) { it }
    sortedIndices.sortWith(
        compareBy<Int> { items[it].sourceRange.startOffset }
            .thenByDescending { items[it].sourceRange.endOffset }
    )
    val kept = BooleanArray(items.size)
    if (strictOnly) {
        var maxEndStrictBefore = -1
        var currentStart = Int.MIN_VALUE
        var maxEndAtCurrentStart = -1
        for (idx in sortedIndices) {
            val range = items[idx].sourceRange
            if (range.startOffset != currentStart) {
                if (maxEndAtCurrentStart > maxEndStrictBefore) {
                    maxEndStrictBefore = maxEndAtCurrentStart
                }
                currentStart = range.startOffset
                maxEndAtCurrentStart = range.endOffset
            }
            if (range.endOffset > maxEndStrictBefore && range.endOffset >= maxEndAtCurrentStart) {
                kept[idx] = true
            }
        }
    } else {
        var maxEnd = -1
        for (pos in sortedIndices.indices) {
            val idx = sortedIndices[pos]
            val range = items[idx].sourceRange
            val dupWithNext = pos + 1 < sortedIndices.size &&
                items[sortedIndices[pos + 1]].sourceRange.let { next ->
                    next.startOffset == range.startOffset && next.endOffset == range.endOffset
                }
            if (range.endOffset > maxEnd && !dupWithNext) {
                kept[idx] = true
            }
            if (range.endOffset > maxEnd) maxEnd = range.endOffset
        }
    }
    return buildList(items.size) {
        for (i in items.indices) {
            if (kept[i]) add(items[i])
        }
    }
}

/**
 * Sorted interval index supporting O(log N + k) containment and intersection queries.
 * Items are ordered by (startOffset ASC, endOffset ASC).
 */
internal class SortedRangeIndex<T>(
    items: List<T>,
    rangeOf: (T) -> ProjectionRange,
) {
    private val sortedItems: List<T>
    private val starts: IntArray
    private val ends: IntArray
    private val prefixMaxEnds: IntArray

    init {
        if (items.isEmpty()) {
            sortedItems = emptyList()
            starts = IntArray(0)
            ends = IntArray(0)
            prefixMaxEnds = IntArray(0)
        } else {
            sortedItems = items.sortedWith(
                compareBy<T> { rangeOf(it).startOffset }
                    .thenBy { rangeOf(it).endOffset }
            )
            starts = IntArray(sortedItems.size)
            ends = IntArray(sortedItems.size)
            prefixMaxEnds = IntArray(sortedItems.size)
            var maxEnd = -1
            for (i in sortedItems.indices) {
                val range = rangeOf(sortedItems[i])
                starts[i] = range.startOffset
                ends[i] = range.endOffset
                if (range.endOffset > maxEnd) maxEnd = range.endOffset
                prefixMaxEnds[i] = maxEnd
            }
        }
    }

    fun containedIn(container: ProjectionRange): List<T> {
        if (sortedItems.isEmpty()) return emptyList()
        val first = lowerBound(starts, container.startOffset)
        var result: MutableList<T>? = null
        var i = first
        while (i < sortedItems.size && starts[i] < container.endOffset) {
            if (ends[i] <= container.endOffset) {
                if (result == null) result = mutableListOf()
                result.add(sortedItems[i])
            }
            i++
        }
        return result ?: emptyList()
    }

    fun anyContainedIn(
        container: ProjectionRange,
        predicate: (T) -> Boolean = { true },
    ): Boolean {
        if (sortedItems.isEmpty()) return false
        var i = lowerBound(starts, container.startOffset)
        while (i < sortedItems.size && starts[i] < container.endOffset) {
            if (ends[i] <= container.endOffset && predicate(sortedItems[i])) {
                return true
            }
            i++
        }
        return false
    }

    fun intersecting(query: ProjectionRange): List<T> {
        if (sortedItems.isEmpty()) return emptyList()
        val first = firstGreaterThan(prefixMaxEnds, query.startOffset)
        var result: MutableList<T>? = null
        var i = first
        while (i < sortedItems.size && starts[i] < query.endOffset) {
            if (ends[i] > query.startOffset) {
                if (result == null) result = mutableListOf()
                result.add(sortedItems[i])
            }
            i++
        }
        return result ?: emptyList()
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

private fun lowerBound(array: IntArray, target: Int): Int {
    var lo = 0
    var hi = array.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (array[mid] < target) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun firstGreaterThan(array: IntArray, target: Int): Int {
    var lo = 0
    var hi = array.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (array[mid] <= target) lo = mid + 1 else hi = mid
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
