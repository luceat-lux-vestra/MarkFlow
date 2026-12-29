package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** No renderer or resource resolver is invoked; these tests inspect immutable source intents only. */
class NativeLiteralCodeProjectionTest {
    @Test
    fun indentedCodeDoesNotCreateMathImagesOrLinksWhileProseStillDoes() {
        val source = """# Heading

Before ${'$'}visible${'$'} ![visible](local.png) [link](https://example.invalid/public).

    ${'$'}hidden${'$'} ![literal](hidden.png) [literal](https://example.invalid/literal)
    ${'$'}${'$'}hidden-display${'$'}${'$'}

After ${'$'}after${'$'}.
"""
        val base = plan(source)
        val hidden = source.indexOf("hidden")
        assertTrue(base.projections.any {
            it.kind == NativeProjectionKind.CODE_BLOCK && it.sourceRange.contains(hidden)
        })
        assertEquals(listOf("visible", "after"), NativeDerivedProjectionPlanner.plan(base).map { it.source })
        assertEquals(
            listOf("local.png", "https://example.invalid/public"),
            NativeHostResourceProjectionPlanner.plan(base).map { it.target },
        )
    }

    @Test
    fun parserProvenNestedAndTabbedIndentedCodeIsLiteral() {
        val literal = "\$hidden\$ ![literal](hidden.png) [literal](https://example.invalid/literal)"
        val cases = listOf(
            "> Quoted paragraph.\n>\n>     $literal\n",
            "- List item.\n\n      $literal\n",
            "\t$literal\n",
        )
        for (fragment in cases) {
            val source = "$fragment\nProse \$real\$ [visible](https://example.invalid/visible).\n"
            val base = plan(source)
            assertTrue(
                "fixture must be a parser-proven CODE_BLOCK: $fragment",
                base.projections.any {
                    it.kind == NativeProjectionKind.CODE_BLOCK && it.sourceRange.contains(source.indexOf(literal))
                },
            )
            assertEquals(listOf("real"), NativeDerivedProjectionPlanner.plan(base).map { it.source })
            assertEquals(
                listOf("https://example.invalid/visible"),
                NativeHostResourceProjectionPlanner.plan(base).map { it.target },
            )
        }
    }

    @Test
    fun tabIndentedDefinitionTextCannotResolveHostReferences() {
        val source = """[from-code] ![asset][from-code-image] [real][actual] ![actual image][actual-image]

	[from-code]: https://example.invalid/literal
	[from-code-image]: literal.png

[actual]: https://example.invalid/real
[actual-image]: actual.png
"""
        val base = plan(source)
        assertTrue(base.projections.any { it.kind == NativeProjectionKind.CODE_BLOCK })
        assertEquals(
            listOf("https://example.invalid/real", "actual.png"),
            NativeHostResourceProjectionPlanner.plan(base).map { it.target },
        )
    }

    @Test
    fun inlineAndOrdinaryFencedCodeRemainLiteralButMermaidAndMathRemainSupported() {
        val source = """`${'$'}inline${'$'} ![inline](hidden.png) [inline](https://example.invalid/literal)`

```text
${'$'}fenced${'$'} ![fenced](hidden.png) [fenced](https://example.invalid/literal)
```

```mermaid
graph TD
  A --> B
```

Real ${'$'}ok${'$'} and ${'$'}${'$'}display${'$'}${'$'}.

[visible](https://example.invalid/visible)
"""
        val base = plan(source)
        val derived = NativeDerivedProjectionPlanner.plan(base)
        assertEquals(
            listOf(
                NativeDerivedProjectionKind.MERMAID,
                NativeDerivedProjectionKind.KATEX_INLINE,
                NativeDerivedProjectionKind.KATEX_DISPLAY,
            ),
            derived.map { it.kind },
        )
        assertEquals(listOf("graph TD\n  A --> B\n", "ok", "display"), derived.map { it.source })
        assertEquals(
            listOf("https://example.invalid/visible"),
            NativeHostResourceProjectionPlanner.plan(base).map { it.target },
        )
    }

    @Test
    fun syntheticLiteralRangeCannotBeCrossedByDisplayMathOrWrappedHostIntent() {
        // An explicit plan is used here only to exercise boundary defense even if parser owners
        // overlap. Actual parser-derived controls are covered by the preceding tests.
        val source = "\$\$before\n<https://example.invalid/literal>\nafter\$\$\n\n\$visible\$"
        val start = source.indexOf('<')
        val end = source.indexOf('>') + 1
        val literal = ProjectionRange(start, end)
        val base = NativeProjectionPlan(
            identity = ProjectionSourceIdentity(1L, source, 0L),
            projections = listOf(
                NativeProjection(NativeProjectionKind.CODE_BLOCK, literal, block = true),
                NativeProjection(NativeProjectionKind.LINK, literal, block = false),
            ),
            status = ProjectionPlanStatus.READY,
        )
        val derived = NativeDerivedProjectionPlanner.plan(base)
        assertFalse(derived.any { it.sourceRange.intersects(start, end) })
        assertTrue(NativeHostResourceProjectionPlanner.plan(base).isEmpty())
    }

    @Test
    fun imageDescriptionLiteralCodeIsExcludedWithoutLosingOuterParserAuthority() {
        val examples = listOf(
            "![Example `\$x\$`](diagram.png) Real \$ok\$" to
                listOf(NativeHostResourceKind.LOCAL_IMAGE to "diagram.png"),
            "![Example `\$x\$`][image]\n\n[image]: diagram.png\n" to
                listOf(NativeHostResourceKind.LOCAL_IMAGE to "diagram.png"),
            "[![Example `\$x\$`](diagram.png)](https://example.invalid/outer)\n" to
                listOf(NativeHostResourceKind.EXTERNAL_LINK to "https://example.invalid/outer"),
            "![Example `[text](https://example.invalid/literal)`](diagram.png) [valid](https://example.invalid/prose)\n" to
                listOf(
                    NativeHostResourceKind.LOCAL_IMAGE to "diagram.png",
                    NativeHostResourceKind.EXTERNAL_LINK to "https://example.invalid/prose",
                ),
        )
        for ((source, expectedHost) in examples) {
            val base = plan(source)
            check(base.parserOwnedImageRanges.size == 1)
            val literalOffset = source.indexOf('`') + 1
            val literal = base.literalCodeRanges().single()
            assertTrue(literal.contains(literalOffset))
            assertFalse(base.projections.any { it.kind == NativeProjectionKind.INLINE_CODE })
            assertEquals(
                if (source.contains("Real")) listOf("ok") else emptyList(),
                NativeDerivedProjectionPlanner.plan(base).map { it.source },
            )
            assertEquals(expectedHost, NativeHostResourceProjectionPlanner.plan(base).map { it.kind to it.target })
        }
    }

    @Test
    fun overlappingImageIntentRequiresParserSelectedDestination() {
        // Safely ambiguous image description: the parser and lexical label scanner disagree on
        // the destination. Do not invoke a resolver or grant either inferred destination.
        val delimiter = 96.toChar()
        val ambiguous = "![${delimiter}](a.png (${delimiter}](b(c.png))"
        val source = "$ambiguous [ordinary](https://example.invalid/prose)"
        val base = plan(source)
        val image = base.parserOwnedImageRanges.single()
        val selected = requireNotNull(base.parserInlineDestinationRanges[image])
        assertEquals("b(c.png)", source.substring(selected.startOffset, selected.endOffset))
        assertEquals(listOf("https://example.invalid/prose"),
            NativeHostResourceProjectionPlanner.plan(base).map { it.target })
    }

    @Test
    fun overlappingEnclosingLinkRequiresExactParserActivation() {
        val source = "[![Example `\$x\$`](diagram.png)](https://example.invalid/outer)"
        val base = plan(source)
        val link = base.projections.single { it.kind == NativeProjectionKind.LINK }
        val destination = requireNotNull(base.parserInlineDestinationRanges[link.sourceRange])
        assertEquals("https://example.invalid/outer", source.substring(destination.startOffset, destination.endOffset))
        val valid = NativeHostResourceProjectionPlanner.plan(base).single()
        assertEquals(link.contentRanges.single(), valid.activationRange)
        val wrongActivation = base.copy(projections = base.projections.map {
            if (it == link) it.copy(contentRanges = listOf(ProjectionRange(1, 2))) else it
        })
        assertTrue(NativeHostResourceProjectionPlanner.plan(wrongActivation).isEmpty())
    }

    @Test
    fun parserLiteralOnlyMetadataCannotGrantAPartialHostResource() {
        // A synthetic range models presentation-suppressed code, but no parser-owned outer
        // IMAGE/LINK has been established. The metadata can subtract, never add host authority.
        val source = "[literal](https://example.invalid/literal) [prose](https://example.invalid/prose)"
        val start = source.indexOf("literal")
        val end = source.indexOf(' ')
        val base = NativeProjectionPlan(
            identity = ProjectionSourceIdentity(1L, source, 0L),
            projections = emptyList(),
            status = ProjectionPlanStatus.READY,
            parserLiteralCodeRanges = listOf(ProjectionRange(start, end)),
        )
        val expected = listOf("https://example.invalid/prose")
        assertEquals(expected, NativeHostResourceProjectionPlanner.plan(base).map { it.target })
        // Even a purported exact LINK range cannot escape when a literal span crosses its end.
        val partial = base.copy(projections = listOf(
            NativeProjection(NativeProjectionKind.LINK, ProjectionRange(0, end), block = false),
        ))
        assertEquals(expected, NativeHostResourceProjectionPlanner.plan(partial).map { it.target })
    }

    @Test
    fun exclusionUnionAndIndexedLookupMatchHalfOpenNaiveSemantics() {
        val unmerged = listOf(
            ProjectionRange(12, 18), ProjectionRange(2, 7), ProjectionRange(3, 5),
            ProjectionRange(5, 12), ProjectionRange(25, 28), ProjectionRange(27, 31),
            ProjectionRange(45, 48), ProjectionRange(2, 7),
        )
        val index = SourceRangeExclusions(unmerged)
        assertEquals(listOf(ProjectionRange(2, 18), ProjectionRange(25, 31), ProjectionRange(45, 48)), index.ranges)
        val cursor = index.cursor()
        for (offset in 0..50) {
            val covered = unmerged.any { it.contains(offset) }
            assertEquals(covered, index.covering(offset) != null)
            assertEquals(covered, cursor.covering(offset) != null)
            for (end in (offset + 1)..52) {
                assertEquals(unmerged.any { it.intersects(offset, end) }, index.intersects(offset, end))
            }
        }
    }

    @Test
    fun manyLiteralBlocksPreserveOnlyTheOrdinaryControls() {
        for (count in listOf(16, 128, 512)) {
            val source = buildString {
                repeat(count) {
                    append("Ordinary paragraph with no resource or math.\n\n")
                    append("    \$hidden\$ ![hidden](hidden.png)\n\n")
                }
                append("Visible \$ok\$ [prose](https://example.invalid/prose).\n")
            }
            val base = plan(source)
            assertEquals(count, base.literalCodeRanges().size)
            assertEquals(listOf("ok"), NativeDerivedProjectionPlanner.plan(base).map { it.source })
            assertEquals(listOf("https://example.invalid/prose"),
                NativeHostResourceProjectionPlanner.plan(base).map { it.target })
        }
    }

    private fun plan(source: String): NativeProjectionPlan =
        NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L)),
        ).also { result ->
            assertEquals(ProjectionPlanStatus.READY, result.status)
            assertEquals(source, result.identity.source)
        }
}
