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

        // Explicit duplicate identical range checks (2 and 3 duplicates).
        val dupA = NativeProjection(NativeProjectionKind.BLOCK_QUOTE, ProjectionRange(2, 10), block = true)
        val dupB = NativeProjection(NativeProjectionKind.BLOCK_QUOTE, ProjectionRange(2, 10), block = true)
        val dupC = NativeProjection(NativeProjectionKind.BLOCK_QUOTE, ProjectionRange(2, 10), block = true)
        val inner = NativeProjection(NativeProjectionKind.BLOCK_QUOTE, ProjectionRange(4, 8), block = true)
        assertEquals(listOf(dupA, dupB), filterTopLevelProjections(listOf(dupA, inner, dupB), strictOnly = true))
        assertEquals(emptyList<NativeProjection>(), filterTopLevelProjections(listOf(dupA, inner, dupB), strictOnly = false))
        assertEquals(listOf(dupA, dupB, dupC), filterTopLevelProjections(listOf(dupA, inner, dupB, dupC), strictOnly = true))
        assertEquals(emptyList<NativeProjection>(), filterTopLevelProjections(listOf(dupA, inner, dupB, dupC), strictOnly = false))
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

    fun testSortedRangeIndexAdversarialEnclosingAndExpiredIntervals() {
        val items = buildList {
            add("enclosing" to ProjectionRange(0, 5000))
            for (i in 1..400) {
                add("over-$i" to ProjectionRange(i, 4000))
                add("expired-$i" to ProjectionRange(i * 2, i * 2 + 1))
            }
            add("inside" to ProjectionRange(1500, 1510))
        }
        val index = SortedRangeIndex(items) { it.second }
        val queries = listOf(
            ProjectionRange(1, 1000),
            ProjectionRange(1490, 1520),
            ProjectionRange(2000, 2500),
            ProjectionRange(4500, 4600),
        )
        for (query in queries) {
            val expectedContained = items
                .filter { it.second.startOffset >= query.startOffset && it.second.endOffset <= query.endOffset }
                .sortedWith(compareBy({ it.second.startOffset }, { it.second.endOffset }))
            assertEquals("containedIn $query", expectedContained, index.containedIn(query))
            assertEquals("anyContainedIn $query", expectedContained.isNotEmpty(), index.anyContainedIn(query))
            val expectedIntersecting = items
                .filter { it.second.intersects(query.startOffset, query.endOffset) }
                .sortedWith(compareBy({ it.second.startOffset }, { it.second.endOffset }))
            assertEquals("intersecting $query", expectedIntersecting, index.intersecting(query))
        }
    }

    fun testLargeMixedCorpusSubPlannersProduceExpectedCounts() {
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

    fun testSingleLargeFlatListContiguousBlockQuoteAndLazyQuoteListPlanning() {
        // 1. Single 2,000-item flat list with inline emphasis per row.
        val flatListSource = buildString {
            repeat(2000) { i -> append("- *item* $i\n") }
        }
        myFixture.configureByText("flat-list-739.md", flatListSource)
        val flatDoc = myFixture.editor.document
        val flatStamp = flatDoc.modificationStamp
        val flatPlan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(flatDoc, 1L))
        assertEquals(ProjectionPlanStatus.READY, flatPlan.status)
        val flatModels = NativeListProjectionPlanner.plan(flatPlan)
        assertEquals(1, flatModels.size)
        assertEquals(2000, flatModels.single().rows.size)
        assertTrue(flatModels.single().rows.all { it.depth == 0 })
        assertTrue(flatModels.single().rows.all { row ->
            row.displayRuns.any { it.style == NativeListInlineStyle.EMPHASIS }
        })
        assertEquals(flatListSource, flatDoc.text)
        assertEquals(flatStamp, flatDoc.modificationStamp)

        // 2. Multi-level nested list depths remain exact.
        val nestedSource = "- root\n  - child\n    - grandchild\n  - sibling\n- next\n"
        myFixture.configureByText("nested-list-739.md", nestedSource)
        val nestedPlan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(myFixture.editor.document, 2L))
        val nestedModels = NativeListProjectionPlanner.plan(nestedPlan)
        assertEquals(1, nestedModels.size)
        assertEquals(listOf(0, 1, 2, 1, 0), nestedModels.single().rows.map { it.depth })

        // 3. Single 2,000-line contiguous blockquote.
        val quoteSource = buildString {
            repeat(2000) { i -> append("> Quoted line $i\n") }
        }
        myFixture.configureByText("large-quote-739.md", quoteSource)
        val quoteDoc = myFixture.editor.document
        val quoteStamp = quoteDoc.modificationStamp
        val quotePlan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(quoteDoc, 3L))
        val quoteModels = NativeBlockQuoteProjectionPlanner.plan(quotePlan)
        assertEquals(1, quoteModels.size)
        assertEquals(2000, quoteModels.single().lines.size)
        assertEquals(quoteSource, quoteDoc.text)
        assertEquals(quoteStamp, quoteDoc.modificationStamp)

        // 4. Unsupported blockquote followed by a 2,000-item flat list.
        val mixedUnsupported = "> **Important**\n\n" + flatListSource
        myFixture.configureByText("unsupported-quote-list-739.md", mixedUnsupported)
        val mixedDoc = myFixture.editor.document
        val mixedStamp = mixedDoc.modificationStamp
        val mixedPlan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(mixedDoc, 4L))
        assertEquals(emptyList<NativeBlockQuoteModel>(), NativeBlockQuoteProjectionPlanner.plan(mixedPlan))
        val mixedLists = NativeListProjectionPlanner.plan(mixedPlan)
        assertEquals(1, mixedLists.size)
        assertEquals(2000, mixedLists.single().rows.size)
        assertEquals(mixedUnsupported, mixedDoc.text)
        assertEquals(mixedStamp, mixedDoc.modificationStamp)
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
            val firstCached = controller.cachedSubPlansIdentityForTest()
            assertNotNull(firstCached)
            assertEquals(1, controller.derivedSubPlanComputationsForTest)
            assertTrue(evidence1.blockQuoteModels > 0)
            assertTrue(evidence1.listModels > 0)

            // Same plan identity across caret/activity refresh must reuse cached sub-plans directly.
            editor.caretModel.moveToOffset(source.indexOf("Quoted line") + 2)
            controller.refreshActivity(plan1, richPresentationEnabled = true)
            assertSame(firstCached, controller.cachedSubPlansIdentityForTest())
            assertEquals(1, controller.derivedSubPlanComputationsForTest)
            val evidenceAfterReveal = controller.evidenceSnapshot()
            assertEquals(evidence1.blockQuoteModels, evidenceAfterReveal.blockQuoteModels)
            assertEquals(evidence1.listModels, evidenceAfterReveal.listModels)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)

            // New document edit produces a new plan generation and recomputes cached sub-plans.
            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(doc.textLength, "\n> Added quote line\n")
            }
            val plan2 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 2L))
            controller.applyPlan(plan2, richPresentationEnabled = true)
            val secondCached = controller.cachedSubPlansIdentityForTest()
            assertNotNull(secondCached)
            assertNotSame(firstCached, secondCached)
            assertEquals(2, controller.derivedSubPlanComputationsForTest)
            assertEquals(evidence1.blockQuoteModels + 1, controller.evidenceSnapshot().blockQuoteModels)

            // clearPresentation() drops the cached sub-plans; re-applying recomputes once.
            controller.clearPresentation()
            assertNull(controller.cachedSubPlansIdentityForTest())
            controller.applyPlan(plan2, richPresentationEnabled = true)
            assertNotNull(controller.cachedSubPlansIdentityForTest())
            assertEquals(3, controller.derivedSubPlanComputationsForTest)
        } finally {
            Disposer.dispose(controller)
        }
        assertNull(controller.cachedSubPlansIdentityForTest())
    }

    private fun buildMixedCorpus(targetBytes: Int): String = buildMixedMarkdownBenchmarkCorpus(targetBytes)
}

internal fun buildMixedMarkdownBenchmarkCorpus(targetBytes: Int): String {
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
