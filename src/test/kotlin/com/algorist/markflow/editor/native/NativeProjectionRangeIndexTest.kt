package com.algorist.markflow.editor.native

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlin.random.Random

class NativeProjectionRangeIndexTest : BasePlatformTestCase() {

    fun testFilterTopLevelProjectionsMatchesBruteForceIncludingDuplicates() {
        val rng = Random(739_001L)
        repeat(40) { trial ->
            val items = List(rng.nextInt(0, 35)) { idx ->
                val start = rng.nextInt(0, 20)
                val end = start + rng.nextInt(1, 15)
                NativeProjection(
                    kind = if (idx % 2 == 0) NativeProjectionKind.BLOCK_QUOTE else NativeProjectionKind.UNORDERED_LIST,
                    sourceRange = ProjectionRange(start, end),
                    block = true,
                )
            }

            val expectedStrict = items.filter { candidate ->
                items.none { other ->
                    other !== candidate &&
                        other.sourceRange.startOffset <= candidate.sourceRange.startOffset &&
                        other.sourceRange.endOffset >= candidate.sourceRange.endOffset &&
                        (other.sourceRange.startOffset < candidate.sourceRange.startOffset ||
                            other.sourceRange.endOffset > candidate.sourceRange.endOffset)
                }
            }
            assertEquals("strict trial $trial", expectedStrict, filterTopLevelProjections(items, strictOnly = true))

            val expectedNonStrict = items.filter { candidate ->
                items.none { other ->
                    other !== candidate &&
                        other.sourceRange.startOffset <= candidate.sourceRange.startOffset &&
                        other.sourceRange.endOffset >= candidate.sourceRange.endOffset
                }
            }
            assertEquals("non-strict trial $trial", expectedNonStrict, filterTopLevelProjections(items, strictOnly = false))
        }

        // Explicit duplicate identical range check.
        val dupA = NativeProjection(NativeProjectionKind.BLOCK_QUOTE, ProjectionRange(2, 10), block = true)
        val dupB = NativeProjection(NativeProjectionKind.BLOCK_QUOTE, ProjectionRange(2, 10), block = true)
        val inner = NativeProjection(NativeProjectionKind.BLOCK_QUOTE, ProjectionRange(4, 8), block = true)
        assertEquals(listOf(dupA, dupB), filterTopLevelProjections(listOf(dupA, inner, dupB), strictOnly = true))
        assertEquals(emptyList<NativeProjection>(), filterTopLevelProjections(listOf(dupA, inner, dupB), strictOnly = false))
    }

    fun testSortedRangeIndexMatchesBruteForceForContainmentAndIntersection() {
        val rng = Random(739_002L)
        repeat(30) { trial ->
            val items = List(rng.nextInt(0, 40)) { idx ->
                val start = rng.nextInt(0, 30)
                val end = start + rng.nextInt(1, 20)
                idx to ProjectionRange(start, end)
            }
            val index = SortedRangeIndex(items) { it.second }
            repeat(20) { q ->
                val start = rng.nextInt(0, 35)
                val end = start + rng.nextInt(1, 20)
                val query = ProjectionRange(start, end)

                val expectedContained = items
                    .filter { it.second.startOffset >= query.startOffset && it.second.endOffset <= query.endOffset }
                    .sortedWith(compareBy({ it.second.startOffset }, { it.second.endOffset }))
                assertEquals("containedIn trial $trial q $q", expectedContained, index.containedIn(query))

                val expectedAnyEven = expectedContained.any { it.first % 2 == 0 }
                assertEquals(
                    "anyContainedIn trial $trial q $q",
                    expectedAnyEven,
                    index.anyContainedIn(query) { it.first % 2 == 0 },
                )

                val expectedIntersecting = items
                    .filter { it.second.intersects(query.startOffset, query.endOffset) }
                    .sortedWith(compareBy({ it.second.startOffset }, { it.second.endOffset }))
                assertEquals("intersecting trial $trial q $q", expectedIntersecting, index.intersecting(query))
            }
        }
    }

    fun testContainedRangeFilterMatchesBruteForceIncludingBoundaries() {
        val rng = Random(739_003L)
        repeat(30) { trial ->
            val filters = List(rng.nextInt(0, 25)) {
                val start = rng.nextInt(0, 25)
                val end = start + rng.nextInt(1, 15)
                ProjectionRange(start, end)
            }
            val compiled = ContainedRangeFilter(filters)
            repeat(30) { q ->
                val start = rng.nextInt(0, 30)
                val end = start + rng.nextInt(1, 15)
                val query = ProjectionRange(start, end)
                val expected = filters.any { query.startOffset >= it.startOffset && query.endOffset <= it.endOffset }
                assertEquals("filter trial $trial q $q", expected, compiled.contains(query))
            }
        }
    }

    fun testLargeMixedCorpusSubPlannersCompleteLinearlyWithExpectedCounts() {
        val source1Mb = buildMixedCorpus(1024 * 1024)
        myFixture.configureByText("large-739-1mb.md", source1Mb)
        val doc = myFixture.editor.document
        val stamp = doc.modificationStamp
        val snapshot = ProjectionSnapshot.capture(doc, 1L)
        val plan = NativeMarkdownProjectionPlanner.plan(snapshot)
        assertEquals(ProjectionPlanStatus.READY, plan.status)

        val lists = NativeListProjectionPlanner.plan(plan)
        val blockQuotes = NativeBlockQuoteProjectionPlanner.plan(plan)
        val tables = NativeTableProjectionPlanner.plan(plan)
        val sections = Regex("(?m)^## Section ").findAll(source1Mb).count()

        assertEquals(sections, lists.size)
        assertEquals(sections, blockQuotes.size)
        assertEquals(sections, tables.size)
        assertEquals(source1Mb, doc.text)
        assertEquals(stamp, doc.modificationStamp)
    }

    fun testOrdinaryControllerReusesSubPlansAndInvalidatesOnEdit() {
        val source = buildMixedCorpus(20 * 1024)
        myFixture.configureByText("ordinary-cache-739.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        val controller = NativeOrdinaryPresentationController(editor)
        try {
            val plan1 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan1, richPresentationEnabled = true)
            val evidence1 = controller.evidenceSnapshot()
            assertTrue(evidence1.blockQuoteModels > 0)
            assertTrue(evidence1.listModels > 0)

            // Same plan identity across caret/activity refresh must preserve models and source.
            editor.caretModel.moveToOffset(source.indexOf("Quoted line") + 2)
            controller.refreshActivity(plan1, richPresentationEnabled = true)
            val evidenceAfterReveal = controller.evidenceSnapshot()
            assertEquals(evidence1.blockQuoteModels, evidenceAfterReveal.blockQuoteModels)
            assertEquals(evidence1.listModels, evidenceAfterReveal.listModels)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)

            // New document edit produces a new plan generation with updated counts.
            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(doc.textLength, "\n> Added quote line\n")
            }
            val plan2 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 2L))
            controller.applyPlan(plan2, richPresentationEnabled = true)
            assertEquals(evidence1.blockQuoteModels + 1, controller.evidenceSnapshot().blockQuoteModels)
        } finally {
            Disposer.dispose(controller)
        }
    }

    private fun buildMixedCorpus(targetBytes: Int): String {
        val sb = StringBuilder(targetBytes + 2048)
        var i = 0
        while (sb.length < targetBytes) {
            i++
            sb.append(
                """
## Section $i

Plain body prose with *emphasis*, **strong**, `inline code`, [link](https://example.com/$i), and a note.[^fn-$i]

- item one $i
- [x] done task $i

> Quoted line $i with context.

```kotlin
fun sample$i(x: Int): Int = x + $i
```

    indented code line $i

| Col A | Col B |
| --- | --- |
| val$i | desc$i |

<div>raw block $i</div>

Inline <span>html $i</span> text, ![img](img-$i.png), math ${'$'}a_{$i}+b_{$i}${'$'}, display:

${'$'}${'$'}
\int_0^1 x^{$i}\,dx
${'$'}${'$'}

```mermaid
graph LR
  A$i --> B$i
```

[^fn-$i]: Footnote definition $i.

""".trimIndent()
            )
            sb.append("\n\n")
        }
        return sb.toString()
    }
}
