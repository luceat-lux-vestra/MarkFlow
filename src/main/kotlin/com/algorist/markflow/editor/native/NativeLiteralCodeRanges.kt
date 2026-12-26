package com.algorist.markflow.editor.native

/** Literal semantics are parser-owned even when ordinary presentation suppresses an IMAGE subtree. */
internal fun NativeProjectionPlan.literalCodeRanges(): List<ProjectionRange> = parserLiteralCodeRanges

internal fun List<NativeProjection>.literalProjectionRanges(): List<ProjectionRange> =
    asSequence()
        .filter { projection ->
            projection.kind == NativeProjectionKind.CODE_BLOCK ||
                projection.kind == NativeProjectionKind.CODE_FENCE ||
                projection.kind == NativeProjectionKind.INLINE_CODE
        }
        .map(NativeProjection::sourceRange)
        .distinct()
        .sortedBy(ProjectionRange::startOffset)
        .toList()

/**
 * Half-open interval union for planner-local exclusion lookups. Sorting/merging is done once;
 * arbitrary lookups are logarithmic and increasing-offset scans visit each interval at most
 * once. This is a structural complexity bound, not an editor-latency claim.
 */
internal class SourceRangeExclusions(input: List<ProjectionRange>) {
    val ranges: List<ProjectionRange> = buildList {
        for (range in input.sortedBy(ProjectionRange::startOffset)) {
            val previous = lastOrNull()
            if (previous == null || previous.endOffset < range.startOffset) {
                add(range)
            } else if (range.endOffset > previous.endOffset) {
                set(lastIndex, ProjectionRange(previous.startOffset, range.endOffset))
            }
        }
    }

    /** First union interval with end > offset, including the interval containing offset. */
    private fun firstEndingAfter(offset: Int): ProjectionRange? {
        var low = 0
        var high = ranges.size
        while (low < high) {
            val mid = low + (high - low) / 2
            if (ranges[mid].endOffset <= offset) low = mid + 1 else high = mid
        }
        return ranges.getOrNull(low)
    }

    fun covering(offset: Int): ProjectionRange? =
        firstEndingAfter(offset)?.takeIf { it.startOffset <= offset }

    fun intersects(range: ProjectionRange): Boolean = intersects(range.startOffset, range.endOffset)

    fun intersects(start: Int, end: Int): Boolean =
        start < end && firstEndingAfter(start)?.let { it.startOffset < end } == true

    fun cursor(): Cursor = Cursor(ranges)

    internal class Cursor(private val ranges: List<ProjectionRange>) {
        private var next = 0
        private var previousOffset = -1

        fun covering(offset: Int): ProjectionRange? {
            require(offset >= previousOffset) { "exclusion cursor must move monotonically" }
            previousOffset = offset
            while (next < ranges.size && ranges[next].endOffset <= offset) next += 1
            return ranges.getOrNull(next)?.takeIf { it.startOffset <= offset }
        }
    }
}
