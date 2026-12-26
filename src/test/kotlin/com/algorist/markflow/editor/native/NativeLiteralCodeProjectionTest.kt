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

    private fun plan(source: String): NativeProjectionPlan =
        NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(1L, source, 0L)),
        ).also { result ->
            assertEquals(ProjectionPlanStatus.READY, result.status)
            assertEquals(source, result.identity.source)
        }
}
