package com.algorist.markflow.editor.native

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class NativeVisualTypographyHighlightingEvidenceTest : BasePlatformTestCase() {
    fun testRequiresContiguousCoverageForInlineCodeAndExplicitLink() {
        val source = "Text [a maintained link](https://example.invalid/visual) and `inline code` end.\n"
        val linkStart = source.indexOf("[a maintained link]")
        val linkEnd = source.indexOf(")") + 1
        val labelStart = source.indexOf("a maintained link")
        val labelEnd = labelStart + "a maintained link".length
        val codeStart = source.indexOf("`inline code`")
        val codeEnd = codeStart + "`inline code`".length
        val codeTextStart = codeStart + 1
        val codeTextEnd = codeEnd - 1

        val linkProjection = NativeProjection(
            kind = NativeProjectionKind.LINK,
            sourceRange = ProjectionRange(linkStart, linkEnd),
            syntaxRanges = listOf(
                ProjectionRange(linkStart, labelStart),
                ProjectionRange(labelEnd, linkEnd),
            ),
            contentRanges = listOf(ProjectionRange(labelStart, labelEnd)),
            block = false,
        )
        val inlineCodeProjection = NativeProjection(
            kind = NativeProjectionKind.INLINE_CODE,
            sourceRange = ProjectionRange(codeStart, codeEnd),
            syntaxRanges = listOf(
                ProjectionRange(codeStart, codeTextStart),
                ProjectionRange(codeTextEnd, codeEnd),
            ),
            contentRanges = emptyList(),
            block = false,
        )
        val exactLabel = ProjectionRange(labelStart, labelEnd)
        val exactCode = ProjectionRange(codeTextStart, codeTextEnd)

        assertEquals(exactCode, inlineCodeVisibleContentRange(inlineCodeProjection, source))

        fun readiness(
            inlineCodes: List<NativeProjection> = listOf(inlineCodeProjection),
            links: List<NativeProjection> = listOf(linkProjection),
            codeSpans: List<ProjectionRange> = listOf(exactCode),
            explicitLinks: List<ProjectionRange> = listOf(exactLabel),
        ): Int = visualPlatformTypographyHighlightingReadiness(
            source = source,
            inlineCodes = inlineCodes,
            links = links,
            codeSpanRanges = codeSpans,
            explicitLinkRanges = explicitLinks,
        ).ready

        // Exact single-range coverage.
        assertEquals(1, readiness())

        // Multi-leaf contiguous coverage matching annotator leaf ranges.
        val splitCode = listOf(
            ProjectionRange(codeTextStart, codeTextStart + "inline".length),
            ProjectionRange(codeTextStart + "inline".length, codeTextStart + "inline ".length),
            ProjectionRange(codeTextStart + "inline ".length, codeTextEnd),
        )
        val splitLabel = listOf(
            ProjectionRange(labelStart, labelStart + "a".length),
            ProjectionRange(labelStart + "a".length, labelStart + "a ".length),
            ProjectionRange(labelStart + "a ".length, labelStart + "a maintained".length),
            ProjectionRange(labelStart + "a maintained".length, labelStart + "a maintained ".length),
            ProjectionRange(labelStart + "a maintained ".length, labelEnd),
        )
        assertEquals(1, readiness(codeSpans = splitCode, explicitLinks = splitLabel))

        // Missing platform highlighters.
        assertEquals(0, readiness(codeSpans = emptyList()))
        assertEquals(0, readiness(explicitLinks = emptyList()))

        // 1-char gap in either span.
        assertEquals(0, readiness(codeSpans = listOf(ProjectionRange(codeTextStart, codeTextEnd - 1))))
        assertEquals(0, readiness(explicitLinks = listOf(ProjectionRange(labelStart + 1, labelEnd))))

        // Ranges extending onto syntax delimiters outside visible content are rejected.
        assertEquals(0, readiness(codeSpans = listOf(ProjectionRange(codeStart, codeEnd))))
        assertEquals(0, readiness(explicitLinks = listOf(ProjectionRange(linkStart, linkEnd))))

        // Empty model lists fail closed.
        assertEquals(0, readiness(inlineCodes = emptyList()))
        assertEquals(0, readiness(links = emptyList()))

        // Malformed inline-code syntax ranges fail closed.
        val malformedInlineCode = inlineCodeProjection.copy(
            syntaxRanges = listOf(ProjectionRange(codeStart, codeTextStart)),
        )
        assertNull(inlineCodeVisibleContentRange(malformedInlineCode, source))
        assertEquals(0, readiness(inlineCodes = listOf(malformedInlineCode)))
    }

    fun testRealIdea263MarkdownAnnotatorSatisfiesTypographyReadinessOnFixture() {
        val fixturePath = Path.of("src/integrationTest/resources/projects/markdown-smoke/VISUAL-TYPOGRAPHY.md")
        val source = Files.readString(fixturePath, StandardCharsets.UTF_8)
        myFixture.configureByText("VISUAL-TYPOGRAPHY.md", source)
        val stampBefore = myFixture.editor.document.modificationStamp

        val controller = NativePresentationController(myFixture.editor)
        try {
            controller.refreshNow()
            val before = NativeVisualAcceptanceE2EBridge.platformTypographyHighlightingEvidence(
                myFixture.editor,
                controller,
            )
            assertEquals(1, before.inlineCodeModels)
            assertEquals(1, before.explicitLinkModels)
            assertEquals(0, before.ready)

            myFixture.doHighlighting()

            val after = NativeVisualAcceptanceE2EBridge.platformTypographyHighlightingEvidence(
                myFixture.editor,
                controller,
            )
            assertEquals(1, after.inlineCodeModels)
            assertEquals(1, after.inlineCodeCovered)
            assertEquals(1, after.explicitLinkModels)
            assertEquals(1, after.explicitLinkCovered)
            assertEquals(1, after.ready)
            assertEquals(source, myFixture.editor.document.text)
            assertEquals(stampBefore, myFixture.editor.document.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }
}
