package com.algorist.markflow.editor.native

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class NativeVisualBlockQuoteBackgroundEvidenceTest : BasePlatformTestCase() {
    fun testRequiresSeparateExactQuoteBodyAndTrailingLineBreak() {
        val source = "anchor\n\n> quote\n\nnext\n"
        val start = source.indexOf('>')
        val end = source.indexOf('\n', start)
        val quote = ProjectionRange(start, end)
        val lineBreak = ProjectionRange(end, end + 1)
        fun ready(ranges: List<ProjectionRange>): Int =
            visualPlatformBlockQuoteReadiness(source, listOf(quote), ranges).ready

        assertEquals(1, ready(listOf(quote, lineBreak)))
        assertEquals(0, ready(listOf(quote)))
        assertEquals(0, ready(listOf(lineBreak)))
        assertEquals(0, ready(listOf(quote, ProjectionRange(end + 1, end + 2))))
        assertEquals(0, ready(listOf(ProjectionRange(start, end + 1))))
        assertEquals(0, ready(listOf(quote, lineBreak, lineBreak)))
        assertEquals(0, visualPlatformBlockQuoteReadiness(source, emptyList(), listOf(quote, lineBreak)).ready)
        assertEquals(0, visualPlatformBlockQuoteReadiness(source, listOf(ProjectionRange(start, end - 1)), listOf(quote, lineBreak)).ready)
    }
}
