package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reference-shaped syntax is not a supported LINK until the pinned parser resolves its label. */
class NativeReferenceLinkResolutionTest {
    @Test
    fun undefinedReferencesRemainLiteralWhileUnrelatedProjectionsRemainReady() {
        val source = """# Heading

Before [missing-short] after.

Before [visible][missing-full] after.

Before [missing-collapsed][] after.

An *emphasized* paragraph with [inline](/target).
"""
        val plan = plan(source)
        assertEquals(listOf("[inline](/target)"), linkTexts(plan))
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.HEADING })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.EMPHASIS })
    }

    @Test
    fun fullShortcutCollapsedAndNormalizedReferencesUseTheParserDefinitionAuthority() {
        val source = """[full][mIxEd]

[shortcut]

[collapsed][]

[spaces][A    B]

[inline](/target)

[mixed]: /first
[MIXED]: /second
[shortcut]: /shortcut
[collapsed]: /collapsed
[a b]: /space
"""
        val plan = plan(source)
        val links = plan.projections.filter { it.kind == NativeProjectionKind.LINK }
        assertEquals(
            listOf("[full][mIxEd]", "[shortcut]", "[collapsed][]", "[spaces][A    B]", "[inline](/target)"),
            linkTexts(plan),
        )
        assertEquals(
            listOf("full", "shortcut", "collapsed", "spaces", "inline"),
            links.map { raw(source, it.contentRanges.single()) },
        )
        links.forEach { link ->
            assertTrue(link.syntaxRanges.isNotEmpty())
            assertTrue(link.syntaxRanges.all { it.isInside(source) })
        }
        assertEquals(
            listOf("/first", "/shortcut", "/collapsed", "/space", null),
            links.map { link -> link.resolvedReferenceDestination?.let { raw(source, it) } },
        )
    }

    @Test
    fun literalAndMalformedDefinitionTextDoesNotCreateAResolvedReference() {
        val source = """[only-fenced]

[only-indented]

[malformed]

```text
[only-fenced]: /not-a-definition
```

    [only-indented]: /not-a-definition

[malformed] /missing-colon

A **strong** paragraph.
"""
        val plan = plan(source)
        assertEquals(emptyList<String>(), linkTexts(plan))
        assertTrue(plan.projections.none { it.kind == NativeProjectionKind.REFERENCE_DEFINITION })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.CODE_FENCE })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.CODE_BLOCK })
        assertTrue(plan.projections.any { it.kind == NativeProjectionKind.STRONG })
    }

    @Test
    fun eachSnapshotResolvesTheCurrentDefinitionsWithoutAStaleLink() {
        val unresolved = "[visible][changing]\n\nTail.\n"
        val resolved = unresolved + "\n[changing]: /target\n"
        val preceding = plan(unresolved, 10L)
        val defined = plan(resolved, 11L)
        val removed = plan(unresolved, 12L)
        assertEquals(emptyList<String>(), linkTexts(preceding))
        assertEquals(listOf("[visible][changing]"), linkTexts(defined))
        assertEquals(emptyList<String>(), linkTexts(removed))
        assertEquals(10L, preceding.identity.modificationStamp)
        assertEquals(11L, defined.identity.modificationStamp)
        assertEquals(12L, removed.identity.modificationStamp)
    }

    @Test
    fun unresolvedReferenceDoesNotSuppressNestedOrdinaryEmphasis() {
        val source = "Before [**bold**][missing] after.\n"
        val plan = plan(source)
        assertEquals(emptyList<String>(), linkTexts(plan))
        assertEquals(
            listOf("**bold**"),
            plan.projections.filter { it.kind == NativeProjectionKind.STRONG }
                .map { raw(source, it.sourceRange) },
        )
    }

    @Test
    fun anExplicitEmptyDestinationStillResolves() {
        val source = "Before [empty] after.\n\n[empty]: <>\n"
        assertEquals(listOf("[empty]"), linkTexts(plan(source)))
    }

    @Test
    fun imageReferenceAuthorityIsSeparateFromOrdinaryLinkPresentation() {
        val source = """Paragraph
[missing]: images/literal.png

![unresolved][missing]

![first][asset]

![second][ASSET]

![shortcut]

![collapsed][]

![inline](images/inline.png)

[asset]: <images/valid.png>
[ASSET]: images/later.png
[shortcut]: images/shortcut.png
[collapsed]: images/collapsed.png
"""
        val plan = plan(source)
        assertEquals(emptyList<String>(), linkTexts(plan))
        assertEquals(
            listOf("![first][asset]", "![second][ASSET]", "![shortcut]", "![collapsed][]"),
            plan.imageReferenceDestinations.keys.map { raw(source, it) },
        )
        assertEquals(
            listOf("<images/valid.png>", "<images/valid.png>", "images/shortcut.png", "images/collapsed.png"),
            plan.imageReferenceDestinations.values.map { raw(source, it) },
        )
    }

    @Test
    fun caretPrefixedImageReferencesAreNotOrdinaryLinksOrFootnoteReferences() {
        val source = """![^shortcut]

![alt][^full]

![^collapsed][]

[^shortcut]: images/shortcut.png
[^full]: images/full.png
[^collapsed]: images/collapsed.png
"""
        val plan = plan(source)
        assertEquals(emptyList<String>(), linkTexts(plan))
        assertTrue(plan.projections.none { it.kind == NativeProjectionKind.FOOTNOTE_REFERENCE })
        assertEquals(
            listOf("![^shortcut]", "![alt][^full]", "![^collapsed][]"),
            plan.imageReferenceDestinations.keys.map { raw(source, it) },
        )
        assertEquals(
            listOf("images/shortcut.png", "images/full.png", "images/collapsed.png"),
            plan.imageReferenceDestinations.values.map { raw(source, it) },
        )
    }

    @Test
    fun reservedFootnoteReferencesRemainSeparateFromOrdinaryLinks() {
        val source = """Ordinary [reference][target] and footnote.[^note]

[target]: /target
[^note]: Note body.
"""
        val plan = plan(source)
        assertEquals(listOf("[reference][target]"), linkTexts(plan))
        assertEquals(
            listOf("[^note]"),
            plan.projections.filter { it.kind == NativeProjectionKind.FOOTNOTE_REFERENCE }
                .map { raw(source, it.sourceRange) },
        )
        assertEquals(1, plan.projections.count { it.kind == NativeProjectionKind.FOOTNOTE_DEFINITION })
    }

    private fun plan(source: String, stamp: Long = 1L): NativeProjectionPlan =
        NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(ProjectionSourceIdentity(stamp, source, 0L)),
        ).also { plan ->
            assertEquals(ProjectionPlanStatus.READY, plan.status)
            assertEquals(source, plan.identity.source)
        }

    private fun linkTexts(plan: NativeProjectionPlan): List<String> =
        plan.projections.filter { it.kind == NativeProjectionKind.LINK }
            .map { raw(plan.identity.source, it.sourceRange) }

    private fun raw(source: String, range: ProjectionRange): String =
        source.substring(range.startOffset, range.endOffset)
}
