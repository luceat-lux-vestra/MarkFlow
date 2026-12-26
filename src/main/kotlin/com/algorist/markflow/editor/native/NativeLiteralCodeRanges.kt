package com.algorist.markflow.editor.native

/**
 * One parser-backed literal-code boundary for the non-code derived and resource scanners.
 * Indented code, ordinary fenced code and inline code are literal source, not a second Markdown
 * document. Dedicated Mermaid recognition may separately consume parser-proven Mermaid fences.
 */
internal fun NativeProjectionPlan.literalCodeRanges(): List<ProjectionRange> =
    projections.asSequence()
        .filter { projection ->
            projection.kind == NativeProjectionKind.CODE_BLOCK ||
                projection.kind == NativeProjectionKind.CODE_FENCE ||
                projection.kind == NativeProjectionKind.INLINE_CODE
        }
        .map(NativeProjection::sourceRange)
        .distinct()
        .sortedBy(ProjectionRange::startOffset)
        .toList()

internal fun List<ProjectionRange>.intersectsSourceRange(range: ProjectionRange): Boolean =
    any { excluded -> excluded.intersects(range.startOffset, range.endOffset) }
