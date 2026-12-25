package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeHostResourceProjectionTest {
    @Test
    fun plansLocalImagesAndHttpLinksWithoutTreatingDefinitionsAsContent() {
        val source = """[inline](https://example.com/docs "Docs")
![image](images/example.png "Image")
[reference][guide]
![reference image][asset]
[shortcut]
![collapsed][]

[guide]: https://example.com/guide "Guide"
[asset]: images/ref.png
[shortcut]: https://example.com/shortcut
[collapsed]: images/collapsed.png
"""
        val projections = plan(source)

        assertEquals(6, projections.size)
        assertEquals(
            listOf(
                NativeHostResourceKind.EXTERNAL_LINK,
                NativeHostResourceKind.LOCAL_IMAGE,
                NativeHostResourceKind.EXTERNAL_LINK,
                NativeHostResourceKind.LOCAL_IMAGE,
                NativeHostResourceKind.EXTERNAL_LINK,
                NativeHostResourceKind.LOCAL_IMAGE,
            ),
            projections.map { it.kind },
        )
        assertEquals(
            listOf(
                "https://example.com/docs",
                "images/example.png",
                "https://example.com/guide",
                "images/ref.png",
                "https://example.com/shortcut",
                "images/collapsed.png",
            ),
            projections.map { it.target },
        )
        assertEquals(3, projections.count { it.activationRange != null })
        assertTrue(projections.none { source.substring(it.sourceRange.startOffset, it.sourceRange.endOffset).contains(": ") })
    }

    @Test
    fun excludesCodeAndRejectsRemoteOrAbsoluteImageTargetsAndUnsafeLinks() {
        val source = """`[code](https://example.com/code)`

```text
![fenced](images/fenced.png)
[also fenced](https://example.com/fenced)
```

![remote](https://example.com/image.png)
![absolute](/tmp/image.png)
![file](file:///tmp/image.png)
[script](javascript:alert(1))
[file-link](file:///tmp/x)
[good](https://example.com/good)
"""
        val projections = plan(source)

        assertEquals(1, projections.size)
        assertEquals(NativeHostResourceKind.EXTERNAL_LINK, projections.single().kind)
        assertEquals("https://example.com/good", projections.single().target)
    }

    @Test
    fun unresolvedReferencesCannotAcquireNavigationFromLiteralDefinitions() {
        val source = """[shortcut]

[visible][full]

[collapsed][]

	[shortcut]: https://example.invalid/literal-shortcut
	[full]: https://example.invalid/literal-full
	[collapsed]: https://example.invalid/literal-collapsed

[inline](https://example.invalid/inline)

![reference image][asset]

[asset]: images/reference.png
"""
        val resources = plan(source)
        assertEquals(
            listOf(NativeHostResourceKind.EXTERNAL_LINK, NativeHostResourceKind.LOCAL_IMAGE),
            resources.map { it.kind },
        )
        assertEquals(
            listOf("https://example.invalid/inline", "images/reference.png"),
            resources.map { it.target },
        )
    }

    @Test
    fun resolvedReferenceNavigationUsesTheParserSelectedDefinitionDestination() {
        val source = """[short]

[visible][GUIDE]

[collapsed][]

[relative]

[empty]

	[short]: https://example.invalid/literal-short
	[guide]: https://example.invalid/literal-guide
	[collapsed]: https://example.invalid/literal-collapsed
	[relative]: https://example.invalid/literal-relative
	[empty]: https://example.invalid/literal-empty

[short]: https://example.invalid/short
[guide]: <https://example.invalid/guide>
[GUIDE]: https://example.invalid/duplicate
[collapsed]: https://example.invalid/collapsed
[relative]: /relative
[empty]: <>
"""
        val resources = plan(source)
        assertEquals(
            listOf("https://example.invalid/short", "https://example.invalid/guide", "https://example.invalid/collapsed"),
            resources.map { it.target },
        )
        assertTrue(resources.all { it.kind == NativeHostResourceKind.EXTERNAL_LINK })
        assertEquals(
            listOf("[short]", "[visible][GUIDE]", "[collapsed][]"),
            resources.map { source.substring(it.sourceRange.startOffset, it.sourceRange.endOffset) },
        )
    }

    @Test
    fun parserReferencesUseDefinitionsInBlockQuotesAndListsWithoutScannerAuthority() {
        val source = """> [quote]: https://example.invalid/quoted
> [asset]: images/quoted.png
> [duplicate]: https://example.invalid/first

- [item]: <https://example.invalid/item>

[quote]

[visible][ITEM]

[item][]

![asset]

[duplicate]

[duplicate]: https://example.invalid/later

[inline](https://example.invalid/inline)
"""
        val resources = plan(source)
        assertEquals(
            listOf("[quote]", "[visible][ITEM]", "[item][]", "![asset]", "[duplicate]",
                "[inline](https://example.invalid/inline)"),
            resources.map { source.substring(it.sourceRange.startOffset, it.sourceRange.endOffset) },
        )
        assertEquals(
            listOf("https://example.invalid/quoted", "https://example.invalid/item", "https://example.invalid/item",
                "images/quoted.png", "https://example.invalid/first", "https://example.invalid/inline"),
            resources.map { it.target },
        )
        assertEquals(listOf("quote", "visible", "item", null, "duplicate", "inline"), resources.map { resource ->
            resource.activationRange?.let { source.substring(it.startOffset, it.endOffset) }
        })
    }

    @Test
    fun parserReferenceAuthorityPreservesLiteralAndNestedOwnershipControls() {
        val source = """> [guide]: https://example.invalid/quoted
> [asset]: images/quoted.png
> [relative]: /relative
> [remote]: https://example.invalid/image.png

[ guide ]

[`code`][guide]

[relative]

![remote]

[unresolved]

[![alt][asset]](https://example.invalid/outer-inline)

[![alt][asset]][guide]

[outer][guide](https://example.invalid/adjacent)

`[guide]` and `![asset]`

```markdown
[guide]
![asset]
```
"""
        val resources = plan(source)
        assertEquals(
            listOf("[![alt][asset]](https://example.invalid/outer-inline)", "[![alt][asset]][guide]",
                "[guide](https://example.invalid/adjacent)"),
            resources.map { source.substring(it.sourceRange.startOffset, it.sourceRange.endOffset) },
        )
        assertEquals(listOf("https://example.invalid/outer-inline", "https://example.invalid/quoted",
            "https://example.invalid/adjacent"), resources.map { it.target })
        assertTrue(resources.all { it.kind == NativeHostResourceKind.EXTERNAL_LINK })
    }

    @Test
    fun unresolvedImageReferencesCannotAcquireLocalImagesFromParagraphText() {
        val source = """Introductory paragraph
[asset]: images/literal.png
[missing-short]: images/literal-short.png
[missing-collapsed]: images/literal-collapsed.png

![image][asset]

![missing-short]

![missing-collapsed][]

![](images/inline.png)
"""
        val resources = plan(source)
        assertEquals(listOf(NativeHostResourceKind.LOCAL_IMAGE), resources.map { it.kind })
        assertEquals(listOf("images/inline.png"), resources.map { it.target })
    }

    @Test
    fun referenceImagesUseParserSelectedFirstDefinitionAndPreserveSupportedForms() {
        val source = """Introductory paragraph
[asset]: images/literal.png
[remote]: images/literal-remote.png

![first][asset]

![second][ASSET]

![shortcut]

![collapsed][]

![remote][remote]

![](images/inline.png)

[asset]: <images/valid.png>
[ASSET]: images/later.png
[shortcut]: images/shortcut.png
[collapsed]: images/collapsed.png
[remote]: https://example.invalid/remote.png
"""
        val resources = plan(source)
        assertEquals(
            listOf("images/valid.png", "images/valid.png", "images/shortcut.png", "images/collapsed.png", "images/inline.png"),
            resources.map { it.target },
        )
        assertTrue(resources.all { it.kind == NativeHostResourceKind.LOCAL_IMAGE && it.activationRange == null })
        assertEquals(
            listOf("![first][asset]", "![second][ASSET]", "![shortcut]", "![collapsed][]", "![](images/inline.png)"),
            resources.map { source.substring(it.sourceRange.startOffset, it.sourceRange.endOffset) },
        )
    }

    @Test
    fun caretPrefixedResolvedImageReferencesRetainImageCapability() {
        val source = """![^shortcut]

![alt][^full]

![^collapsed][]

[^shortcut]: images/shortcut.png
[^full]: images/full.png
[^collapsed]: images/collapsed.png
"""
        val resources = plan(source)
        assertEquals(listOf("images/shortcut.png", "images/full.png", "images/collapsed.png"), resources.map { it.target })
        assertTrue(resources.all { it.kind == NativeHostResourceKind.LOCAL_IMAGE && it.activationRange == null })
    }

    @Test
    fun repeatedOversizedReferenceDestinationsFailClosedWithoutChangingNormalTargets() {
        val tooLongImage = "images/" + "a".repeat(4096)
        val tooLongLink = "https://example.invalid/" + "a".repeat(4096)
        val source = List(16) { "![image][large-image] [link][large-link]" }.joinToString("\n\n") +
            "\n\n[small](https://example.invalid/small)\n\n" +
            "[large-image]: <$tooLongImage>\n[large-link]: $tooLongLink\n"
        val resources = plan(source)
        assertEquals(listOf("https://example.invalid/small"), resources.map { it.target })
        assertEquals(NativeHostResourceKind.EXTERNAL_LINK, resources.single().kind)
    }

    @Test
    fun keepsEmptyAltLocalImageButDoesNotInventNavigationActivation() {
        val source = "![](images/empty-alt.png)\n"
        val projection = plan(source).single()

        assertEquals(NativeHostResourceKind.LOCAL_IMAGE, projection.kind)
        assertEquals("images/empty-alt.png", projection.target)
        assertNull(projection.activationRange)
        assertEquals("![](images/empty-alt.png)", source.substring(projection.sourceRange.startOffset, projection.sourceRange.endOffset))
    }

    @Test
    fun malformedAndDegradedPlansAcquireNoHostCapability() {
        val malformed = "[broken](https://example.com\n![broken](images/a.png\n"
        assertTrue(plan(malformed).isEmpty())

        val identity = ProjectionSourceIdentity(1L, "[x](https://example.com)", 2L)
        val degraded = NativeProjectionPlan(
            identity = identity,
            projections = emptyList(),
            status = ProjectionPlanStatus.DEGRADED_TO_SOURCE,
            failureClass = "synthetic",
        )
        assertTrue(NativeHostResourceProjectionPlanner.plan(degraded).isEmpty())
    }

    private fun plan(source: String): List<NativeHostResourceProjection> {
        val base = NativeMarkdownProjectionPlanner.plan(
            ProjectionSnapshot(
                ProjectionSourceIdentity(
                    modificationStamp = 7L,
                    source = source,
                    configGeneration = 3L,
                )
            )
        )
        assertEquals(ProjectionPlanStatus.READY, base.status)
        return NativeHostResourceProjectionPlanner.plan(base)
    }

    @Test
    fun plansWrappedHttpAutolinksWithoutGrantingCapabilityToUnsupportedLinkLikeSyntax() {
        val source = """<https://example.com/docs>
<http://example.com/plain>
<user@example.com>

https://example.com/bare
www.example.com
user@example.com

Footnote-like syntax.[^note]
[^note]: https://example.com/footnote
"""
        val projections = plan(source)

        assertEquals(2, projections.size)
        assertEquals(
            listOf("https://example.com/docs", "http://example.com/plain"),
            projections.map { it.target },
        )
        assertTrue(projections.all { it.kind == NativeHostResourceKind.EXTERNAL_LINK })
        assertEquals(
            listOf("https://example.com/docs", "http://example.com/plain"),
            projections.map { projection ->
                val activation = projection.activationRange ?: error("wrapped HTTP autolink must be activatable")
                source.substring(activation.startOffset, activation.endOffset)
            },
        )
        assertTrue(projections.all { projection ->
            source.substring(projection.sourceRange.startOffset, projection.sourceRange.endOffset) ==
                "<${projection.target}>"
        })
    }

}
