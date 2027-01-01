package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorFontType
import kotlin.math.max

/**
 * Shared live-editor authority for native presentation spacing and available width.
 *
 * This policy deliberately stores no derived pixel values. Every query reads the current editor
 * font, tab settings and layout so font/theme/DPI/viewport changes cannot leave stale geometry.
 * Renderer-specific intrinsic content measurement stays with the renderer and is evaluated only
 * when neither the viewport nor the component has a measured width.
 */
internal class NativePresentationLayoutPolicy(
    private val editor: Editor,
    private val layoutFont: () -> java.awt.Font = { editor.contentComponent.font },
) {
    fun typographicGutter(): Int {
        val metrics = editor.contentComponent.getFontMetrics(layoutFont())
        val spaceWidth = max(1, metrics.charWidth(' '))
        return max(spaceWidth, metrics.height / 2)
    }

    fun indentPixels(depth: Int): Int {
        require(depth >= 0)
        val metrics = editor.contentComponent.getFontMetrics(editor.contentComponent.font)
        val spaceWidth = max(1, metrics.charWidth(' '))
        val tabColumns = editor.settings.getTabSize(editor.project).coerceAtLeast(1)
        val tabWidth = spaceWidth * tabColumns
        return depth * (tabWidth + typographicGutter())
    }

    fun compactInset(): Int = max(1, typographicGutter() / 2)

    fun thinStroke(): Int {
        val metrics = editor.contentComponent.getFontMetrics(editor.contentComponent.font)
        return max(1, metrics.charWidth(' ') / 2)
    }

    fun cornerArc(): Int = typographicGutter()

    fun blockViewportInset(): Int = typographicGutter()

    fun blockContentWidth(intrinsicWidth: () -> Int): Int =
        availableContentWidth(blockViewportInset(), intrinsicWidth)

    fun errorBannerChrome(): NativeErrorBannerChrome {
        val metrics = editor.contentComponent.getFontMetrics(layoutFont())
        val gutter = typographicGutter()
        val compact = compactInset()
        return NativeErrorBannerChrome(
            viewportInset = blockViewportInset(),
            horizontalPadding = gutter,
            height = max(editor.lineHeight, metrics.height) + compact * 2,
        )
    }

    fun codeBlockChrome(): NativeCodeBlockChrome {
        val gutter = typographicGutter()
        return NativeCodeBlockChrome(
            outerMargin = compactInset(),
            horizontalPadding = gutter,
            verticalPadding = gutter,
            headerGap = compactInset(),
            arc = cornerArc(),
        )
    }

    fun tableChrome(): NativeTableChrome {
        val component = editor.contentComponent
        val normal = component.getFontMetrics(component.font)
        val bold = component.getFontMetrics(component.font.deriveFont(java.awt.Font.BOLD))
        val gutter = typographicGutter()
        val compact = compactInset()
        val referenceGlyphWidth = max(1, max(normal.charWidth('0'), bold.charWidth('0')))
        return NativeTableChrome(
            viewportInset = gutter,
            cellPadding = gutter,
            baselineInset = compact,
            rowHeight = max(editor.lineHeight, max(normal.height, bold.height)) + compact * 2,
            // Single-line cell readability policy: 8 to 40 reference glyphs plus padding.
            // These are typographic content bounds, not device pixels or resource ceilings.
            minimumColumnWidth = referenceGlyphWidth * 8 + gutter * 2,
            maximumColumnWidth = referenceGlyphWidth * 40 + gutter * 2,
        )
    }

    fun availableContentWidth(
        horizontalInset: Int,
        intrinsicWidth: () -> Int,
    ): Int {
        require(horizontalInset >= 0)
        val viewportWidth = editor.scrollingModel.visibleArea.width
        val componentWidth = editor.contentComponent.width
        return resolveNativePresentationWidth(
            viewportWidth = viewportWidth,
            componentWidth = componentWidth,
            horizontalInset = horizontalInset,
            intrinsicWidth = intrinsicWidth,
        )
    }
}

internal fun editorSchemeLayoutPolicy(editor: Editor): NativePresentationLayoutPolicy =
    NativePresentationLayoutPolicy(editor) { editor.colorsScheme.getFont(EditorFontType.PLAIN) }

/** Shared error banner chrome derived from live editor metrics. */
internal data class NativeErrorBannerChrome(
    val viewportInset: Int,
    val horizontalPadding: Int,
    val height: Int,
) {
    fun intrinsicWidth(textWidth: Int): Int = max(1, textWidth) + horizontalPadding * 2
}

/** Shared code chrome; width includes the painted outer margin and inner text padding. */
internal data class NativeCodeBlockChrome(
    val outerMargin: Int,
    val horizontalPadding: Int,
    val verticalPadding: Int,
    val headerGap: Int,
    val arc: Int,
) {
    fun backgroundWidth(inlayWidth: Int): Int =
        max(1, inlayWidth - outerMargin * 2)

    fun textWidth(inlayWidth: Int): Int =
        max(1, backgroundWidth(inlayWidth) - horizontalPadding * 2)

    fun intrinsicWidth(contentWidth: Int): Int =
        max(1, contentWidth) + (outerMargin + horizontalPadding) * 2
}

/** Live table chrome. Grid rectangles share a one-pixel inclusive outer edge. */
internal data class NativeTableChrome(
    val viewportInset: Int,
    val cellPadding: Int,
    val baselineInset: Int,
    val rowHeight: Int,
    val minimumColumnWidth: Int,
    val maximumColumnWidth: Int,
) {
    fun contentWidth(columnWidth: Int): Int = max(1, columnWidth - cellPadding * 2)

    fun gridWidth(columnWidths: List<Int>): Int = columnWidths.sum() + 1

    fun gridHeight(rowCount: Int): Int = rowHeight * max(1, rowCount) + 1

    fun fitColumns(preferredWidths: List<Int>, availableGridWidth: Int): List<Int> =
        fitNativeTableColumns(preferredWidths, minimumColumnWidth, max(1, availableGridWidth - 1))
}

/**
 * Shrink only the flexible space above the readability floor. If the viewport cannot hold
 * all floors, the grid deliberately overflows horizontally; its inlay reports that full width.
 * Monotonic highest-averages (D'Hondt) integer allocation distributes rounding without exceeding
 * the available budget or shrinking any column as the viewport widens.
 */
internal fun fitNativeTableColumns(
    preferredWidths: List<Int>,
    minimumColumnWidth: Int,
    availableWidth: Int,
): List<Int> {
    require(minimumColumnWidth > 0 && availableWidth > 0)
    require(preferredWidths.all { it >= minimumColumnWidth })
    val total = preferredWidths.sumOf { it.toLong() }
    if (total <= availableWidth) return preferredWidths
    val floorTotal = minimumColumnWidth.toLong() * preferredWidths.size
    if (floorTotal >= availableWidth) return List(preferredWidths.size) { minimumColumnWidth }
    val demands = LongArray(preferredWidths.size) { index ->
        preferredWidths[index].toLong() - minimumColumnWidth
    }
    val flexible = total - floorTotal
    val budget = availableWidth - floorTotal
    val allocated = LongArray(demands.size) { index -> demands[index] * budget / flexible }
    var remaining = budget - allocated.sum()
    while (remaining > 0L) {
        var bestIndex = -1
        for (index in demands.indices) {
            val demand = demands[index]
            val current = allocated[index]
            if (current >= demand) continue
            if (
                bestIndex == -1 ||
                demand * (allocated[bestIndex] + 1L) > demands[bestIndex] * (current + 1L)
            ) {
                bestIndex = index
            }
        }
        if (bestIndex == -1) break
        allocated[bestIndex]++
        remaining--
    }
    return List(preferredWidths.size) { index -> minimumColumnWidth + allocated[index].toInt() }
}

internal fun resolveNativePresentationWidth(
    viewportWidth: Int,
    componentWidth: Int,
    horizontalInset: Int,
    intrinsicWidth: () -> Int,
): Int {
    require(horizontalInset >= 0)
    val measuredWidth = when {
        viewportWidth > 0 -> viewportWidth
        componentWidth > 0 -> componentWidth
        else -> 0
    }
    return if (measuredWidth > 0) {
        max(1, measuredWidth - horizontalInset * 2)
    } else {
        max(1, intrinsicWidth())
    }
}
